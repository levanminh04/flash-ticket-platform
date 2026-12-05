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
}
