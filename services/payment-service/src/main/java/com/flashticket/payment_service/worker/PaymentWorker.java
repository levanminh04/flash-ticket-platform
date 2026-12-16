package com.flashticket.payment_service.worker;

import com.flashticket.payment_service.service.MessagingService;
import com.flashticket.payment_service.service.PaymentSagaService;
import com.flashticket.payment_service.service.RefundService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(
    prefix = "payment.worker",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
public class PaymentWorker {
  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(PaymentWorker.class);
  private final MessagingService messaging;
  private final PaymentSagaService sagaService;
  private final RefundService refundService;
  private final RabbitTemplate rabbitTemplate;

  @Value("${payment.exchange:business.ex}")
  private String exchange;

  @Value("${payment.outbox.batch-size:20}")
  private int batchSize;

  // Batch relay riêng để không tăng recovery/refund khi test full flow.
  @Value("${payment.outbox.publish-batch-size:20}")
  private int outboxPublishBatchSize;

  @Value("${payment.outbox.wave-size:16}")
  private int waveSize = 16;

  @Value("${payment.refund.query-after:PT1M}")
  private Duration refundQueryAfter;

  @Value("${payment.outbox.lease:PT2M}")
  private Duration lease;

  @Value("${payment.outbox.confirm-timeout:PT5S}")
  private Duration confirmTimeout;

  @Value("${payment.outbox.idle-backoff-max:PT1S}")
  private Duration outboxIdleMax = Duration.ofSeconds(1);

  @Value("${payment.outbox.error-cooldown:PT1S}")
  private Duration outboxErrorCooldown = Duration.ofSeconds(1);

  @Value("${payment.outbox.max-waves:4}")
  private int maxWaves;

  @Value("${payment.outbox.drain-budget:PT0.1S}")
  private Duration drainBudget;

  private long nextPollAtNanos;
  private int emptyPollStep;

  @Scheduled(
      fixedDelayString = "${payment.outbox.poll-delay:1000}",
      initialDelayString = "${payment.worker.initial-delay:0}")
  public void publishOutbox() {
    long drainStarted = System.nanoTime();
    for (int wave = 0; wave < maxWaves; wave++) {
      if (Thread.currentThread().isInterrupted()
          || (wave > 0 && System.nanoTime() - drainStarted >= drainBudget.toNanos())) break;
      if (!publishOutboxWave()) break;
    }
  }

  private boolean publishOutboxWave() {
    boolean waveFailed = false;
    if (outboxPublishBatchSize < 1
        || waveSize < 1
        || waveSize > 100
        || lease == null
        || lease.isNegative()
        || lease.isZero()
        || confirmTimeout == null
        || confirmTimeout.isNegative()
        || confirmTimeout.isZero()
        || lease.compareTo(confirmTimeout) <= 0)
      throw new IllegalArgumentException("Invalid outbox configuration");
    if (outboxIdleMax.compareTo(Duration.ofMillis(100)) < 0
        || outboxErrorCooldown.compareTo(Duration.ofSeconds(1)) < 0)
      throw new IllegalArgumentException("Invalid outbox backoff configuration");
    if (Thread.currentThread().isInterrupted()) return false;
    if (emptyPollStep != 0 && System.nanoTime() - nextPollAtNanos < 0) return false;
    long startedAt = System.nanoTime();
    long leaseNanos = lease.toNanos();
    long timeoutNanos = confirmTimeout.toNanos();
    Instant now = Instant.now();
    // Mỗi wave commit claim trước broker I/O; giới hạn claim/finalize vẫn là 100 message.
    java.util.List<com.flashticket.payment_service.entity.OutboxMessage> claimedMessages;
    try {
      claimedMessages =
          messaging.claimOutbox(
              now, now.plus(lease), Math.min(100, Math.min(outboxPublishBatchSize, waveSize)));
    } catch (RuntimeException databaseFailure) {
      waveFailed = true;
      emptyPollStep = -1;
      nextPollAtNanos = System.nanoTime() + outboxErrorCooldown.toNanos();
      throw databaseFailure;
    }
    if (claimedMessages.isEmpty()) {
      emptyPollStep = Math.min(4, Math.max(0, emptyPollStep) + 1);
      long delayMillis =
          switch (emptyPollStep) {
            case 1 -> 100L;
            case 2 -> 250L;
            case 3 -> 500L;
            default -> 1000L;
          };
      nextPollAtNanos =
          System.nanoTime()
              + Math.min(Duration.ofMillis(delayMillis).toNanos(), outboxIdleMax.toNanos());
      return false;
    }
    emptyPollStep = 0;
    var correlations = new java.util.ArrayList<CorrelationData>(claimedMessages.size());
    long[] deadlines = new long[claimedMessages.size()];
    boolean[] failed = new boolean[claimedMessages.size()];
    boolean[] resolved = new boolean[claimedMessages.size()];
    for (int index = 0; index < claimedMessages.size(); index++) correlations.add(null);
    for (int index = 0; index < claimedMessages.size(); index++) {
      if (Thread.currentThread().isInterrupted()
          || System.nanoTime() - startedAt >= leaseNanos - timeoutNanos) break;
      var storedMessage = claimedMessages.get(index);
      try {
        var properties = new MessageProperties();
        properties.setMessageId(storedMessage.getMessageId().toString());
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        var outgoing =
            new Message(
                storedMessage.getPayload().toString().getBytes(StandardCharsets.UTF_8), properties);
        if (Thread.currentThread().isInterrupted()
            || System.nanoTime() - startedAt >= leaseNanos - timeoutNanos) break;
        var correlation = new CorrelationData(java.util.UUID.randomUUID().toString());
        correlations.set(index, correlation);
        deadlines[index] = System.nanoTime() + timeoutNanos;
        rabbitTemplate.send(exchange, storedMessage.getMessageType(), outgoing, correlation);
      } catch (RuntimeException unavailable) {
        failed[index] = true;
        resolved[index] = true;
      }
    }
    // Thu mọi outcome trước khi ghi DB; không cấp lại timeout cho future sau.
    for (int index = 0; index < claimedMessages.size(); index++) {
      var correlation = correlations.get(index);
      if (resolved[index] || correlation == null) continue;
      if (Thread.currentThread().isInterrupted() && !correlation.getFuture().isDone()) continue;
      try {
        var confirm =
            correlation
                .getFuture()
                .get(Math.max(0, deadlines[index] - System.nanoTime()), TimeUnit.NANOSECONDS);
        failed[index] = !confirm.isAck() || correlation.getReturned() != null;
        resolved[index] = true;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (java.util.concurrent.ExecutionException
          | java.util.concurrent.TimeoutException
          | RuntimeException unavailable) {
        failed[index] = true;
        resolved[index] = true;
      }
    }
    var acknowledgedAttempts = new java.util.LinkedHashMap<java.util.UUID, Integer>();
    for (int index = 0; index < claimedMessages.size(); index++) {
      if (!resolved[index] || failed[index]) continue;
      var storedMessage = claimedMessages.get(index);
      acknowledgedAttempts.put(storedMessage.getMessageId(), storedMessage.getAttempts());
    }
    if (!acknowledgedAttempts.isEmpty()) {
      try {
        messaging.markPublishedBatch(acknowledgedAttempts, Instant.now());
      } catch (RuntimeException databaseFailure) {
        waveFailed = true;
        // ACK đã nhận nhưng finalize rollback: giữ lease để phát lại cùng message ID.
        log.warn(
            "Payment outbox batch completion failed count={} exceptionType={}",
            acknowledgedAttempts.size(),
            databaseFailure.getClass().getSimpleName());
      }
    }
    for (int index = 0; index < claimedMessages.size(); index++) {
      if (!resolved[index] || !failed[index]) continue;
      var storedMessage = claimedMessages.get(index);
      try {
        messaging.rescheduleOutbox(
            storedMessage.getMessageId(),
            storedMessage.getAttempts(),
            Instant.now()
                .plusSeconds(Math.min(300, 1L << Math.min(8, storedMessage.getAttempts()))),
            "BROKER_DELIVERY_UNCONFIRMED");
      } catch (RuntimeException databaseFailure) {
        waveFailed = true;
        log.warn(
            "Payment outbox completion failed messageId={} exceptionType={}",
            storedMessage.getMessageId(),
            databaseFailure.getClass().getSimpleName());
      }
    }

    return !waveFailed
        && acknowledgedAttempts.size() == claimedMessages.size()
        && claimedMessages.size() == Math.min(100, Math.min(outboxPublishBatchSize, waveSize));
  }

  @Scheduled(
      fixedDelayString = "${payment.saga.poll-delay:5000}",
      initialDelayString = "${payment.worker.initial-delay:0}")
  public void recoverSagas() {
    for (var orderId : sagaService.findRecoverableOrderIds(Instant.now(), batchSize)) {
      try {
        sagaService.recoverSaga(orderId);
      } catch (RuntimeException ex) {
        // TX đã rollback, nextAttemptAt cũ giữ công việc đến lần quét sau.
        // Không lấy lỗi mạng/timeout làm bằng chứng Ticket phát vé thất bại.
        log.warn(
            "Payment Saga recovery failed orderId={} exceptionType={}",
            orderId,
            ex.getClass().getSimpleName());
      }
    }
  }

  @Scheduled(
      fixedDelayString = "${payment.refund.poll-delay:5000}",
      initialDelayString = "${payment.worker.initial-delay:0}")
  public void sendRefunds() {
    for (var refundId : refundService.findRefundsToSend(batchSize)) {
      try {
        refundService.sendRefund(refundId);
      } catch (RuntimeException ex) {
        // Lỗi một refund không chặn cái khác; TX đã rollback nên lần quét sau làm lại.
        log.warn(
            "Refund send failed refundId={} exceptionType={}",
            refundId,
            ex.getClass().getSimpleName());
      }
    }
  }

  @Scheduled(
      fixedDelayString = "${payment.refund.poll-delay:5000}",
      initialDelayString = "${payment.worker.initial-delay:0}")
  public void pollRefunds() {
    for (var refundId :
        refundService.findRefundsToPoll(Instant.now().minus(refundQueryAfter), batchSize)) {
      try {
        refundService.pollRefund(refundId);
      } catch (RuntimeException ex) {
        // Lỗi một refund không chặn cái khác; TX đã rollback nên lần quét sau làm lại.
        log.warn(
            "Refund poll failed refundId={} exceptionType={}",
            refundId,
            ex.getClass().getSimpleName());
      }
    }
  }

  @Scheduled(
      fixedDelayString = "${payment.refund.poll-delay:5000}",
      initialDelayString = "${payment.worker.initial-delay:0}")
  public void selectEventRefundOrders() {
    for (var runId : refundService.findEventRefundRunsToSelect(batchSize)) {
      try {
        refundService.selectEventRefundOrders(runId, batchSize);
      } catch (RuntimeException ex) {
        // Lỗi một run không chặn cái khác; TX đã rollback nên lần quét sau làm lại.
        log.warn(
            "Event refund selection failed runId={} exceptionType={}",
            runId,
            ex.getClass().getSimpleName());
      }
    }
  }
}
