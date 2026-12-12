package com.flashticket.booking_service.availability.repository;

import com.flashticket.booking_service.dto.projection.QuantityInventoryBucketAvailability;
import com.flashticket.booking_service.entity.TicketTypeInventoryBucket;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TicketTypeInventoryBucketRepository
    extends JpaRepository<TicketTypeInventoryBucket, UUID> {
  @Query(
      """
      select new com.flashticket.booking_service.dto.projection.QuantityInventoryBucketAvailability(
          b.id, b.inventory.ticketTypeId, b.bucketNo,
          b.configuredCapacity - b.held - b.purchased)
      from TicketTypeInventoryBucket b
      where b.eventId = :eventId and b.inventory.ticketTypeId = :ticketTypeId
      order by b.bucketNo
      """)
  List<QuantityInventoryBucketAvailability> findAvailabilityByEventIdAndTicketTypeId(
      @Param("eventId") UUID eventId, @Param("ticketTypeId") UUID ticketTypeId);

  @Query(value = """
      with candidate as materialized (
        select id from booking_schema.tbl_ticket_type_inventory_buckets
        where event_id = :eventId and ticket_type_id = :ticketTypeId
          and configured_capacity - held - purchased >= :quantity
        order by case when bucket_no >= :startBucketNo then 0 else 1 end, bucket_no
        limit 1 for update skip locked
      ), waiting_candidate as (
        -- Chỉ chờ một bucket khi tất cả đang bận; không coi rỗng do SKIP LOCKED là cần gom quota.
        select id from booking_schema.tbl_ticket_type_inventory_buckets
        where not exists (select 1 from candidate)
          and event_id = :eventId and ticket_type_id = :ticketTypeId
          and configured_capacity - held - purchased >= :quantity
        order by case when bucket_no >= :startBucketNo then 0 else 1 end, bucket_no
        limit 1 for update
      ), held_bucket as (
        update booking_schema.tbl_ticket_type_inventory_buckets b
        set held = b.held + :quantity, row_version = b.row_version + 1
        from (select id from candidate union all select id from waiting_candidate) c
        where b.id = c.id
          and b.configured_capacity - b.held - b.purchased >= :quantity
        returning b.id
      ) select id from held_bucket
      """, nativeQuery = true)
  Optional<UUID> holdAvailableQuantity(
      @Param("eventId") UUID eventId,
      @Param("ticketTypeId") UUID ticketTypeId,
      @Param("startBucketNo") int startBucketNo,
      @Param("quantity") long quantity);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      """
      select b from TicketTypeInventoryBucket b
      where b.eventId = :eventId and b.inventory.ticketTypeId = :ticketTypeId
      order by b.bucketNo
      """)
  List<TicketTypeInventoryBucket> findLockedByEventIdAndTicketTypeIdOrderByBucketNoAsc(
      @Param("eventId") UUID eventId, @Param("ticketTypeId") UUID ticketTypeId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      """
      select b from TicketTypeInventoryBucket b
      where b.id in :bucketIds
      order by b.inventory.ticketTypeId, b.bucketNo
      """)
  List<TicketTypeInventoryBucket> findLockedByIdInOrderByTicketTypeIdAscBucketNoAsc(
      @Param("bucketIds") Collection<UUID> bucketIds);

  @Query(
      """
      select b.id from TicketTypeInventoryBucket b
      where b.eventId = :eventId and b.inventory.ticketTypeId = :ticketTypeId
        and b.bucketNo = :bucketNo
      """)
  Optional<UUID> findIdByEventIdAndTicketTypeIdAndBucketNo(
      @Param("eventId") UUID eventId,
      @Param("ticketTypeId") UUID ticketTypeId,
      @Param("bucketNo") int bucketNo);

  @Query(
      """
      select new com.flashticket.booking_service.dto.projection.QuantityInventoryBucketAvailability(
          b.id, b.inventory.ticketTypeId, b.bucketNo,
          b.configuredCapacity - b.held - b.purchased)
      from TicketTypeInventoryBucket b
      where b.eventId = :eventId and b.inventory.ticketTypeId in :ticketTypeIds
      order by b.inventory.ticketTypeId, b.bucketNo
      """)
  List<QuantityInventoryBucketAvailability> findAvailabilityByEventIdAndTicketTypeIdIn(
      @Param("eventId") UUID eventId, @Param("ticketTypeIds") Collection<UUID> ticketTypeIds);
}
