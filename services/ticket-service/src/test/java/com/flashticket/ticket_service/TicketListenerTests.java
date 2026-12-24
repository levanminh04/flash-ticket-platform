package com.flashticket.ticket_service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.flashticket.ticket_service.application.TicketService;
import com.flashticket.ticket_service.contract.TicketContracts;
import com.flashticket.ticket_service.contract.TicketContracts.*;
import com.flashticket.ticket_service.messaging.TicketBusinessListeners;
import com.flashticket.ticket_service.messaging.TicketRawMessageConverter;
import com.flashticket.ticket_service.web.TicketProblem;
import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListenerAnnotationBeanPostProcessor;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

class TicketListenerTests {
  private final JsonMapper json = JsonMapper.builder().build();
  private final TicketService tickets = mock(TicketService.class);
  private final Channel channel = mock(Channel.class);
  private final TicketBusinessListeners listener = new TicketBusinessListeners(json, tickets);
  private static final UUID EVENT = UUID.fromString("20000000-0000-0000-0000-000000000001");
  private static final UUID ORDER = UUID.fromString("10000000-0000-0000-0000-000000000001");

  @Test
  void acknowledgesAccessOnlyAfterTransactionalServiceReturns() throws IOException {
    var envelope = envelope(TicketContracts.ACCESS, EVENT, access("PUBLISHED"));
    listener.access(message(envelope), channel);
    var order = inOrder(tickets, channel);
    order.verify(tickets).access(envelope);
    order.verify(channel).basicAck(17L, false);
    verifyNoMoreInteractions(tickets, channel);
  }

  @Test
  void acknowledgesCancellationOnlyAfterTransactionalServiceReturns() throws IOException {
    var sales =
        json.createObjectNode()
            .put("schemaVersion", 1)
            .put("eventId", EVENT.toString())
            .put("sourceConfigVersion", "2")
            .put("eventStatus", "CANCELLED")
            .put("organizerSubject", "organizer")
            .put("eventTitle", "Concert")
            .put("eventStartsAt", "2026-11-01T12:00:00Z")
            .put("eventEndsAt", "2026-11-01T14:00:00Z")
            .put("mode", "QUANTITY")
            .put("saleStartsAt", "2026-10-01T12:00:00Z")
            .put("saleEndsAt", "2026-11-01T11:00:00Z")
            .put("purchaseLimit", 5);
    sales.putNull("venueName");
    for (String name : List.of("ticketTypes", "sectors", "seats", "promotions"))
      sales.set(name, json.createArrayNode());
    var payload =
        new EventCancellation(
            EVENT,
            UUID.randomUUID(),
            "2",
            Instant.parse("2026-10-30T12:00:00Z"),
            "organizer",
            sales,
            access("CANCELLED"));
    var envelope = envelope(TicketContracts.CANCELLED, EVENT, payload);
    listener.cancellation(message(envelope), channel);
    var order = inOrder(tickets, channel);
    order.verify(tickets).cancel(envelope);
    order.verify(channel).basicAck(17L, false);
    verifyNoMoreInteractions(tickets, channel);
  }

  @Test
  void acknowledgesIssueOnlyAfterTransactionalServiceReturns() throws IOException {
    var envelope = envelope(TicketContracts.ISSUE, ORDER, issue());
    listener.issue(message(envelope), channel);
    var order = inOrder(tickets, channel);
    order.verify(tickets).issue(envelope);
    order.verify(channel).basicAck(17L, false);
    verifyNoMoreInteractions(tickets, channel);
  }

  @Test
  void malformedPayloadIsRejectedWithoutRequeueOrServiceCall() throws IOException {
    listener.access(
        message("{\"data\":\"payload secret\"}".getBytes(StandardCharsets.UTF_8)), channel);
    verify(channel).basicReject(17L, false);
    verifyNoInteractions(tickets);
    verifyNoMoreInteractions(channel);
  }

  @Test
  void permanentServiceContractConflictIsRejectedWithoutRequeue() throws IOException {
    doThrow(new InvalidContractException("INBOX_HASH_CONFLICT")).when(tickets).issue(any());
    listener.issue(message(envelope(TicketContracts.ISSUE, ORDER, issue())), channel);
    verify(tickets).issue(any());
    verify(channel).basicReject(17L, false);
    verifyNoMoreInteractions(tickets, channel);
  }

  @Test
  void transientServiceFailureIsRequeuedWithoutAcknowledgement() throws IOException {
    doThrow(new IllegalStateException("private database details")).when(tickets).access(any());
    listener.access(message(envelope(TicketContracts.ACCESS, EVENT, access("PUBLISHED"))), channel);
    verify(tickets).access(any());
    verify(channel).basicNack(17L, false, true);
    verifyNoMoreInteractions(tickets, channel);
  }

