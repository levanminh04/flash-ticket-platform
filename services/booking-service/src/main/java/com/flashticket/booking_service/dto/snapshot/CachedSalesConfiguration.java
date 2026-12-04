package com.flashticket.booking_service.dto.snapshot;

import com.flashticket.booking_service.dto.snapshot.SalesConfiguration.SeatConfig;
import com.flashticket.booking_service.dto.snapshot.SalesConfiguration.SectorConfig;
import com.flashticket.booking_service.dto.snapshot.SalesConfiguration.TicketTypeConfig;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public class CachedSalesConfiguration {
  private final SalesConfiguration configuration;
  private final Map<UUID, TicketTypeConfig> ticketTypesById;
  private final Map<UUID, SectorConfig> sectorsById;
  private final Map<UUID, SeatConfig> seatsById;

  public static CachedSalesConfiguration fromConfiguration(SalesConfiguration configuration) {
    var ticketTypesById = new HashMap<UUID, TicketTypeConfig>();
    configuration.ticketTypes().forEach(type -> ticketTypesById.put(type.ticketTypeId(), type));
    var sectorsById = new HashMap<UUID, SectorConfig>();
    configuration.sectors().forEach(sector -> sectorsById.put(sector.sectorId(), sector));
    var seatsById = new HashMap<UUID, SeatConfig>();
    configuration.seats().forEach(seat -> seatsById.put(seat.seatId(), seat));
    // Dựng một lần cho mỗi version; caller chỉ đọc, không sửa cấu hình dùng chung.
    return new CachedSalesConfiguration(
        configuration, Map.copyOf(ticketTypesById), Map.copyOf(sectorsById), Map.copyOf(seatsById));
  }
}
