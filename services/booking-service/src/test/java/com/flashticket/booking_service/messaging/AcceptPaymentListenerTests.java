package com.flashticket.booking_service.messaging;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.flashticket.booking_service.dto.message.*;
import com.flashticket.booking_service.entity.OutboxMessage;
import com.flashticket.booking_service.exception.*;
import com.flashticket.booking_service.mapper.OutboxMessageMapper;
import com.flashticket.booking_service.messaging.repository.OutboxMessageRepository;
import com.flashticket.booking_service.messaging.service.MessagingService;
import com.flashticket.booking_service.order.service.OrderService;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListenerAnnotationBeanPostProcessor;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
class AcceptPaymentListenerTests {
  @Mock OrderService orderService;
  @Mock OutboxMessageRepository outboxMessageRepository;
  @Mock MessagingService messagingService;
  @InjectMocks AcceptPaymentListener listener;

  @Test
  void delegatesAcceptPaymentToTransactionalService() {
    listener.handleAcceptPayment(null);
    verify(orderService).acceptPayment(null);
    assertThatCode(
            () -> AcceptPaymentListener.class.getMethod("handleAcceptPayment", Envelope.class))
        .doesNotThrowAnyException();
  }

  @Test
  void rejectsPermanentAcceptPaymentErrorsWithoutRequeue() {
    for (var code :
        List.of(
            ErrorCode.INVALID_MESSAGE,
            ErrorCode.MESSAGE_ID_CONFLICT,
            ErrorCode.PAYMENT_SNAPSHOT_MISMATCH,
            ErrorCode.RESERVATION_DATA_CONFLICT)) {
      var exception = new BusinessException(code);
      doThrow(exception).when(orderService).acceptPayment(null);
      assertThatThrownBy(() -> listener.handleAcceptPayment(null))
          .isInstanceOf(AmqpRejectAndDontRequeueException.class)
          .hasCause(exception);
    }
  }

