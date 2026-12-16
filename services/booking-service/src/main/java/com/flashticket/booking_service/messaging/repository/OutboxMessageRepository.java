package com.flashticket.booking_service.messaging.repository;

import com.flashticket.booking_service.entity.OutboxMessage;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OutboxMessageRepository extends JpaRepository<OutboxMessage, UUID> {
  @Query(
      """
      select m.messageId from OutboxMessage m
      where m.messageType in :messageTypes and m.publishedAt is null and m.nextAttemptAt <= :now
      order by m.occurredAt asc, m.messageId asc
      """)
  @org.springframework.transaction.annotation.Transactional
  List<UUID> findDueBookingMessageIds(
      @Param("messageTypes") List<String> messageTypes,
      @Param("now") Instant now,
      Pageable pageable);

  @Query(
      value =
          """
      SELECT m.*
      FROM booking_schema.tbl_outbox_messages AS m
      WHERE m.published_at IS NULL
        AND m.next_attempt_at <= :dueAt
        AND m.message_type IN ('booking.payment-decision.v1', 'booking.order-completed.v1')
      ORDER BY m.occurred_at, m.message_id
      LIMIT :limit
      FOR UPDATE OF m SKIP LOCKED
      """,
      nativeQuery = true)
  List<OutboxMessage> findDueBookingMessagesForClaim(
      @Param("dueAt") Instant dueAt, @Param("limit") int limit);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select m from OutboxMessage m where m.messageId in :messageIds order by m.messageId")
  List<OutboxMessage> findLockedByMessageIdInOrderByMessageIdAsc(
      @Param("messageIds") List<UUID> messageIds);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<OutboxMessage> findLockedByMessageId(UUID messageId);

  @org.springframework.data.jpa.repository.Modifying
  // Dùng tuple vừa khóa trong cùng statement; không lưu ctid làm ID lâu dài.
  @Query(
      value =
          """
      WITH claims AS (
        SELECT * FROM jsonb_to_recordset(cast(:claimsJson as jsonb)) AS c(id uuid, attempts integer)
      ), locked AS MATERIALIZED (
        SELECT m.message_id,m.ctid AS row_tid FROM booking_schema.tbl_outbox_messages m
        JOIN claims c ON c.id=m.message_id AND c.attempts=m.attempts
        WHERE m.published_at IS NULL
        ORDER BY m.message_id FOR UPDATE OF m
      )
      UPDATE booking_schema.tbl_outbox_messages m
      SET published_at=:publishedAt,last_error_code=NULL
      FROM locked l, claims c
      WHERE m.ctid=l.row_tid AND m.message_id=l.message_id AND m.message_id=c.id
        AND m.attempts=c.attempts AND m.published_at IS NULL
      """,
      nativeQuery = true)
  int markPublishedClaims(
      @Param("claimsJson") String claimsJson, @Param("publishedAt") java.time.Instant publishedAt);

  @Query(
      value =
          """
      WITH due AS MATERIALIZED (
        SELECT m.message_id FROM booking_schema.tbl_outbox_messages m
        WHERE m.published_at IS NULL AND m.next_attempt_at<=:now
        AND m.message_type IN ('booking.payment-decision.v1','booking.order-completed.v1')
        ORDER BY m.occurred_at,m.message_id LIMIT :limit FOR UPDATE OF m SKIP LOCKED
      ), claimed AS (
        UPDATE booking_schema.tbl_outbox_messages m
        SET attempts=m.attempts+1,next_attempt_at=:leaseUntil
        FROM due WHERE m.message_id=due.message_id RETURNING m.*
      ) SELECT * FROM claimed ORDER BY occurred_at,message_id
      """,
      nativeQuery = true)
  java.util.List<OutboxMessage> claimDueMessages(
      @Param("now") java.time.Instant now,
      @Param("leaseUntil") java.time.Instant leaseUntil,
      @Param("limit") int limit);
}
