package com.flashticket.ticket_service.application.event;

import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public final class BuyerTicketsChangedEvent {
  private final String buyerSubject;
}
