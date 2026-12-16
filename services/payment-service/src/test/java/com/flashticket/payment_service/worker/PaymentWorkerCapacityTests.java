package com.flashticket.payment_service.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.flashticket.payment_service.dto.common.Envelope;
import com.flashticket.payment_service.entity.OutboxMessage;
import com.flashticket.payment_service.service.MessagingService;
import com.flashticket.payment_service.service.PaymentSagaService;
import com.flashticket.payment_service.service.RefundService;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.databind.json.JsonMapper;

class PaymentWorkerCapacityTests {
  @Test
  void pipelinesOnlyOneBoundedOutboxWave() throws Exception {
    for (int wave : List.of(8, 16, 32, 100)) {
      for (int batch : List.of(1, 20, 100)) {
        try (var context = new AnnotationConfigApplicationContext()) {
          context
              .getBeanFactory()
              .setConversionService(ApplicationConversionService.getSharedInstance());
          context
              .getEnvironment()
              .getPropertySources()
              .addFirst(
                  new MapPropertySource(
                      "wave-fixture",
                      Map.of(
                          "payment.outbox.wave-size",
                          wave,
                          "payment.outbox.publish-batch-size",
                          batch)));
          var messaging = mock(MessagingService.class);
          context.getBeanFactory().registerSingleton("messaging", messaging);
          context.getBeanFactory().registerSingleton("sagas", mock(PaymentSagaService.class));
          context.getBeanFactory().registerSingleton("refunds", mock(RefundService.class));
          context.getBeanFactory().registerSingleton("rabbit", mock(RabbitTemplate.class));
          context.register(PaymentWorker.class);
          context.refresh();
          context.getBean(PaymentWorker.class).publishOutbox();
          verify(messaging).claimOutbox(any(), any(), eq(Math.min(wave, batch)));
          verifyNoMoreInteractions(messaging);
        }
      }
    }
  }

  @Test
  void preservesPerMessageOutcomesAcrossSendAndConfirmFailures() throws Exception {
    var rows = new java.util.ArrayList<OutboxMessage>();
    for (int index = 0; index < 5; index++) {
      var envelope =
          new Envelope<>(
              UUID.randomUUID(),
              "booking.accept-payment.v1",
              1,
              UUID.randomUUID(),
              "1",
              Instant.now(),
              UUID.randomUUID(),
              null,
              null,
              Map.of());
      var row = OutboxMessage.pending(envelope, JsonMapper.builder().build().createObjectNode());
      row.setAttempts(2);
      rows.add(row);
    }
    var rabbit = mock(RabbitTemplate.class);
    var sent = new java.util.ArrayList<CorrelationData>();
    var sentIds = new java.util.ArrayList<String>();
    doAnswer(
            invocation -> {
              assertThat(
                      org.springframework.transaction.support.TransactionSynchronizationManager
                          .isActualTransactionActive())
                  .isFalse();
              var message = invocation.getArgument(2, Message.class);
              var correlation = invocation.getArgument(3, CorrelationData.class);
              assertThat(message.getMessageProperties().getDeliveryMode())
                  .isEqualTo(MessageDeliveryMode.PERSISTENT);
              assertThat(correlation.getId())
                  .isNotEqualTo(message.getMessageProperties().getMessageId());
              sent.add(correlation);
              sentIds.add(message.getMessageProperties().getMessageId());
              int index = (sent.size() - 1) % 5;
              if (index == 3)
                throw new org.springframework.amqp.AmqpConnectException(
                    new java.net.ConnectException("test unavailable"));
              if (index == 2)
                correlation.setReturned(
                    new ReturnedMessage(
                        message, 312, "NO_ROUTE", "business.ex", "booking.accept-payment.v1"));
              if (index == 4) {
                for (int current = sent.size() - 5; current < sent.size(); current++)
                  if (current % 5 != 3)
                    sent.get(current)
                        .getFuture()
                        .complete(new CorrelationData.Confirm(current % 5 != 1, null));
              }
              return null;
            })
        .when(rabbit)
        .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    var outcomes = new java.util.ArrayList<String>();
    var messaging =
        mock(
            MessagingService.class,
            invocation -> {
              var method = invocation.getMethod().getName();
              if (method.equals("claimOutbox")) return rows;
              if (method.equals("markPublishedBatch")) {
                assertThat(sent.size() % 5).isZero();
                Map<UUID, Integer> claims = invocation.getArgument(0);
                claims.forEach(
                    (id, attempt) -> {
                      assertThat(attempt).isEqualTo(2);
                      outcomes.add("markPublished:" + id);
                    });
              } else if (method.equals("rescheduleOutbox")) {
                assertThat(sent.size() % 5).isZero();
                outcomes.add(method + ":" + invocation.getArgument(0));
              }
              return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
            });
    var worker =
        new PaymentWorker(
            messaging, mock(PaymentSagaService.class), mock(RefundService.class), rabbit);
    org.springframework.test.util.ReflectionTestUtils.setField(
        worker, "outboxPublishBatchSize", 20);
    org.springframework.test.util.ReflectionTestUtils.setField(
        worker, "lease", java.time.Duration.ofMinutes(2));
    org.springframework.test.util.ReflectionTestUtils.setField(
        worker, "confirmTimeout", java.time.Duration.ofMillis(200));
    org.springframework.test.util.ReflectionTestUtils.setField(worker, "exchange", "business.ex");
    org.springframework.test.util.ReflectionTestUtils.setField(worker, "maxWaves", 1);
    org.springframework.test.util.ReflectionTestUtils.setField(
        worker, "drainBudget", java.time.Duration.ofMillis(100));
    for (int attempt = 0; attempt < 2; attempt++) {
      worker.publishOutbox();
      assertThat(outcomes.subList(attempt * 5, (attempt + 1) * 5))
          .containsExactly(
              "markPublished:" + rows.get(0).getMessageId(),
              "markPublished:" + rows.get(4).getMessageId(),
              "rescheduleOutbox:" + rows.get(1).getMessageId(),
              "rescheduleOutbox:" + rows.get(2).getMessageId(),
              "rescheduleOutbox:" + rows.get(3).getMessageId());
    }
    assertThat(sentIds.subList(0, 5)).isEqualTo(sentIds.subList(5, 10));
    var correlationIds = new java.util.HashSet<String>();
    for (var correlation : sent) correlationIds.add(correlation.getId());
    assertThat(correlationIds).hasSize(10);
  }

