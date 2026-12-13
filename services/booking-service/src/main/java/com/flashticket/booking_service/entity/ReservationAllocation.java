package com.flashticket.booking_service.entity;

import com.flashticket.booking_service.enums.ReservationState;
import com.flashticket.booking_service.enums.ResourceKind;
import jakarta.persistence.*;
import java.util.UUID;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
// Chỉ đổi trạng thái thì không gửi lại khóa ngoại và dữ liệu giữ vé bất biến.
@org.hibernate.annotations.DynamicUpdate
@Table(
    name = "tbl_reservation_allocations",
    schema = "booking_schema",
    indexes =
        @Index(name = "reservation_allocations_reservation_idx", columnList = "reservation_id"))
@Getter
@Setter
@NoArgsConstructor
public class ReservationAllocation {
  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  @org.hibernate.annotations.UuidGenerator(style = org.hibernate.annotations.UuidGenerator.Style.VERSION_7)
  @Column(name = "id", nullable = false)
  private UUID id;

  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(name = "reservation_id", nullable = false)
  private Reservation reservation;

  @Column(name = "order_id", nullable = false)
  private UUID orderId;

  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(name = "order_item_id", nullable = false)
  private OrderItem orderItem;

  @Column(name = "event_id", nullable = false)
  private UUID eventId;

  @Enumerated(EnumType.STRING)
  @Column(name = "resource_kind", nullable = false)
  private ResourceKind resourceKind;

  @Column(name = "ticket_type_id")
  private UUID ticketTypeId;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "inventory_bucket_id")
  private TicketTypeInventoryBucket inventoryBucket;

  @Column(name = "sector_id")
  private UUID sectorId;

  @Column(name = "seat_id")
  private UUID seatId;

  @Column(name = "quantity", nullable = false)
  private Integer quantity;

  @Enumerated(EnumType.STRING)
  @Column(name = "state", nullable = false)
  private ReservationState state;
}