  @Test
  void propagatesDatabaseAndCommitFailures() {
    var failure = new DataAccessResourceFailureException("test database failure");
    when(orderService.acceptPayment(null)).thenThrow(failure);
    assertThatThrownBy(() -> listener.handleAcceptPayment(null)).isSameAs(failure);
    doThrow(new BusinessException(ErrorCode.CONFIG_NOT_READY))
        .when(orderService)
        .acceptPayment(null);
    assertThatThrownBy(() -> listener.handleAcceptPayment(null))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  void observesListenerFailureWithoutAcknowledgingOrMaskingCommitFailure() {
    var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    try {
      ReflectionTestUtils.setField(listener, "meterRegistry", registry);
      ReflectionTestUtils.setField(listener, "stageMetricsEnabled", true);
      var failure = new DataAccessResourceFailureException("commit rejected");
      when(orderService.acceptPayment(null)).thenThrow(failure);
      assertThatThrownBy(() -> listener.handleAcceptPayment(null)).isSameAs(failure);
      assertThat(
              registry
                  .get("purchase.stage.duration")
                  .tag("stage", "accept_listener_total")
                  .tag("outcome", "error")
                  .timer()
                  .count())
          .isEqualTo(1);
      assertThat(
              registry
                  .find("purchase.stage.duration")
                  .tag("stage", "accept_message_age_on_delivery")
                  .timer())
          .isNull();
    } finally {
      registry.close();
    }
  }

  @Test
  void defaultsAcceptPaymentToOneConsumer() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      var factory = new SimpleRabbitListenerContainerFactory();
      factory.setConnectionFactory(mock(ConnectionFactory.class));
      factory.setAutoStartup(false);
      factory.setPrefetchCount(20);
      context.getBeanFactory().registerSingleton("rabbitListenerContainerFactory", factory);
      context.getBeanFactory().registerSingleton("orderService", orderService);
      context
          .getBeanFactory()
          .addEmbeddedValueResolver(context.getEnvironment()::resolveRequiredPlaceholders);
      var registry = new RabbitListenerEndpointRegistry();
      var processor = new RabbitListenerAnnotationBeanPostProcessor();
      processor.setBeanFactory(context.getBeanFactory());
      processor.setEnvironment(context.getEnvironment());
      processor.setEndpointRegistry(registry);
      context.getBeanFactory().addBeanPostProcessor(processor);
      context.register(AcceptPaymentListener.class);
      context.refresh();
      processor.afterSingletonsInstantiated();
      assertThat(registry.getListenerContainers()).hasSize(1);
      for (var listenerContainer : registry.getListenerContainers()) {
        var container = (SimpleMessageListenerContainer) listenerContainer;
        assertThat(container.getQueueNames()).containsExactly("booking.accept-payment.q");
        assertThat(ReflectionTestUtils.getField(container, "concurrentConsumers")).isEqualTo(1);
        assertThat(ReflectionTestUtils.getField(container, "prefetchCount")).isEqualTo(20);
        assertThat(container.getAcknowledgeMode()).isEqualTo(AcknowledgeMode.AUTO);
        assertThat(container.isRunning()).isFalse();
      }
      registry.destroy();
    }
  }

  @Test
  void raisesOnlyAcceptPaymentToTwoConsumers() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "capacity-fixture", Map.of("booking.listeners.accept-payment-concurrency", "2")));
      var factory = new SimpleRabbitListenerContainerFactory();
      factory.setConnectionFactory(mock(ConnectionFactory.class));
      factory.setAutoStartup(false);
      factory.setPrefetchCount(20);
      context.getBeanFactory().registerSingleton("rabbitListenerContainerFactory", factory);
      context.getBeanFactory().registerSingleton("orderService", orderService);
      context
          .getBeanFactory()
          .addEmbeddedValueResolver(context.getEnvironment()::resolveRequiredPlaceholders);
      var registry = new RabbitListenerEndpointRegistry();
      var processor = new RabbitListenerAnnotationBeanPostProcessor();
      processor.setBeanFactory(context.getBeanFactory());
      processor.setEnvironment(context.getEnvironment());
      processor.setEndpointRegistry(registry);
      context.getBeanFactory().addBeanPostProcessor(processor);
      context.register(AcceptPaymentListener.class, BookingIssuanceResultListener.class);
      context.refresh();
      processor.afterSingletonsInstantiated();
      assertThat(registry.getListenerContainers()).hasSize(3);
      for (var listenerContainer : registry.getListenerContainers()) {
        var container = (SimpleMessageListenerContainer) listenerContainer;
        String queue = container.getQueueNames()[0];
        int expected = queue.equals("booking.accept-payment.q") ? 2 : 1;
        assertThat(ReflectionTestUtils.getField(container, "concurrentConsumers"))
            .as(queue)
            .isEqualTo(expected);
        assertThat(ReflectionTestUtils.getField(container, "prefetchCount")).isEqualTo(20);
        assertThat(container.getAcknowledgeMode()).isEqualTo(AcknowledgeMode.AUTO);
      }
      registry.destroy();
    }
  }

  @Test
  void publishesOnlyDuePaymentDecisionOutboxIds() {
    var worker =
        new BookingOutboxWorker(
            messagingService, mock(OutboxMessageMapper.class), mock(RabbitTemplate.class));
    ReflectionTestUtils.setField(worker, "confirmTimeout", Duration.ofSeconds(1));
    for (int wave : List.of(8, 16, 32)) {
      for (int batch : List.of(1, 20, 100)) {
        reset(messagingService);
        when(messagingService.claimBookingMessages(anyInt(), any())).thenReturn(List.of());
        ReflectionTestUtils.setField(worker, "batchSize", batch);
        ReflectionTestUtils.setField(worker, "waveSize", wave);
        worker.publishDueBookingMessages();
        verify(messagingService).claimBookingMessages(Math.min(batch, wave), Duration.ofMinutes(2));
        verifyNoMoreInteractions(messagingService);
      }
    }
  }

  @Test
  void continuesOutboxBatchAfterOneRowFails() {
    var worker =
        new BookingOutboxWorker(
            messagingService, mock(OutboxMessageMapper.class), mock(RabbitTemplate.class));
    ReflectionTestUtils.setField(worker, "confirmTimeout", Duration.ofSeconds(1));
    ReflectionTestUtils.setField(worker, "batchSize", 20);
    try {
      Thread.currentThread().interrupt();
      worker.publishDueBookingMessages();
      verifyNoInteractions(messagingService);
    } finally {
      Thread.interrupted();
    }
    var failure = new DataAccessResourceFailureException("test claim failure");
    when(messagingService.claimBookingMessages(anyInt(), any())).thenThrow(failure);
    assertThatThrownBy(worker::publishDueBookingMessages).isSameAs(failure);
  }

  @Test
  void recordsPartialWaveOutcomesWithoutBrokerCallsInsideTransactions() throws Exception {
    var first = new OutboxMessage();
    first.setMessageId(UUID.randomUUID());
    first.setMessageType("booking.payment-decision.v1");
    first.setAttempts(1);
    var second = new OutboxMessage();
    second.setMessageId(UUID.randomUUID());
    second.setMessageType("booking.payment-decision.v1");
    second.setAttempts(1);
    var third = new OutboxMessage();
    third.setMessageId(UUID.randomUUID());
    var fourth = new OutboxMessage();
    fourth.setMessageId(UUID.randomUUID());
    var fifth = new OutboxMessage();
    fifth.setMessageId(UUID.randomUUID());
    for (var row : List.of(third, fourth, fifth)) {
      row.setMessageType("booking.payment-decision.v1");
      row.setAttempts(1);
    }
    var rows = List.of(first, second, third, fourth, fifth);
    var mapper = mock(OutboxMessageMapper.class);
    for (var row : rows) {
      var envelope =
          new Envelope<>(
              row.getMessageId(),
              row.getMessageType(),
              1,
              UUID.randomUUID(),
              "1",
              Instant.now(),
              UUID.randomUUID(),
              null,
              null,
              new PaymentDecision(
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  Instant.now(),
                  PaymentDecision.Outcome.LATE,
                  null));
      when(mapper.toEnvelope(row, PaymentDecision.class)).thenReturn(envelope);
    }
    when(mapper.toEnvelope(third, PaymentDecision.class))
        .thenThrow(new BusinessException(ErrorCode.INVALID_MESSAGE));
    var rabbit = mock(RabbitTemplate.class);
    when(rabbit.getMessageConverter())
        .thenReturn(new JacksonJsonMessageConverter(JsonMapper.builder().build()));
    var sentIds = new ArrayList<String>();
    doAnswer(
            invocation -> {
              assertThat(
                      org.springframework.transaction.support.TransactionSynchronizationManager
                          .isActualTransactionActive())
                  .isFalse();
              var sent = invocation.getArgument(2, Message.class);
              assertThat(sent.getMessageProperties().getHeaders())
                  .doesNotContainKeys("__TypeId__", "__ContentTypeId__", "__KeyTypeId__");
              assertThat(sent.getMessageProperties().getDeliveryMode())
                  .isEqualTo(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
              sentIds.add(sent.getMessageProperties().getMessageId());
              if (sent.getMessageProperties()
                  .getMessageId()
                  .equals(fourth.getMessageId().toString()))
                throw new org.springframework.amqp.AmqpConnectException(
                    new java.net.ConnectException("test unavailable"));
              var correlation = invocation.getArgument(3, CorrelationData.class);
              if (sent.getMessageProperties()
                  .getMessageId()
                  .equals(fifth.getMessageId().toString()))
                correlation.setReturned(
                    new org.springframework.amqp.core.ReturnedMessage(
                        sent, 312, "NO_ROUTE", "business.ex", first.getMessageType()));
              correlation
                  .getFuture()
                  .complete(new CorrelationData.Confirm(sentIds.size() != 2, null));
              return null;
            })
        .when(rabbit)
        .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    var outcomes = new ArrayList<String>();
    var service =
        mock(
            MessagingService.class,
            invocation -> {
              switch (invocation.getMethod().getName()) {
                case "claimBookingMessages" -> {
                  return rows;
                }
                case "markBookingMessagePublished" -> {
                  outcomes.add("mark:" + invocation.getArgument(0));
                  return null;
                }
                case "rescheduleBookingMessage" -> {
                  outcomes.add(
                      "retry:" + invocation.getArgument(0) + ":" + invocation.getArgument(2));
                  return null;
                }
                default -> {
                  return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
                }
              }
            });
    var worker = new BookingOutboxWorker(service, mapper, rabbit);
    ReflectionTestUtils.setField(worker, "confirmTimeout", Duration.ofSeconds(1));
    ReflectionTestUtils.setField(worker, "exchange", "business.ex");
    ReflectionTestUtils.setField(worker, "batchSize", 20);

    worker.publishDueBookingMessages();

    assertThat(sentIds)
        .containsExactly(
            first.getMessageId().toString(),
            second.getMessageId().toString(),
            fourth.getMessageId().toString(),
            fifth.getMessageId().toString());
    assertThat(outcomes)
        .containsExactly(
            "mark:" + first.getMessageId(),
            "retry:" + second.getMessageId() + ":MESSAGE_PUBLISH_FAILED",
            "retry:" + third.getMessageId() + ":INVALID_MESSAGE",
            "retry:" + fourth.getMessageId() + ":MESSAGE_BROKER_UNAVAILABLE",
            "retry:" + fifth.getMessageId() + ":MESSAGE_PUBLISH_FAILED");
  }

  @Test
  void boundsConfirmWaitsAndLeavesInterruptedRowsRecoverable() throws Exception {
    assertThatCode(
            () ->
                BookingOutboxWorker.class.getConstructor(
                    MessagingService.class, OutboxMessageMapper.class, RabbitTemplate.class))
        .doesNotThrowAnyException();
    for (int mode : List.of(0, 1, 2)) {
      boolean interrupt = mode == 1;
      boolean slowMapping = mode == 2;
      var rows = new ArrayList<OutboxMessage>();
      for (int index = 0; index < 3; index++) {
        var row = new OutboxMessage();
        row.setMessageId(UUID.randomUUID());
        row.setAttempts(1);
        row.setMessageType("booking.payment-decision.v1");
        rows.add(row);
      }
      var mapper = mock(OutboxMessageMapper.class);
      when(mapper.toEnvelope(any(), eq(PaymentDecision.class)))
          .thenAnswer(
              invocation -> {
                if (slowMapping) Thread.sleep(150);
                var row = invocation.getArgument(0, OutboxMessage.class);
                return new Envelope<>(
                    row.getMessageId(),
                    row.getMessageType(),
                    1,
                    UUID.randomUUID(),
                    "1",
                    Instant.now(),
                    UUID.randomUUID(),
                    null,
                    null,
                    new PaymentDecision(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        Instant.now(),
                        PaymentDecision.Outcome.LATE,
                        null));
              });
      var rabbit = mock(RabbitTemplate.class);
      when(rabbit.getMessageConverter())
          .thenReturn(new JacksonJsonMessageConverter(JsonMapper.builder().build()));
      var correlations = new ArrayList<CorrelationData>();
      long[] lastSendAt = new long[1];
      if (!slowMapping)
        doAnswer(
                invocation -> {
                  var correlation = invocation.getArgument(3, CorrelationData.class);
                  correlations.add(correlation);
                  lastSendAt[0] = System.nanoTime();
                  if (interrupt) Thread.currentThread().interrupt();
                  else if (correlations.size() == 3)
                    correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
                  return null;
                })
            .when(rabbit)
            .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
      var outcomes = new ArrayList<String>();
      var service =
          mock(
              MessagingService.class,
              invocation -> {
                if (invocation.getMethod().getName().equals("claimBookingMessages")) return rows;
                if (invocation.getMethod().getName().equals("markBookingMessagePublished"))
                  outcomes.add("mark");
                if (invocation.getMethod().getName().equals("rescheduleBookingMessage"))
                  outcomes.add("retry");
                return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
              });
      var worker =
          BookingOutboxWorker.class
              .getConstructor(
                  MessagingService.class, OutboxMessageMapper.class, RabbitTemplate.class)
              .newInstance(service, mapper, rabbit);
      ReflectionTestUtils.setField(worker, "batchSize", 20);
      ReflectionTestUtils.setField(
          worker, "confirmTimeout", Duration.ofMillis(slowMapping ? 50 : 200));
      if (slowMapping) ReflectionTestUtils.setField(worker, "claimLease", Duration.ofMillis(100));
      ReflectionTestUtils.setField(worker, "exchange", "business.ex");
      try {
        worker.publishDueBookingMessages();
        if (slowMapping) {
          verify(rabbit, never())
              .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
          assertThat(outcomes).isEmpty();
        } else if (interrupt) {
          assertThat(Thread.currentThread().isInterrupted()).isTrue();
          assertThat(correlations).hasSize(1);
          assertThat(outcomes).isEmpty();
        } else {
          assertThat(Duration.ofNanos(System.nanoTime() - lastSendAt[0]))
              .isLessThan(Duration.ofMillis(500));
          assertThat(correlations).hasSize(3);
          assertThat(outcomes).containsExactly("retry", "retry", "mark");
        }
        for (var correlation : correlations)
          correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
        assertThat(outcomes).hasSize(interrupt || slowMapping ? 0 : 3);
      } finally {
        Thread.interrupted();
      }
    }
  }

  @Test
  void isolatesCompletionDatabaseFailuresFromTransportOutcomes() throws Exception {
    assertThatCode(
            () ->
                BookingOutboxWorker.class.getConstructor(
                    MessagingService.class, OutboxMessageMapper.class, RabbitTemplate.class))
        .doesNotThrowAnyException();
    var rows = new ArrayList<OutboxMessage>();
    for (int index = 0; index < 3; index++) {
      var row = new OutboxMessage();
      row.setMessageId(UUID.randomUUID());
      row.setAttempts(1);
      row.setMessageType("booking.payment-decision.v1");
      rows.add(row);
    }
    var mapper = mock(OutboxMessageMapper.class);
    when(mapper.toEnvelope(any(), eq(PaymentDecision.class)))
        .thenAnswer(
            invocation -> {
              var row = invocation.getArgument(0, OutboxMessage.class);
              return new Envelope<>(
                  row.getMessageId(),
                  row.getMessageType(),
                  1,
                  UUID.randomUUID(),
                  "1",
                  Instant.now(),
                  UUID.randomUUID(),
                  null,
                  null,
                  new PaymentDecision(
                      UUID.randomUUID(),
                      UUID.randomUUID(),
                      Instant.now(),
                      PaymentDecision.Outcome.LATE,
                      null));
            });
    var rabbit = mock(RabbitTemplate.class);
    when(rabbit.getMessageConverter())
        .thenReturn(new JacksonJsonMessageConverter(JsonMapper.builder().build()));
    var sent = new ArrayList<CorrelationData>();
    doAnswer(
            invocation -> {
              var correlation = invocation.getArgument(3, CorrelationData.class);
              sent.add(correlation);
              correlation.getFuture().complete(new CorrelationData.Confirm(sent.size() != 2, null));
              return null;
            })
        .when(rabbit)
        .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    var outcomes = new ArrayList<String>();
    var service =
        mock(
            MessagingService.class,
            invocation -> {
              var method = invocation.getMethod().getName();
              if (method.equals("claimBookingMessages")) return rows;
              if (method.equals("markBookingMessagePublished")
                  || method.equals("rescheduleBookingMessage")) {
                assertThat(sent).hasSize(3);
                outcomes.add(method + ":" + invocation.getArgument(0));
                if (!invocation.getArgument(0).equals(rows.get(2).getMessageId()))
                  throw new DataAccessResourceFailureException("test completion failure");
              }
              return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
            });
    var worker =
        BookingOutboxWorker.class
            .getConstructor(MessagingService.class, OutboxMessageMapper.class, RabbitTemplate.class)
            .newInstance(service, mapper, rabbit);
    ReflectionTestUtils.setField(worker, "batchSize", 20);
    ReflectionTestUtils.setField(worker, "confirmTimeout", Duration.ofSeconds(1));
    ReflectionTestUtils.setField(worker, "exchange", "business.ex");
    worker.publishDueBookingMessages();
    assertThat(outcomes)
        .containsExactly(
            "markBookingMessagePublished:" + rows.get(0).getMessageId(),
            "rescheduleBookingMessage:" + rows.get(1).getMessageId(),
            "markBookingMessagePublished:" + rows.get(2).getMessageId());
  }

  @Test
  void sendsWholeWaveBeforeWaitingForConfirms() throws Exception {
    var messageIds = List.of(UUID.randomUUID(), UUID.randomUUID());
    var outboxMessages = new ArrayList<OutboxMessage>();
    var envelopes = new ArrayList<Envelope<PaymentDecision>>();
    for (var messageId : messageIds) {
      var message = new OutboxMessage();
      message.setMessageId(messageId);
      message.setMessageType("booking.payment-decision.v1");
      message.setAttempts(1);
      outboxMessages.add(message);
      envelopes.add(
          new Envelope<>(
              messageId,
              message.getMessageType(),
              1,
              UUID.randomUUID(),
              "1",
              Instant.now(),
              UUID.randomUUID(),
              null,
              null,
              new PaymentDecision(
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  Instant.now(),
                  PaymentDecision.Outcome.LATE,
                  null)));
    }
    var mapper = mock(OutboxMessageMapper.class);
    for (int index = 0; index < outboxMessages.size(); index++)
      when(mapper.toEnvelope(outboxMessages.get(index), PaymentDecision.class))
          .thenReturn(envelopes.get(index));
    var rabbit = mock(RabbitTemplate.class);
    var converter = new JacksonJsonMessageConverter(JsonMapper.builder().build());
    when(rabbit.getMessageConverter()).thenReturn(converter);
    var correlations = new CopyOnWriteArrayList<CorrelationData>();
    doAnswer(
            invocation -> {
              var correlation = invocation.getArgument(3, CorrelationData.class);
              correlations.add(correlation);
              if (correlations.size() == outboxMessages.size())
                for (var current : correlations)
                  current.getFuture().complete(new CorrelationData.Confirm(true, null));
              return null;
            })
        .when(rabbit)
        .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    var serviceCalls = new CopyOnWriteArrayList<String>();
    var service =
        mock(
            MessagingService.class,
            invocation -> {
              switch (invocation.getMethod().getName()) {
                case "claimBookingMessages" -> {
                  serviceCalls.add("claim");
                  return outboxMessages;
                }
                case "markBookingMessagePublished" -> {
                  serviceCalls.add("mark:" + invocation.getArgument(0));
                  return null;
                }
                case "rescheduleBookingMessage" -> {
                  serviceCalls.add("retry:" + invocation.getArgument(0));
                  return null;
                }
                default -> {
                  return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
                }
              }
            });

    var worker = new BookingOutboxWorker(service, mapper, rabbit);
    ReflectionTestUtils.setField(worker, "waveSize", 2);
    ReflectionTestUtils.setField(worker, "claimLease", Duration.ofMinutes(2));
    ReflectionTestUtils.setField(worker, "confirmTimeout", Duration.ofSeconds(1));
    ReflectionTestUtils.setField(worker, "exchange", "business.ex");
    ReflectionTestUtils.setField(worker, "batchSize", 20);

    worker.publishDueBookingMessages();

    assertThat(correlations).hasSize(2);
    assertThat(serviceCalls)
        .containsExactly("claim", "mark:" + messageIds.get(0), "mark:" + messageIds.get(1));
  }
}