  @Test
  void keepsDeadlineAndInterruptHandlingOutsideDatabaseCompletion() throws Exception {
    for (int mode : List.of(0, 1, 2)) {
      var rows = new java.util.ArrayList<OutboxMessage>();
      for (int index = 0; index < 3; index++) {
        var envelope =
            new Envelope<>(
                UUID.randomUUID(),
                "booking.accept-payment.v1",
                1,
                UUID.randomUUID(),
                "1",
                Instant.now(),
                UUID.randomUUID(),
                null,
                null,
                Map.of());
        var row = OutboxMessage.pending(envelope, JsonMapper.builder().build().createObjectNode());
        row.setAttempts(2);
        rows.add(row);
      }
      var rabbit = mock(RabbitTemplate.class);
      var sent = new java.util.ArrayList<CorrelationData>();
      long[] lastSendAt = new long[1];
      doAnswer(
              invocation -> {
                var correlation = invocation.getArgument(3, CorrelationData.class);
                sent.add(correlation);
                lastSendAt[0] = System.nanoTime();
                if (mode == 1) Thread.currentThread().interrupt();
                else if (sent.size() == 3) {
                  if (mode == 2)
                    for (int index = 0; index < 3; index++)
                      sent.get(index)
                          .getFuture()
                          .complete(new CorrelationData.Confirm(index != 1, null));
                  else correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
                }
                return null;
              })
          .when(rabbit)
          .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
      var outcomes = new java.util.ArrayList<String>();
      var messaging =
          mock(
              MessagingService.class,
              invocation -> {
                var method = invocation.getMethod().getName();
                if (method.equals("claimOutbox")) return rows;
                if (method.equals("markPublishedBatch") || method.equals("rescheduleOutbox")) {
                  assertThat(sent).hasSize(3);
                  outcomes.add(method);
                  if (mode == 2 && method.equals("markPublishedBatch"))
                    throw new org.springframework.dao.DataAccessResourceFailureException(
                        "test completion failure");
                }
                return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
              });
      var worker =
          new PaymentWorker(
              messaging, mock(PaymentSagaService.class), mock(RefundService.class), rabbit);
      org.springframework.test.util.ReflectionTestUtils.setField(
          worker, "outboxPublishBatchSize", 20);
      org.springframework.test.util.ReflectionTestUtils.setField(
          worker, "lease", java.time.Duration.ofMinutes(2));
      org.springframework.test.util.ReflectionTestUtils.setField(
          worker, "confirmTimeout", java.time.Duration.ofMillis(200));
      org.springframework.test.util.ReflectionTestUtils.setField(worker, "exchange", "business.ex");
      org.springframework.test.util.ReflectionTestUtils.setField(worker, "maxWaves", 1);
      org.springframework.test.util.ReflectionTestUtils.setField(
          worker, "drainBudget", java.time.Duration.ofMillis(100));
      try {
        worker.publishOutbox();
        if (mode == 1) {
          assertThat(Thread.currentThread().isInterrupted()).isTrue();
          assertThat(outcomes).isEmpty();
          assertThat(sent).hasSize(1);
        } else {
          assertThat(java.time.Duration.ofNanos(System.nanoTime() - lastSendAt[0]))
              .isLessThan(java.time.Duration.ofMillis(500));
          assertThat(outcomes)
              .containsExactlyElementsOf(
                  mode == 2
                      ? List.of("markPublishedBatch", "rescheduleOutbox")
                      : List.of("markPublishedBatch", "rescheduleOutbox", "rescheduleOutbox"));
        }
        for (var correlation : sent)
          correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
        assertThat(outcomes).hasSize(mode == 1 ? 0 : mode == 2 ? 2 : 3);
      } finally {
        Thread.interrupted();
      }
    }
  }

