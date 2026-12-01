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
      verify(messaging).claimOutbox(any(), any(), eq(20));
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
      verify(messaging).claimOutbox(any(), any(), eq(100));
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
        when(messaging.claimOutbox(any(), any(), eq(20))).thenReturn(List.of(stored));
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
      when(messaging.claimOutbox(any(), any(), eq(20))).thenReturn(List.of(stored));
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
      verify(messaging).markPublished(eq(messageId), eq(3), any());
      verify(messaging, never()).rescheduleOutbox(any(), anyInt(), any(), anyString());
    }
  }
}
