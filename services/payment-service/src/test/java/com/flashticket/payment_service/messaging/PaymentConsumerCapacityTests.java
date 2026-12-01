package com.flashticket.payment_service.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.flashticket.payment_service.dto.common.ContractCodec;
import com.flashticket.payment_service.service.FinanceService;
import com.flashticket.payment_service.service.PaymentSagaService;
import com.flashticket.payment_service.service.RefundService;
import com.flashticket.payment_service.validation.MessageInvariantValidator;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.rabbit.annotation.RabbitListenerAnnotationBeanPostProcessor;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

class PaymentConsumerCapacityTests {
  @Test
  void defaultsPaymentQueuesToOneConsumer() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      var factory = new SimpleRabbitListenerContainerFactory();
      factory.setConnectionFactory(mock(ConnectionFactory.class));
      factory.setAutoStartup(false);
      factory.setPrefetchCount(20);
      context.getBeanFactory().registerSingleton("rabbitListenerContainerFactory", factory);
      context.getBeanFactory().registerSingleton("codec", mock(ContractCodec.class));
      context
          .getBeanFactory()
          .registerSingleton("validator", mock(MessageInvariantValidator.class));
      context.getBeanFactory().registerSingleton("sagas", mock(PaymentSagaService.class));
      context.getBeanFactory().registerSingleton("refunds", mock(RefundService.class));
      context.getBeanFactory().registerSingleton("finance", mock(FinanceService.class));
      context
          .getBeanFactory()
          .addEmbeddedValueResolver(context.getEnvironment()::resolveRequiredPlaceholders);
      var registry = new RabbitListenerEndpointRegistry();
      var processor = new RabbitListenerAnnotationBeanPostProcessor();
      processor.setBeanFactory(context.getBeanFactory());
      processor.setEnvironment(context.getEnvironment());
      processor.setEndpointRegistry(registry);
      context.getBeanFactory().addBeanPostProcessor(processor);
      context.register(PaymentMessageListener.class);
      context.refresh();
      processor.afterSingletonsInstantiated();
      assertThat(registry.getListenerContainers()).hasSize(5);
      for (var listenerContainer : registry.getListenerContainers()) {
        var container = (SimpleMessageListenerContainer) listenerContainer;
        assertThat(ReflectionTestUtils.getField(container, "concurrentConsumers")).isEqualTo(1);
        assertThat(ReflectionTestUtils.getField(container, "prefetchCount")).isEqualTo(20);
        assertThat(container.getAcknowledgeMode()).isEqualTo(AcknowledgeMode.MANUAL);
        assertThat(container.isRunning()).isFalse();
      }
      registry.destroy();
    }
  }

  @Test
  void raisesOnlyDecisionAndIssuanceConsumers() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "capacity-fixture",
                  Map.of(
                      "payment.listeners.decision-concurrency",
                      "2",
                      "payment.listeners.issuance-concurrency",
                      "2")));
      var factory = new SimpleRabbitListenerContainerFactory();
      factory.setConnectionFactory(mock(ConnectionFactory.class));
      factory.setAutoStartup(false);
      factory.setPrefetchCount(20);
      context.getBeanFactory().registerSingleton("rabbitListenerContainerFactory", factory);
      context.getBeanFactory().registerSingleton("codec", mock(ContractCodec.class));
      context
          .getBeanFactory()
          .registerSingleton("validator", mock(MessageInvariantValidator.class));
      context.getBeanFactory().registerSingleton("sagas", mock(PaymentSagaService.class));
      context.getBeanFactory().registerSingleton("refunds", mock(RefundService.class));
      context.getBeanFactory().registerSingleton("finance", mock(FinanceService.class));
      context
          .getBeanFactory()
          .addEmbeddedValueResolver(context.getEnvironment()::resolveRequiredPlaceholders);
      var registry = new RabbitListenerEndpointRegistry();
      var processor = new RabbitListenerAnnotationBeanPostProcessor();
      processor.setBeanFactory(context.getBeanFactory());
      processor.setEnvironment(context.getEnvironment());
      processor.setEndpointRegistry(registry);
      context.getBeanFactory().addBeanPostProcessor(processor);
      context.register(PaymentMessageListener.class);
      context.refresh();
      processor.afterSingletonsInstantiated();
      assertThat(registry.getListenerContainers()).hasSize(5);
      int hotQueues = 0;
      for (var listenerContainer : registry.getListenerContainers()) {
        var container = (SimpleMessageListenerContainer) listenerContainer;
        String queue = container.getQueueNames()[0];
        boolean hot =
            queue.equals("payment.decision.q") || queue.equals("payment.ticket-issuance-failed.q");
        if (hot) hotQueues++;
        assertThat(ReflectionTestUtils.getField(container, "concurrentConsumers"))
            .as(queue)
            .isEqualTo(hot ? 2 : 1);
        assertThat(ReflectionTestUtils.getField(container, "prefetchCount")).isEqualTo(20);
        assertThat(container.getAcknowledgeMode()).isEqualTo(AcknowledgeMode.MANUAL);
      }
      assertThat(hotQueues).isEqualTo(2);
      registry.destroy();
    }
  }
}
