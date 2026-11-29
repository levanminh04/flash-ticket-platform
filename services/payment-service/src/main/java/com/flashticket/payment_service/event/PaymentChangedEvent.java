package com.flashticket.payment_service.event;

import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public final class PaymentChangedEvent {
  private final UUID orderId;
  private final UUID eventId;
}
