package com.flashticket.booking_service.dto.projection;

import com.flashticket.booking_service.enums.SeatState;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public final class SeatStateProjection {
  private final UUID seatId;
  private final SeatState state;
}
