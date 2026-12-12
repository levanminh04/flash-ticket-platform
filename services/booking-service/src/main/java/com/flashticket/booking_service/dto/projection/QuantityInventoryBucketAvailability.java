package com.flashticket.booking_service.dto.projection;

import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public class QuantityInventoryBucketAvailability {
  private UUID id;
  private UUID ticketTypeId;
  private Integer bucketNo;
  private Long available;
}
