package com.flashticket.payment_service.repository;

import com.flashticket.payment_service.entity.OutboxMessage;
import jakarta.persistence.LockModeType;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OutboxMessageRepository extends JpaRepository<OutboxMessage, UUID> {
  @Query(
      value =
          """
      SELECT m.*
      FROM payment_schema.tbl_outbox_messages AS m
      WHERE m.published_at IS NULL
        AND m.next_attempt_at <= :dueAt
      ORDER BY m.next_attempt_at, m.message_id
      LIMIT :limit
      FOR UPDATE OF m SKIP LOCKED
      """,
      nativeQuery = true)
  java.util.List<OutboxMessage> findDueForClaim(
      @Param("dueAt") java.time.Instant dueAt, @Param("limit") int limit);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select m from OutboxMessage m where m.messageId = :messageId")
  java.util.Optional<OutboxMessage> findForUpdateByMessageId(@Param("messageId") UUID messageId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select m from OutboxMessage m where m.messageId in :messageIds order by m.messageId")
  java.util.List<OutboxMessage> findForUpdateByMessageIdInOrderByMessageIdAsc(
      @Param("messageIds") java.util.List<UUID> messageIds);

  java.util.Optional<OutboxMessage>
      findFirstByAggregateIdAndMessageTypeOrderByOccurredAtDescMessageIdDesc(
          UUID aggregateId, String messageType);

  java.util.Optional<OutboxMessage>
      findFirstByAggregateIdAndMessageTypeInOrderByOccurredAtDescMessageIdDesc(
          UUID aggregateId, java.util.List<String> messageTypes);

  @org.springframework.data.jpa.repository.Modifying
  // Dùng tuple vừa khóa trong cùng statement; không lưu ctid làm ID lâu dài.
  @Query(
      value =
          """
      WITH claims AS (
        SELECT * FROM jsonb_to_recordset(cast(:claimsJson as jsonb)) AS c(id uuid, attempts integer)
      ), locked AS MATERIALIZED (
        SELECT m.message_id,m.ctid AS row_tid FROM payment_schema.tbl_outbox_messages m
        JOIN claims c ON c.id=m.message_id AND c.attempts=m.attempts
        WHERE m.published_at IS NULL
        ORDER BY m.message_id FOR UPDATE OF m
      )
      UPDATE payment_schema.tbl_outbox_messages m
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
        SELECT m.message_id,m.next_attempt_at AS due_at FROM payment_schema.tbl_outbox_messages m
        WHERE m.published_at IS NULL AND m.next_attempt_at<=:now
        ORDER BY m.next_attempt_at,m.message_id LIMIT :limit FOR UPDATE OF m SKIP LOCKED
      ), claimed AS (
        UPDATE payment_schema.tbl_outbox_messages m
        SET attempts=m.attempts+1,next_attempt_at=:leaseUntil
        FROM due WHERE m.message_id=due.message_id RETURNING m.*
      ) SELECT c.* FROM claimed c JOIN due d ON d.message_id=c.message_id
      ORDER BY d.due_at,c.message_id
      """,
      nativeQuery = true)
  java.util.List<OutboxMessage> claimDueMessages(
      @Param("now") java.time.Instant now,
      @Param("leaseUntil") java.time.Instant leaseUntil,
      @Param("limit") int limit);
}
