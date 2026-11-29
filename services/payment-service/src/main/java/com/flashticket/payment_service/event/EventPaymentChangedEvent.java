package com.flashticket.payment_service.event;

import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public final class EventPaymentChangedEvent {
  private final UUID eventId;
}
