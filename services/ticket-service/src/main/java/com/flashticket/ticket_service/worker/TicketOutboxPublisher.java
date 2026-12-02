package com.flashticket.ticket_service.worker;

import com.flashticket.ticket_service.application.TicketService;
import com.flashticket.ticket_service.contract.TicketContracts.Envelope;
import com.flashticket.ticket_service.contract.TicketSagaMessages;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** A leased claim does not mean published; broker confirmation and a non-return are required. */
@Component
@ConditionalOnExpression(
    "${ticket.features.business-enabled:false} and ${ticket.features.workers-enabled:false}")
public final class TicketOutboxPublisher {
  private final JdbcTemplate jdbc;
  private final JsonMapper json;
  private final TransactionTemplate transactions;
  private final RabbitTemplate rabbit;
  private final Duration confirmTimeout, lease;
  private final TicketSagaMessages saga;

  @Value("${ticket.outbox.wave-size:16}")
  private int waveSize = 16;

  private record Pending(
      UUID id,
      UUID aggregate,
      long version,
      String type,
      int schema,
      String data,
      Instant at,
      UUID correlation,
      UUID causation,
      String trace,
      int attempt) {}

  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Shares Spring-managed infrastructure; no dependency accessor is exposed.")
  public TicketOutboxPublisher(
      JdbcTemplate jdbc,
      JsonMapper json,
      PlatformTransactionManager manager,
      RabbitTemplate rabbit,
      @Value("${ticket.outbox.confirm-timeout:5s}") Duration confirmTimeout,
      @Value("${ticket.outbox.claim-lease:30s}") Duration lease,
      TicketSagaMessages saga) {
    if (confirmTimeout.isNegative()
        || confirmTimeout.isZero()
        || lease.compareTo(confirmTimeout) <= 0)
      throw new IllegalArgumentException("Invalid outbox configuration");
    this.jdbc = jdbc;
    this.json = json;
    this.transactions = new TransactionTemplate(manager);
    this.rabbit = rabbit;
    this.confirmTimeout = confirmTimeout;
    this.lease = lease;
    this.saga = saga;
  }

