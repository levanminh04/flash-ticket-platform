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
  private final tools.jackson.databind.json.JsonMapper jsonMapper;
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
    // Lease commit trước broker I/O; không dirty-check/update lại JSON payload.
    return outboxMessageRepository.claimDueMessages(now, now.plus(lease), Math.min(limit, 100));
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void markBookingMessagesPublished(Map<UUID, Integer> claimedAttempts) {
    if (claimedAttempts.isEmpty()) return;
    orderRepository.configureTransactionLockTimeout(lockTimeout);
    var publishedAt = orderRepository.currentDatabaseTime();
    var claims = claimedAttempts.entrySet().stream()
        .map(entry -> Map.of("id", entry.getKey().toString(), "attempts", entry.getValue()))
        .toList();
    // Chỉ finalize đúng attempt đã ACK; lease mới không bị worker cũ ghi đè.
    outboxMessageRepository.markPublishedClaims(jsonMapper.writeValueAsString(claims), publishedAt);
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
