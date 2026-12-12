package com.flashticket.booking_service.entity;

import jakarta.persistence.*;
import java.util.UUID;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(
    name = "tbl_ticket_type_inventory_buckets",
    schema = "booking_schema",
    uniqueConstraints =
        @UniqueConstraint(
            name = "ticket_type_inventory_bucket_type_no_uq",
            columnNames = {"ticket_type_id", "bucket_no"}),
    indexes =
        @Index(
            name = "ticket_type_inventory_bucket_event_type_idx",
            columnList = "event_id,ticket_type_id"),
    check = {
      @CheckConstraint(
          name = "ticket_type_inventory_bucket_bounds_ck",
          constraint =
              "bucket_no >= 0 AND bucket_no < 30 AND configured_capacity >= 0 AND held >= 0 AND purchased >= 0 AND purchased <= configured_capacity AND held <= configured_capacity - purchased")
    })
@Getter
@Setter
@NoArgsConstructor
public class TicketTypeInventoryBucket {
  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  @Column(name = "id", nullable = false)
  private UUID id;

  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(name = "ticket_type_id", nullable = false)
  private TicketTypeInventory inventory;

  @Column(name = "event_id", nullable = false)
  private UUID eventId;

  @Column(name = "bucket_no", nullable = false)
  private Integer bucketNo;

  @Column(name = "configured_capacity", nullable = false)
  private Long configuredCapacity;

  @Column(name = "held", nullable = false)
  private Long held;

  @Column(name = "purchased", nullable = false)
  private Long purchased;

  @Version
  @Column(name = "row_version", nullable = false)
  private Long rowVersion;
}
