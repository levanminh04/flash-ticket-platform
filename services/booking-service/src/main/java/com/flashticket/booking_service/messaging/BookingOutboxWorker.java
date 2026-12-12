package com.flashticket.booking_service.messaging;

import com.flashticket.booking_service.dto.message.OrderCompleted;
import com.flashticket.booking_service.dto.message.PaymentDecision;
import com.flashticket.booking_service.exception.ErrorCode;
import com.flashticket.booking_service.mapper.OutboxMessageMapper;
import com.flashticket.booking_service.messaging.service.MessagingService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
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
    prefix = "booking.outbox",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BookingOutboxWorker {
  private final MessagingService messagingService;
  private final OutboxMessageMapper outboxMessageMapper;
  private final RabbitTemplate rabbitTemplate;

  @Value("${booking.outbox.batch-size:20}")
  private int batchSize;

  @Value("${booking.outbox.wave-size:16}")
  private int waveSize = 16;

  @Value("${booking.outbox.claim-lease:PT2M}")
  private Duration claimLease = Duration.ofMinutes(2);

  @Value("${booking.outbox.confirm-timeout:PT5S}")
  private Duration confirmTimeout;

  @Value("${spring.rabbitmq.template.exchange:business.ex}")
  private String exchange;

  @Value("${booking.outbox.idle-backoff-max:PT1S}")
  private Duration outboxIdleMax = Duration.ofSeconds(1);

  @Value("${booking.outbox.error-cooldown:PT1S}")
  private Duration outboxErrorCooldown = Duration.ofSeconds(1);

  @Value("${booking.outbox.max-waves:4}")
  private int maxWaves;
  @Value("${booking.outbox.drain-budget:PT0.1S}")
  private Duration drainBudget;

  private long nextPollAtNanos;
  private int emptyPollStep;

  @Scheduled(fixedDelayString = "${booking.outbox.poll-interval:PT2S}")
  public void publishDueBookingMessages() {
    long drainStarted = System.nanoTime();
    for (int wave = 0; wave < maxWaves; wave++) {
      if (Thread.currentThread().isInterrupted() || (wave > 0 && System.nanoTime() - drainStarted >= drainBudget.toNanos())) break;
      if (!publishBookingWave()) break;
    }
  }

  private boolean publishBookingWave() {
    boolean waveFailed = false;
    if (batchSize < 1
        || waveSize < 1
        || waveSize > 32
        || claimLease == null
        || claimLease.isNegative()
        || claimLease.isZero()
        || confirmTimeout == null
        || confirmTimeout.isNegative()
        || confirmTimeout.isZero()
        || claimLease.compareTo(confirmTimeout) <= 0)
      throw new IllegalArgumentException("Invalid outbox configuration");
    if (outboxIdleMax.compareTo(Duration.ofMillis(100)) < 0
        || outboxErrorCooldown.compareTo(Duration.ofSeconds(1)) < 0)
      throw new IllegalArgumentException("Invalid outbox backoff configuration");
    if (Thread.currentThread().isInterrupted()) return false;
    if (emptyPollStep != 0 && System.nanoTime() - nextPollAtNanos < 0) return false;
    long startedAt = System.nanoTime();
    long leaseNanos = claimLease.toNanos();
    long timeoutNanos = confirmTimeout.toNanos();
    // Claim qua proxy đã commit lease/attempt trước khi chạm broker.
    java.util.List<com.flashticket.booking_service.entity.OutboxMessage> claimedMessages;
    try {
      claimedMessages =
          messagingService.claimBookingMessages(
              Math.min(100, Math.min(batchSize, waveSize)), claimLease);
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
    var correlations = new ArrayList<CorrelationData>(claimedMessages.size());
    long[] deadlines = new long[claimedMessages.size()];
    ErrorCode[] failures = new ErrorCode[claimedMessages.size()];
    boolean[] resolved = new boolean[claimedMessages.size()];
    for (int index = 0; index < claimedMessages.size(); index++) correlations.add(null);
    for (int index = 0; index < claimedMessages.size(); index++) {
      if (Thread.currentThread().isInterrupted()
          || System.nanoTime() - startedAt >= leaseNanos - timeoutNanos) break;
      var row = claimedMessages.get(index);
      try {
        var envelope =
            "booking.payment-decision.v1".equals(row.getMessageType())
                ? outboxMessageMapper.toEnvelope(row, PaymentDecision.class)
                : outboxMessageMapper.toEnvelope(row, OrderCompleted.class);
        var properties = new MessageProperties();
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        properties.setMessageId(envelope.messageId().toString());
        properties.setCorrelationId(envelope.correlationId().toString());
        var message = rabbitTemplate.getMessageConverter().toMessage(envelope, properties);
        message
            .getMessageProperties()
            .getHeaders()
            .keySet()
            .removeAll(Set.of("__TypeId__", "__ContentTypeId__", "__KeyTypeId__"));
        // Mapping/converter cũng tiêu lease; kiểm lại ngay trước send.
        if (Thread.currentThread().isInterrupted()
            || System.nanoTime() - startedAt >= leaseNanos - timeoutNanos) break;
        var correlation = new CorrelationData(UUID.randomUUID().toString());
        correlations.set(index, correlation);
        deadlines[index] = System.nanoTime() + timeoutNanos;
        rabbitTemplate.send(exchange, envelope.messageType(), message, correlation);
      } catch (com.flashticket.booking_service.exception.BusinessException
          | jakarta.validation.ConstraintViolationException
          | tools.jackson.core.JacksonException invalid) {
        failures[index] = ErrorCode.INVALID_MESSAGE;
        resolved[index] = true;
      } catch (AmqpException unavailable) {
        failures[index] = ErrorCode.MESSAGE_BROKER_UNAVAILABLE;
        resolved[index] = true;
      } catch (RuntimeException unavailable) {
        failures[index] = ErrorCode.MESSAGE_BROKER_UNAVAILABLE;
        resolved[index] = true;
      }
    }
    // Gửi toàn wave trước khi đợi; mỗi future chỉ dùng phần deadline còn lại.
    for (int index = 0; index < claimedMessages.size(); index++) {
      var correlation = correlations.get(index);
      if (resolved[index] || correlation == null) continue;
      if (Thread.currentThread().isInterrupted() && !correlation.getFuture().isDone()) continue;
      try {
        var confirm =
            correlation
                .getFuture()
                .get(Math.max(0, deadlines[index] - System.nanoTime()), TimeUnit.NANOSECONDS);
        if (!confirm.ack() || correlation.getReturned() != null)
          failures[index] = ErrorCode.MESSAGE_PUBLISH_FAILED;
        resolved[index] = true;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (TimeoutException timeout) {
        failures[index] = ErrorCode.DEPENDENCY_TIMEOUT;
        resolved[index] = true;
      } catch (ExecutionException | RuntimeException unavailable) {
        failures[index] = ErrorCode.MESSAGE_BROKER_UNAVAILABLE;
        resolved[index] = true;
      }
    }
    var acknowledgedAttempts = new java.util.LinkedHashMap<UUID, Integer>();
    // Thu xong outcomes mới ghi DB; lỗi completion không đổi thành lỗi broker.
    for (int index = 0; index < claimedMessages.size(); index++) {
      if (!resolved[index]) continue;
      var row = claimedMessages.get(index);
      try {
        if (failures[index] == null)
          acknowledgedAttempts.put(row.getMessageId(), row.getAttempts());
        else
          messagingService.rescheduleBookingMessage(
              row.getMessageId(), row.getAttempts(), failures[index].name());
      } catch (RuntimeException databaseFailure) {
        waveFailed = true;
        LoggerFactory.getLogger(BookingOutboxWorker.class)
            .warn(
                "Outbox messageId={} completionErrorCode={}",
                row.getMessageId(),
                ErrorCode.from(databaseFailure));
      }
    }
    if (!acknowledgedAttempts.isEmpty()) {
      try {
        messagingService.markBookingMessagesPublished(acknowledgedAttempts);
      } catch (RuntimeException databaseFailure) {
        waveFailed = true;
        emptyPollStep = -1;
        nextPollAtNanos = System.nanoTime() + outboxErrorCooldown.toNanos();
        LoggerFactory.getLogger(BookingOutboxWorker.class)
            .warn("Outbox batch completionErrorCode={}", ErrorCode.from(databaseFailure));
      }
    }

    return !waveFailed && acknowledgedAttempts.size() == claimedMessages.size()
        && claimedMessages.size() == Math.min(100, Math.min(batchSize, waveSize));
  }
}
