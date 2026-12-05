package com.flashticket.booking_service.messaging.service;

import com.flashticket.booking_service.entity.OutboxMessage;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public interface MessagingService {
  List<OutboxMessage> claimBookingMessages(int limit, Duration lease);

  void markBookingMessagesPublished(Map<UUID, Integer> claimedAttempts);

  void markBookingMessagePublished(UUID messageId, int claimedAttempt);

  void rescheduleBookingMessage(UUID messageId, int claimedAttempt, String errorCode);
}
