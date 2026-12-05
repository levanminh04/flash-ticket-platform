package com.flashticket.booking_service.dto.snapshot;

import com.flashticket.booking_service.enums.SalesMode;
import java.time.Instant;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Thông tin sự kiện cần để chốt thanh toán, không chứa cấu hình toàn bộ ghế. */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class PurchaseEventDetails {
  private UUID eventId;
  private String sourceConfigVersion;
  private SalesMode mode;
  private String eventTitle;
  private Instant eventStartsAt;
  private Instant eventEndsAt;
  private String venueName;
}
