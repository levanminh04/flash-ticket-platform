package com.flashticket.booking_service.messaging.service.impl;

import com.flashticket.booking_service.entity.OutboxMessage;
import com.flashticket.booking_service.messaging.repository.OutboxMessageRepository;
import com.flashticket.booking_service.messaging.service.MessagingService;
import com.flashticket.booking_service.order.repository.OrderRepository;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class MessagingServiceImpl implements MessagingService {
  private final OutboxMessageRepository outboxMessageRepository;
  private final OrderRepository orderRepository;

  @Value("${booking.outbox.retry-delay:PT5S}")
  private Duration retryDelay;

  @Value("${booking.reservation.lock-timeout}")
  private String lockTimeout;

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<OutboxMessage> claimBookingMessages(int limit, Duration lease) {
    if (limit < 1 || lease == null || lease.isNegative() || lease.isZero())
      throw new IllegalArgumentException("Invalid outbox claim");
    orderRepository.configureTransactionLockTimeout(lockTimeout);
    var now = orderRepository.currentDatabaseTime();
    var messages =
        outboxMessageRepository.findDueBookingMessagesForClaim(now, Math.min(limit, 100));
    // Attempt và lease commit cùng claim; overflow phải rollback toàn wave.
    for (var message : messages) {
      message.setAttempts(Math.addExact(message.getAttempts(), 1));
      message.setNextAttemptAt(now.plus(lease));
    }
    return outboxMessageRepository.saveAll(messages);
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void markBookingMessagesPublished(Map<UUID, Integer> claimedAttempts) {
    if (claimedAttempts.isEmpty()) return;
    orderRepository.configureTransactionLockTimeout(lockTimeout);
    var lockedMessages =
        outboxMessageRepository.findLockedByMessageIdInOrderByMessageIdAsc(
            List.copyOf(claimedAttempts.keySet()));
    var publishedAt = orderRepository.currentDatabaseTime();
    // Chỉ hoàn tất attempt đã ACK; nhóm rollback vẫn giữ lease để phục hồi.
    for (var lockedMessage : lockedMessages) {
      if (lockedMessage.getPublishedAt() == null
          && lockedMessage
              .getAttempts()
              .equals(claimedAttempts.get(lockedMessage.getMessageId()))) {
        lockedMessage.setPublishedAt(publishedAt);
        lockedMessage.setLastErrorCode(null);
      }
    }
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void markBookingMessagePublished(UUID messageId, int claimedAttempt) {
    orderRepository.configureTransactionLockTimeout(lockTimeout);
    var lockedMessage = outboxMessageRepository.findLockedByMessageId(messageId).orElse(null);
    // Lease cũ không được ghi đè attempt mới hoặc message đã published.
    if (lockedMessage == null
        || lockedMessage.getPublishedAt() != null
        || lockedMessage.getAttempts() != claimedAttempt) return;
    lockedMessage.setPublishedAt(orderRepository.currentDatabaseTime());
    lockedMessage.setLastErrorCode(null);
    outboxMessageRepository.save(lockedMessage);
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void rescheduleBookingMessage(UUID messageId, int claimedAttempt, String errorCode) {
    orderRepository.configureTransactionLockTimeout(lockTimeout);
    var lockedMessage = outboxMessageRepository.findLockedByMessageId(messageId).orElse(null);
    if (lockedMessage == null
        || lockedMessage.getPublishedAt() != null
        || lockedMessage.getAttempts() != claimedAttempt) return;
    lockedMessage.setNextAttemptAt(orderRepository.currentDatabaseTime().plus(retryDelay));
    lockedMessage.setLastErrorCode(errorCode);
    outboxMessageRepository.save(lockedMessage);
  }
}