  @Test
  void ticketProblemIsDeferredOnceThenRejectedWithoutRequeue() throws IOException {
    doThrow(new TicketProblem(503, "ACCESS_CONFIGURATION_PENDING")).when(tickets).issue(any());
    var envelope = envelope(TicketContracts.ISSUE, ORDER, issue());
    listener.issue(message(envelope), channel);
    verify(channel).basicNack(17L, false, true);
    verify(channel, never()).basicAck(anyLong(), anyBoolean());

    reset(channel);
    listener.issue(message(envelope, true), channel);
    verify(channel).basicReject(17L, false);
    verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    verify(channel, never()).basicAck(anyLong(), anyBoolean());
  }

  @Test
  void acknowledgementFailurePropagatesWithoutSecondNackAfterCommit() throws IOException {
    doThrow(new IOException("connection lost")).when(channel).basicAck(17L, false);
    var envelope = envelope(TicketContracts.ACCESS, EVENT, access("PUBLISHED"));
    assertThatThrownBy(() -> listener.access(message(envelope), channel))
        .isInstanceOf(IOException.class);
    var order = inOrder(tickets, channel);
    order.verify(tickets).access(envelope);
    order.verify(channel).basicAck(17L, false);
    verifyNoMoreInteractions(tickets, channel);
  }

  @Test
  void listenersRequireBothExplicitFeatureSwitches() {
    var runner =
        new ApplicationContextRunner()
            .withBean(JsonMapper.class, () -> json)
            .withBean(TicketService.class, () -> tickets)
            .withUserConfiguration(TicketBusinessListeners.class);
    runner.run(context -> assertThat(context).doesNotHaveBean(TicketBusinessListeners.class));
    runner
        .withPropertyValues("ticket.features.business-enabled=true")
        .run(context -> assertThat(context).doesNotHaveBean(TicketBusinessListeners.class));
    runner
        .withPropertyValues("ticket.features.listeners-enabled=true")
        .run(context -> assertThat(context).doesNotHaveBean(TicketBusinessListeners.class));
    runner
        .withPropertyValues(
            "ticket.features.business-enabled=true", "ticket.features.listeners-enabled=true")
        .run(context -> assertThat(context).hasSingleBean(TicketBusinessListeners.class));
  }

