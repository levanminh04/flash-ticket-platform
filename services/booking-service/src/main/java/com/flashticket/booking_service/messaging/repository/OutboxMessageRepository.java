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

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<OutboxMessage> findLockedByMessageId(UUID messageId);
}
