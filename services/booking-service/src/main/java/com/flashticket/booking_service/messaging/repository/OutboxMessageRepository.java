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
}