  @Test
  void preservesLegacyOutboxDefaults() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      context
          .getBeanFactory()
          .setConversionService(ApplicationConversionService.getSharedInstance());
      for (var source :
          new YamlPropertySourceLoader()
              .load(
                  "payment",
                  new FileSystemResource(Path.of("src/main/resources/application.yaml"))))
        context.getEnvironment().getPropertySources().addLast(source);
      var messaging = mock(MessagingService.class);
      var sagas = mock(PaymentSagaService.class);
      var refunds = mock(RefundService.class);
      context.getBeanFactory().registerSingleton("messaging", messaging);
      context.getBeanFactory().registerSingleton("sagas", sagas);
      context.getBeanFactory().registerSingleton("refunds", refunds);
      context.getBeanFactory().registerSingleton("rabbit", mock(RabbitTemplate.class));
      context.register(PaymentWorker.class);
      context.refresh();
      context.getBean(PaymentWorker.class).publishOutbox();
      verify(messaging).claimOutbox(any(), any(), eq(16));
      String delay =
          context
              .getEnvironment()
              .resolveRequiredPlaceholders(
                  PaymentWorker.class
                      .getMethod("publishOutbox")
                      .getAnnotation(Scheduled.class)
                      .fixedDelayString());
      assertThat(delay).isEqualTo("1000");
    }
  }

  @Test
  void separatesPublishBatchFromRecoveryAndRefunds() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      context
          .getBeanFactory()
          .setConversionService(ApplicationConversionService.getSharedInstance());
      for (var source :
          new YamlPropertySourceLoader()
              .load(
                  "payment",
                  new FileSystemResource(Path.of("src/main/resources/application.yaml"))))
        context.getEnvironment().getPropertySources().addLast(source);
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "worker-fixture",
                  Map.of(
                      "PAYMENT_OUTBOX_PUBLISH_BATCH_SIZE",
                      "100",
                      "PAYMENT_OUTBOX_POLL_DELAY",
                      "20",
                      "SPRING_TASK_SCHEDULING_POOL_SIZE",
                      "2")));
      var messaging = mock(MessagingService.class);
      var sagas = mock(PaymentSagaService.class);
      var refunds = mock(RefundService.class);
      UUID runId = UUID.randomUUID();
      when(refunds.findEventRefundRunsToSelect(20)).thenReturn(List.of(runId));
      context.getBeanFactory().registerSingleton("messaging", messaging);
      context.getBeanFactory().registerSingleton("sagas", sagas);
      context.getBeanFactory().registerSingleton("refunds", refunds);
      context.getBeanFactory().registerSingleton("rabbit", mock(RabbitTemplate.class));
      context.register(PaymentWorker.class);
      context.refresh();
      var worker = context.getBean(PaymentWorker.class);
      worker.publishOutbox();
      worker.recoverSagas();
      worker.sendRefunds();
      worker.pollRefunds();
      worker.selectEventRefundOrders();
      verify(messaging).claimOutbox(any(), any(), eq(16));
      verify(sagas).findRecoverableOrderIds(any(), eq(20));
      verify(refunds).findRefundsToSend(20);
      verify(refunds).findRefundsToPoll(any(), eq(20));
      verify(refunds).findEventRefundRunsToSelect(20);
      verify(refunds).selectEventRefundOrders(runId, 20);
      String delay =
          context
              .getEnvironment()
              .resolveRequiredPlaceholders(
                  PaymentWorker.class
                      .getMethod("publishOutbox")
                      .getAnnotation(Scheduled.class)
                      .fixedDelayString());
      assertThat(delay).isEqualTo("20");
      assertThat(
              context
                  .getEnvironment()
                  .getProperty("spring.task.scheduling.pool.size", Integer.class))
          .isEqualTo(2);
    }
  }

  @Test
  void reschedulesUnconfirmedOutboxWithoutPublishing() throws Exception {
    for (boolean returned : List.of(false, true)) {
      try (var context = new AnnotationConfigApplicationContext()) {
        context
            .getBeanFactory()
            .setConversionService(ApplicationConversionService.getSharedInstance());
        var messaging = mock(MessagingService.class);
        var rabbit = mock(RabbitTemplate.class);
        UUID messageId = UUID.randomUUID();
        var envelope =
            new Envelope<>(
                messageId,
                "booking.accept-payment.v1",
                1,
                UUID.randomUUID(),
                "1",
                Instant.now(),
                UUID.randomUUID(),
                null,
                null,
                Map.of());
        var stored =
            OutboxMessage.pending(envelope, JsonMapper.builder().build().createObjectNode());
        stored.setAttempts(3);
        when(messaging.claimOutbox(any(), any(), eq(16))).thenReturn(List.of(stored));
        doAnswer(
                invocation -> {
                  CorrelationData correlation = invocation.getArgument(3);
                  if (returned)
                    correlation.setReturned(
                        new ReturnedMessage(
                            invocation.getArgument(2),
                            312,
                            "NO_ROUTE",
                            "business.ex",
                            "booking.accept-payment.v1"));
                  correlation
                      .getFuture()
                      .complete(
                          new CorrelationData.Confirm(returned, returned ? null : "fixture nack"));
                  return null;
                })
            .when(rabbit)
            .send(
                eq("business.ex"),
                eq("booking.accept-payment.v1"),
                any(Message.class),
                any(CorrelationData.class));
        context.getBeanFactory().registerSingleton("messaging", messaging);
        context.getBeanFactory().registerSingleton("sagas", mock(PaymentSagaService.class));
        context.getBeanFactory().registerSingleton("refunds", mock(RefundService.class));
        context.getBeanFactory().registerSingleton("rabbit", rabbit);
        context.register(PaymentWorker.class);
        context.refresh();
        context.getBean(PaymentWorker.class).publishOutbox();
        verify(messaging, never()).markPublished(any(), anyInt(), any());
        verify(messaging)
            .rescheduleOutbox(eq(messageId), eq(3), any(), eq("BROKER_DELIVERY_UNCONFIRMED"));
      }
    }
  }

  @Test
  void marksOutboxPublishedOnlyAfterConfirmation() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      context
          .getBeanFactory()
          .setConversionService(ApplicationConversionService.getSharedInstance());
      var messaging = mock(MessagingService.class);
      var rabbit = mock(RabbitTemplate.class);
      UUID messageId = UUID.randomUUID();
      var envelope =
          new Envelope<>(
              messageId,
              "booking.accept-payment.v1",
              1,
              UUID.randomUUID(),
              "1",
              Instant.now(),
              UUID.randomUUID(),
              null,
              null,
              Map.of());
      var stored = OutboxMessage.pending(envelope, JsonMapper.builder().build().createObjectNode());
      stored.setAttempts(3);
      when(messaging.claimOutbox(any(), any(), eq(16))).thenReturn(List.of(stored));
      doAnswer(
              invocation -> {
                Message message = invocation.getArgument(2);
                assertThat(message.getMessageProperties().getMessageId())
                    .isEqualTo(messageId.toString());
                assertThat(message.getMessageProperties().getDeliveryMode())
                    .isEqualTo(MessageDeliveryMode.PERSISTENT);
                // Trước ACK transport không được đánh dấu outbox đã publish.
                verify(messaging, never()).markPublished(any(), anyInt(), any());
                CorrelationData correlation = invocation.getArgument(3);
                correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
                return null;
              })
          .when(rabbit)
          .send(
              eq("business.ex"),
              eq("booking.accept-payment.v1"),
              any(Message.class),
              any(CorrelationData.class));
      context.getBeanFactory().registerSingleton("messaging", messaging);
      context.getBeanFactory().registerSingleton("sagas", mock(PaymentSagaService.class));
      context.getBeanFactory().registerSingleton("refunds", mock(RefundService.class));
      context.getBeanFactory().registerSingleton("rabbit", rabbit);
      context.register(PaymentWorker.class);
      context.refresh();
      context.getBean(PaymentWorker.class).publishOutbox();
      verify(messaging).markPublishedBatch(eq(Map.of(messageId, 3)), any());
      verify(messaging, never()).rescheduleOutbox(any(), anyInt(), any(), anyString());
    }
  }
}
