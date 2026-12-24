package com.flashticket.ticket_service.messaging;

import com.flashticket.ticket_service.application.TicketService;
import com.flashticket.ticket_service.contract.TicketContracts;
import com.flashticket.ticket_service.contract.TicketContracts.AccessConfiguration;
import com.flashticket.ticket_service.contract.TicketContracts.Envelope;
import com.flashticket.ticket_service.contract.TicketContracts.EventCancellation;
import com.flashticket.ticket_service.contract.TicketContracts.InvalidContractException;
import com.flashticket.ticket_service.contract.TicketContracts.IssueTickets;
import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import com.flashticket.ticket_service.web.TicketProblem;

/** Raw-message boundary: the business transaction returns only after commit, then ACK is sent. */
@Component
@ConditionalOnExpression(
    "${ticket.features.business-enabled:false} and ${ticket.features.listeners-enabled:false}")
public class TicketBusinessListeners {
  private static final Logger LOG = LoggerFactory.getLogger(TicketBusinessListeners.class);
  private final JsonMapper json;
  private final TicketService tickets;

  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Shares Spring-managed infrastructure; no dependency accessor is exposed.")
  public TicketBusinessListeners(JsonMapper json, TicketService tickets) {
    this.json = TicketContracts.createStrictMapper(json);
    this.tickets = tickets;
  }

  @RabbitListener(
      queues = "${ticket.messaging.access-configured-queue}",
      ackMode = "MANUAL",
      messageConverter = "ticketRawMessageConverter")
  public void access(Message message, Channel channel) throws IOException {
    consume(message, channel, AccessConfiguration.class, tickets::access);
  }

  @RabbitListener(
      queues = "${ticket.messaging.event-cancelled-queue}",
      ackMode = "MANUAL",
      messageConverter = "ticketRawMessageConverter")
  public void cancellation(Message message, Channel channel) throws IOException {
    consume(message, channel, EventCancellation.class, tickets::cancel);
  }

  @RabbitListener(
      queues = "${ticket.messaging.issuance-queue}",
      ackMode = "MANUAL",
      concurrency = "${ticket.listeners.issuance-concurrency:1}",
      messageConverter = "ticketRawMessageConverter")
  public void issue(Message message, Channel channel) throws IOException {
    consume(message, channel, IssueTickets.class, tickets::issue);
  }

  private <T> void consume(
      Message message, Channel channel, Class<T> dataType, Consumer<Envelope<T>> transaction)
      throws IOException {
    long tag = message.getMessageProperties().getDeliveryTag();
    boolean redelivered = Boolean.TRUE.equals(message.getMessageProperties().getRedelivered());
    Envelope<T> envelope = null;
    try {
      envelope = TicketContracts.decodeStrict(json, message.getBody(), dataType);
      transaction.accept(envelope);
    } catch (InvalidContractException ex) {
      // Fixed diagnostic code: payload, broker headers and exception text stay inside the boundary.
      LOG.warn(
          "Ticket business message rejected; code=INVALID_CONTRACT; reason={}; messageId={}; aggregateId={}",
          ex.code(),
          id(envelope == null ? null : envelope.messageId()),
          id(envelope == null ? null : envelope.aggregateId()));
      channel.basicReject(tag, false);
      return;
    } catch (TicketProblem ex) {
      // A business precondition (for example ACCESS_CONFIGURATION_PENDING) does not heal by
      // immediate requeue: retrying in a tight loop starves the queue and burns CPU. Allow one
      // redelivery, then drop the delivery so the producer's retry can re-emit it once the
      // precondition is restored.
      LOG.warn(
          "Ticket business message deferred; failureType=TicketProblem; code={}; status={}; messageId={}; aggregateId={}; redelivered={}",
          ex.code(),
          ex.status(),
          id(envelope == null ? null : envelope.messageId()),
          id(envelope == null ? null : envelope.aggregateId()),
          redelivered);
      if (redelivered) {
        channel.basicReject(tag, false);
      } else {
        channel.basicNack(tag, false, true);
      }
      return;
    } catch (RuntimeException ex) {
      LOG.warn(
          "Ticket business message deferred; failureType={}; messageId={}; aggregateId={}; redelivered={}",
          ex.getClass().getSimpleName(),
          id(envelope == null ? null : envelope.messageId()),
          id(envelope == null ? null : envelope.aggregateId()),
          redelivered);
      channel.basicNack(tag, false, true);
      return;
    }
    // Keep ACK outside the business catch: a transport failure after commit must not send a NACK.
    channel.basicAck(tag, false);
  }

  private static String id(UUID value) {
    return value == null ? "-" : value.toString();
  }
}
