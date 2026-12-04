package com.flashticket.booking_service.entity;

import com.flashticket.booking_service.enums.EventState;
import com.flashticket.booking_service.enums.SalesMode;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

// Cùng dòng với EventSalesSnapshot để giữ khóa gate, nhưng không tải JSON toàn event.
@Entity
@Table(name = "tbl_event_sales_snapshots", schema = "booking_schema")
@Immutable
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class EventSalesMetadata {
  @Id
  @Column(name = "event_id", nullable = false)
  private UUID eventId;

  @Column(name = "organizer_subject", nullable = false)
  private String organizerSubject;

  @Enumerated(EnumType.STRING)
  @Column(name = "sales_mode", nullable = false)
  private SalesMode salesMode;

  @Enumerated(EnumType.STRING)
  @Column(name = "event_status", nullable = false)
  private EventState eventStatus;

  @Column(name = "sale_starts_at", nullable = false)
  private Instant saleStartsAt;

  @Column(name = "sale_ends_at", nullable = false)
  private Instant saleEndsAt;

  @Column(name = "purchase_limit", nullable = false)
  private int purchaseLimit;

  @Column(name = "source_config_version", nullable = false)
  private Long sourceConfigVersion;
}
