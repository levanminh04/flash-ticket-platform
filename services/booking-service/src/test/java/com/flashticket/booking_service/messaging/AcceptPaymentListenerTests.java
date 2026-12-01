package com.flashticket.booking_service.messaging;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.flashticket.booking_service.dto.message.*;
import com.flashticket.booking_service.exception.*;
import com.flashticket.booking_service.messaging.repository.OutboxMessageRepository;
import com.flashticket.booking_service.messaging.service.MessagingService;
import com.flashticket.booking_service.order.service.OrderService;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.rabbit.annotation.RabbitListenerAnnotationBeanPostProcessor;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.util.ReflectionTestUtils;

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
    var worker = new BookingOutboxWorker(outboxMessageRepository, messagingService);
    ReflectionTestUtils.setField(worker, "batchSize", 20);
    var messageId = UUID.randomUUID();
    when(outboxMessageRepository.findDueBookingMessageIds(
            eq(List.of("booking.payment-decision.v1", "booking.order-completed.v1")),
            any(),
            eq(org.springframework.data.domain.PageRequest.of(0, 20))))
        .thenReturn(List.of(messageId));
    worker.publishDueBookingMessages();
    verify(messagingService).publishBookingMessage(messageId);
  }

  @Test
  void continuesOutboxBatchAfterOneRowFails() {
    var worker = new BookingOutboxWorker(outboxMessageRepository, messagingService);
    ReflectionTestUtils.setField(worker, "batchSize", 20);
    var first = UUID.randomUUID();
    var second = UUID.randomUUID();
    when(outboxMessageRepository.findDueBookingMessageIds(anyList(), any(), any()))
        .thenReturn(List.of(first, second));
    doThrow(new DataAccessResourceFailureException("test failure"))
        .when(messagingService)
        .publishBookingMessage(first);
    worker.publishDueBookingMessages();
    verify(messagingService).publishBookingMessage(second);
    reset(messagingService);
    doAnswer(
            call -> {
              Thread.currentThread().interrupt();
              return null;
            })
        .when(messagingService)
        .publishBookingMessage(first);
    try {
      worker.publishDueBookingMessages();
      verify(messagingService, never()).publishBookingMessage(second);
    } finally {
      Thread.interrupted();
    }
  }
}
