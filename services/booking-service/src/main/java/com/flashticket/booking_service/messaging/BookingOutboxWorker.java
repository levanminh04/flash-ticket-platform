package com.flashticket.booking_service.messaging;

import com.flashticket.booking_service.exception.ErrorCode;
import com.flashticket.booking_service.messaging.repository.OutboxMessageRepository;
import com.flashticket.booking_service.messaging.service.MessagingService;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(
    prefix = "booking.outbox",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BookingOutboxWorker {
  private final OutboxMessageRepository outboxMessageRepository;
  private final MessagingService messagingService;

  @Value("${booking.outbox.batch-size:20}")
  private int batchSize;

  @Scheduled(fixedDelayString = "${booking.outbox.poll-interval:PT2S}")
  public void publishDueBookingMessages() {
    // Chỉ truyền ID; service đọc lại row có khóa trong transaction riêng.
    var dueMessageIds =
        outboxMessageRepository.findDueBookingMessageIds(
            List.of("booking.payment-decision.v1", "booking.order-completed.v1"),
            Instant.now(),
            PageRequest.of(0, batchSize));
    for (var messageId : dueMessageIds) {
      if (Thread.currentThread().isInterrupted()) break;
      try {
        messagingService.publishBookingMessage(messageId);
      } catch (RuntimeException exception) {
        LoggerFactory.getLogger(BookingOutboxWorker.class)
            .warn("Outbox messageId={} errorCode={}", messageId, ErrorCode.from(exception));
      }
    }
  }
}