  public int publishBatch(int batch) {
    if (batch < 1 || waveSize < 1 || waveSize > 32)
      throw new IllegalArgumentException("Invalid outbox batch");
    if (Thread.currentThread().isInterrupted()) return 0;
    long startedAt = System.nanoTime();
    long timeoutNanos = confirmTimeout.toNanos();
    long leaseNanos = lease.toNanos();
    var messages = claimBatch(Math.min(100, Math.min(batch, waveSize)));
    var correlations = new ArrayList<CorrelationData>(messages.size());
    long[] deadlines = new long[messages.size()];
    String[] failures = new String[messages.size()];
    boolean[] resolved = new boolean[messages.size()];
    for (int index = 0; index < messages.size(); index++) correlations.add(null);
    for (int index = 0; index < messages.size(); index++) {
      if (Thread.currentThread().isInterrupted()
          || System.nanoTime() - startedAt >= leaseNanos - timeoutNanos) break;
      Pending message = messages.get(index);
      try {
        if (message.schema() != 1) throw new IllegalArgumentException("Invalid stored message");
        var data = json.readTree(message.data());
        if (!data.isObject()) throw new IllegalArgumentException("Invalid stored message");
        var result = json.treeToValue(data, TicketService.IssuanceResult.class);
        String routingKey = saga.routingKey(message.type(), result.state());
        var envelope =
            new Envelope<>(
                message.id(),
                message.type(),
                message.schema(),
                message.aggregate(),
                Long.toString(message.version()),
                message.at(),
                message.correlation(),
                message.causation(),
                message.trace(),
                data);
        var properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding(StandardCharsets.UTF_8.name());
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        properties.setMessageId(message.id().toString());
        properties.setType(message.type());
        properties.setCorrelationId(message.correlation().toString());
        if (message.trace() != null) properties.setHeader("traceparent", message.trace());
        var outgoing = new Message(json.writeValueAsBytes(envelope), properties);
        if (Thread.currentThread().isInterrupted()
            || System.nanoTime() - startedAt >= leaseNanos - timeoutNanos) break;
        var correlation = new CorrelationData(UUID.randomUUID().toString());
        correlations.set(index, correlation);
        deadlines[index] = System.nanoTime() + timeoutNanos;
        rabbit.send(rabbit.getExchange(), routingKey, outgoing, correlation);
      } catch (RuntimeException unavailable) {
        failures[index] = "BROKER_UNAVAILABLE";
        resolved[index] = true;
      }
    }
    // Thu confirm toàn wave trước completion; future trễ không có callback ghi DB.
    for (int index = 0; index < messages.size(); index++) {
      var correlation = correlations.get(index);
      if (resolved[index] || correlation == null) continue;
      if (Thread.currentThread().isInterrupted() && !correlation.getFuture().isDone()) continue;
      try {
        var confirm =
            correlation
                .getFuture()
                .get(Math.max(0, deadlines[index] - System.nanoTime()), TimeUnit.NANOSECONDS);
        if (!confirm.ack()) failures[index] = "BROKER_NACK";
        else if (correlation.getReturned() != null) failures[index] = "UNROUTABLE";
        resolved[index] = true;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (java.util.concurrent.ExecutionException
          | java.util.concurrent.TimeoutException
          | RuntimeException unavailable) {
        failures[index] = "BROKER_UNAVAILABLE";
        resolved[index] = true;
      }
    }
    int published = 0;
    for (int index = 0; index < messages.size(); index++) {
      if (!resolved[index]) continue;
      var message = messages.get(index);
      try {
        if (failures[index] == null)
          published +=
              jdbc.update(
                  "UPDATE ticket_schema.tbl_outbox_messages SET published_at=clock_timestamp(),last_error_code=NULL WHERE message_id=? AND attempts=? AND published_at IS NULL",
                  message.id(),
                  message.attempt());
        else
          jdbc.update(
              "UPDATE ticket_schema.tbl_outbox_messages SET last_error_code=?,next_attempt_at=clock_timestamp()+(? * interval '1 millisecond') WHERE message_id=? AND attempts=? AND published_at IS NULL",
              failures[index],
              retryMillis(message.attempt()),
              message.id(),
              message.attempt());
      } catch (RuntimeException databaseFailure) {
        org.slf4j.LoggerFactory.getLogger(TicketOutboxPublisher.class)
            .warn(
                "Ticket outbox completion failed messageId={} exceptionType={}",
                message.id(),
                databaseFailure.getClass().getSimpleName());
      }
    }
    return published;
  }

  private List<Pending> claimBatch(int limit) {
    return transactions.execute(
        status -> {
          var rows =
              jdbc.query(
                  "SELECT * FROM ticket_schema.tbl_outbox_messages WHERE published_at IS NULL AND next_attempt_at<=clock_timestamp() ORDER BY occurred_at,message_id LIMIT ? FOR UPDATE SKIP LOCKED",
                  (r, n) ->
                      new Pending(
                          r.getObject("message_id", UUID.class),
                          r.getObject("aggregate_id", UUID.class),
                          r.getLong("aggregate_version"),
                          r.getString("message_type"),
                          r.getInt("schema_version"),
                          r.getString("payload"),
                          r.getTimestamp("occurred_at").toInstant(),
                          r.getObject("correlation_id", UUID.class),
                          r.getObject("causation_id", UUID.class),
                          r.getString("traceparent"),
                          Math.addExact(r.getInt("attempts"), 1)),
                  limit);
          // Toàn wave nhận lease trong cùng transaction trước khi được gửi.
          for (var message : rows)
            jdbc.update(
                "UPDATE ticket_schema.tbl_outbox_messages SET attempts=?,next_attempt_at=clock_timestamp()+(? * interval '1 millisecond') WHERE message_id=?",
                message.attempt(),
                lease.toMillis(),
                message.id());
          return rows;
        });
  }

  static long retryMillis(int attempt) {
    return Math.min(300_000L, 1000L << Math.min(Math.max(0, attempt - 1), 9));
  }
}
