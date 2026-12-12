package com.flashticket.payment_service.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;
import tools.jackson.databind.JsonNode;

@Entity
@Table(
    name = "tbl_outbox_messages",
    schema = "payment_schema",
    indexes =
        {
          @Index(
              name = "outbox_aggregate_history_idx",
              columnList = "aggregate_id,occurred_at DESC,message_id DESC"),
          @Index(
              name = "outbox_unpublished_due_message_idx",
              columnList = "next_attempt_at,message_id",
              options = "WHERE published_at IS NULL")
        })
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OutboxMessage implements Persistable<UUID> {

  // ID được gán trước save; cờ này giúp Spring Data chọn persist cho entity mới.
  @Transient
  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  private boolean newEntity = true;

  @Override
  public boolean isNew() {
    return newEntity;
  }

  @PostLoad
  @PostPersist
  void markNotNew() {
    newEntity = false;
  }

  @Override
  public UUID getId() {
    return messageId;
  }

  public static OutboxMessage pending(
      com.flashticket.payment_service.dto.common.Envelope<?> envelope, JsonNode payload) {
    var message = new OutboxMessage();
    message.messageId = envelope.messageId();
    message.aggregateId = envelope.aggregateId();
    message.aggregateVersion = Long.valueOf(envelope.aggregateVersion());
    message.messageType = envelope.messageType();
    message.schemaVersion = envelope.schemaVersion();
    message.payload = payload;
    message.occurredAt = envelope.occurredAt();
    message.correlationId = envelope.correlationId();
    message.causationId = envelope.causationId();
    message.traceparent = envelope.traceparent();
    message.attempts = 0;
    message.nextAttemptAt = envelope.occurredAt();
    return message;
  }

  @Id
  @Column(name = "message_id", nullable = false)
  private UUID messageId;

  @Column(name = "aggregate_id", nullable = false)
  private UUID aggregateId;

  @Column(name = "aggregate_version", nullable = false)
  private Long aggregateVersion;

  @Column(name = "message_type", nullable = false, columnDefinition = "nonempty_text")
  private String messageType;

  @Column(name = "schema_version", nullable = false)
  private Integer schemaVersion;

  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "payload", nullable = false, columnDefinition = "jsonb")
  private JsonNode payload;

  @Column(name = "occurred_at", nullable = false)
  private Instant occurredAt;

  @Column(name = "correlation_id", nullable = false)
  private UUID correlationId;

  @Column(name = "causation_id", nullable = true)
  private UUID causationId;

  @Column(name = "traceparent", nullable = true)
  private String traceparent;

  @Column(name = "published_at", nullable = true)
  private Instant publishedAt;

  @Column(name = "attempts", nullable = false)
  private Integer attempts;

  @Column(name = "next_attempt_at", nullable = false)
  private Instant nextAttemptAt;

  @Column(name = "last_error_code", nullable = true)
  private String lastErrorCode;
}