  @Test
  void defaultsTicketIssuanceToOneConsumer() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "capacity-fixture",
                  Map.of(
                      "ticket.features.business-enabled",
                      "true",
                      "ticket.features.listeners-enabled",
                      "true",
                      "ticket.messaging.access-configured-queue",
                      "ticket.access-configured.q",
                      "ticket.messaging.event-cancelled-queue",
                      "ticket.event-cancelled.q",
                      "ticket.messaging.issuance-queue",
                      "ticket.issuance.q")));
      var factory = new SimpleRabbitListenerContainerFactory();
      factory.setConnectionFactory(mock(ConnectionFactory.class));
      factory.setAutoStartup(false);
      factory.setPrefetchCount(20);
      context.getBeanFactory().registerSingleton("rabbitListenerContainerFactory", factory);
      context.getBeanFactory().registerSingleton("json", json);
      context.getBeanFactory().registerSingleton("tickets", tickets);
      context
          .getBeanFactory()
          .addEmbeddedValueResolver(context.getEnvironment()::resolveRequiredPlaceholders);
      var registry = new RabbitListenerEndpointRegistry();
      var processor = new RabbitListenerAnnotationBeanPostProcessor();
      processor.setBeanFactory(context.getBeanFactory());
      processor.setEnvironment(context.getEnvironment());
      processor.setEndpointRegistry(registry);
      context.getBeanFactory().addBeanPostProcessor(processor);
      context.register(TicketBusinessListeners.class, TicketRawMessageConverter.class);
      context.refresh();
      processor.afterSingletonsInstantiated();
      assertThat(registry.getListenerContainers()).hasSize(3);
      for (var listenerContainer : registry.getListenerContainers()) {
        var container = (SimpleMessageListenerContainer) listenerContainer;
        assertThat(ReflectionTestUtils.getField(container, "concurrentConsumers")).isEqualTo(1);
        assertThat(ReflectionTestUtils.getField(container, "prefetchCount")).isEqualTo(20);
        assertThat(container.getAcknowledgeMode()).isEqualTo(AcknowledgeMode.MANUAL);
        assertThat(container.isRunning()).isFalse();
      }
      assertThat(context.getBean("ticketRawMessageConverter"))
          .isInstanceOf(TicketRawMessageConverter.class);
      registry.destroy();
    }
  }

  @Test
  void raisesOnlyTicketIssuanceToTwoConsumers() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "capacity-fixture",
                  Map.of(
                      "ticket.features.business-enabled",
                      "true",
                      "ticket.features.listeners-enabled",
                      "true",
                      "ticket.messaging.access-configured-queue",
                      "ticket.access-configured.q",
                      "ticket.messaging.event-cancelled-queue",
                      "ticket.event-cancelled.q",
                      "ticket.messaging.issuance-queue",
                      "ticket.issuance.q",
                      "ticket.listeners.issuance-concurrency",
                      "2")));
      var factory = new SimpleRabbitListenerContainerFactory();
      factory.setConnectionFactory(mock(ConnectionFactory.class));
      factory.setAutoStartup(false);
      factory.setPrefetchCount(20);
      context.getBeanFactory().registerSingleton("rabbitListenerContainerFactory", factory);
      context.getBeanFactory().registerSingleton("json", json);
      context.getBeanFactory().registerSingleton("tickets", tickets);
      context
          .getBeanFactory()
          .addEmbeddedValueResolver(context.getEnvironment()::resolveRequiredPlaceholders);
      var registry = new RabbitListenerEndpointRegistry();
      var processor = new RabbitListenerAnnotationBeanPostProcessor();
      processor.setBeanFactory(context.getBeanFactory());
      processor.setEnvironment(context.getEnvironment());
      processor.setEndpointRegistry(registry);
      context.getBeanFactory().addBeanPostProcessor(processor);
      context.register(TicketBusinessListeners.class, TicketRawMessageConverter.class);
      context.refresh();
      processor.afterSingletonsInstantiated();
      assertThat(registry.getListenerContainers()).hasSize(3);
      int issuanceQueues = 0;
      for (var listenerContainer : registry.getListenerContainers()) {
        var container = (SimpleMessageListenerContainer) listenerContainer;
        String queue = container.getQueueNames()[0];
        boolean issuance = queue.equals("ticket.issuance.q");
        if (issuance) issuanceQueues++;
        assertThat(ReflectionTestUtils.getField(container, "concurrentConsumers"))
            .as(queue)
            .isEqualTo(issuance ? 2 : 1);
        assertThat(ReflectionTestUtils.getField(container, "prefetchCount")).isEqualTo(20);
        assertThat(container.getAcknowledgeMode()).isEqualTo(AcknowledgeMode.MANUAL);
      }
      assertThat(issuanceQueues).isEqualTo(1);
      assertThat(context.getBean("ticketRawMessageConverter"))
          .isInstanceOf(TicketRawMessageConverter.class);
      registry.destroy();
    }
  }

  private Message message(Object envelope) {
    return message(json.writeValueAsBytes(envelope), false);
  }

  private Message message(Object envelope, boolean redelivered) {
    return message(json.writeValueAsBytes(envelope), redelivered);
  }

  private Message message(byte[] bytes, boolean redelivered) {
    var properties = new MessageProperties();
    properties.setDeliveryTag(17L);
    properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
    properties.setRedelivered(redelivered);
    return new Message(bytes, properties);
  }

  private static AccessConfiguration access(String status) {
    return new AccessConfiguration(
        EVENT,
        "organizer",
        status,
        Instant.parse("2026-11-01T12:00:00Z"),
        Instant.parse("2026-11-01T14:00:00Z"),
        "2");
  }

  private static IssueTickets issue() {
    var snapshot =
        new PurchaseSnapshot(
            1,
            ORDER,
            EVENT,
            "buyer",
            "buyer@example.test",
            "2",
            "4",
            Instant.parse("2026-10-30T12:00:00Z"),
            Instant.parse("2026-10-30T12:01:00Z"),
            "VND",
            "Concert",
            Instant.parse("2026-11-01T12:00:00Z"),
            Instant.parse("2026-11-01T14:00:00Z"),
            null,
            "QUANTITY",
            null,
            "200",
            "0",
            "200",
            null,
            List.of(
                new OrderItem(
                    UUID.fromString("40000000-0000-0000-0000-000000000001"),
                    UUID.fromString("50000000-0000-0000-0000-000000000001"),
                    "General",
                    2,
                    "100",
                    "200",
                    null,
                    List.of())));
    return new IssueTickets(
        ORDER, UUID.fromString("30000000-0000-0000-0000-000000000001"), snapshot);
  }

  private static <T> Envelope<T> envelope(String type, UUID aggregate, T payload) {
    return new Envelope<>(
        UUID.randomUUID(),
        type,
        1,
        aggregate,
        "2",
        Instant.parse("2026-10-30T12:00:10Z"),
        aggregate,
        null,
        null,
        payload);
  }
}
