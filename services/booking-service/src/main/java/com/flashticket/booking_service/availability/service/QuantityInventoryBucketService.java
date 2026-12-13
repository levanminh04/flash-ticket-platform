package com.flashticket.booking_service.availability.service;

import com.flashticket.booking_service.availability.repository.EventSalesSnapshotRepository;
import com.flashticket.booking_service.availability.repository.TicketTypeInventoryBucketRepository;
import com.flashticket.booking_service.availability.repository.TicketTypeInventoryRepository;
import com.flashticket.booking_service.dto.projection.QuantityInventoryBucketAvailability;
import com.flashticket.booking_service.entity.EventSalesSnapshot;
import com.flashticket.booking_service.entity.Order;
import com.flashticket.booking_service.entity.Reservation;
import com.flashticket.booking_service.entity.ReservationAllocation;
import com.flashticket.booking_service.entity.TicketTypeInventory;
import com.flashticket.booking_service.entity.TicketTypeInventoryBucket;
import com.flashticket.booking_service.enums.ResourceKind;
import com.flashticket.booking_service.exception.BusinessException;
import com.flashticket.booking_service.exception.ErrorCode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class QuantityInventoryBucketService {
  public static final int DEFAULT_BUCKET_COUNT = 30;

  private final io.micrometer.core.instrument.MeterRegistry meterRegistry;
  @org.springframework.beans.factory.annotation.Value("${purchase.stage-metrics-enabled:false}")
  private boolean stageMetricsEnabled;

  private final TicketTypeInventoryRepository ticketTypeInventoryRepository;
  private final TicketTypeInventoryBucketRepository bucketRepository;
  private final EventSalesSnapshotRepository eventSalesSnapshotRepository;

  @Transactional
  public void initializeEvent(UUID eventId) {
    EventSalesSnapshot snapshot =
        eventSalesSnapshotRepository
            .findByEventId(eventId)
            .orElseThrow(() -> new BusinessException(ErrorCode.CONFIG_NOT_READY));
    if (snapshot.getSalesMode() != com.flashticket.booking_service.enums.SalesMode.QUANTITY) return;
    for (TicketTypeInventory inventory :
        ticketTypeInventoryRepository.findByEventIdOrderByTicketTypeIdAsc(eventId)) {
      if (inventory.getInventoryBucketCount() == null)
        synchronizeCapacity(inventory, inventory.getConfiguredCapacity());
      else if (inventory.getInventoryBucketCount() != DEFAULT_BUCKET_COUNT)
        throw new BusinessException(ErrorCode.SALES_CONFIGURATION_CONFLICT);
    }
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void synchronizeCapacity(TicketTypeInventory inventory, long configuredCapacity) {
    if (configuredCapacity < 0) throw new BusinessException(ErrorCode.SALES_CONFIGURATION_CONFLICT);
    List<TicketTypeInventoryBucket> buckets =
        bucketRepository.findLockedByEventIdAndTicketTypeIdOrderByBucketNoAsc(
            inventory.getEventId(), inventory.getTicketTypeId());
    if (inventory.getInventoryBucketCount() == null) {
      if (!buckets.isEmpty()) throw new BusinessException(ErrorCode.SALES_CONFIGURATION_CONFLICT);
      long held = inventory.getHeld();
      long purchased = inventory.getPurchased();
      if (held < 0 || purchased < 0 || held > configuredCapacity - purchased)
        throw new BusinessException(ErrorCode.SALES_CONFIGURATION_CONFLICT);
      long free = configuredCapacity - held - purchased;
      var created = new ArrayList<TicketTypeInventoryBucket>(DEFAULT_BUCKET_COUNT);
      for (int bucketNo = 0; bucketNo < DEFAULT_BUCKET_COUNT; bucketNo++) {
        long freeQuota =
            free / DEFAULT_BUCKET_COUNT + (bucketNo < free % DEFAULT_BUCKET_COUNT ? 1 : 0);
        TicketTypeInventoryBucket bucket = new TicketTypeInventoryBucket();
        bucket.setInventory(inventory);
        bucket.setEventId(inventory.getEventId());
        bucket.setBucketNo(bucketNo);
        bucket.setHeld(bucketNo == 0 ? held : 0L);
        bucket.setPurchased(bucketNo == 0 ? purchased : 0L);
        bucket.setConfiguredCapacity(freeQuota + (bucketNo == 0 ? held + purchased : 0));
        created.add(bucket);
      }
      bucketRepository.saveAll(created);
      inventory.setHeld(0L);
      inventory.setPurchased(0L);
      inventory.setConfiguredCapacity(configuredCapacity);
      inventory.setInventoryBucketCount(DEFAULT_BUCKET_COUNT);
      return;
    }
    if (inventory.getInventoryBucketCount() != DEFAULT_BUCKET_COUNT
        || buckets.size() != DEFAULT_BUCKET_COUNT)
      throw new BusinessException(ErrorCode.SALES_CONFIGURATION_CONFLICT);
    long used = 0;
    for (TicketTypeInventoryBucket bucket : buckets)
      used = Math.addExact(used, Math.addExact(bucket.getHeld(), bucket.getPurchased()));
    if (used > configuredCapacity)
      throw new BusinessException(ErrorCode.SALES_CONFIGURATION_CONFLICT);
    long free = configuredCapacity - used;
    for (int index = 0; index < buckets.size(); index++) {
      TicketTypeInventoryBucket bucket = buckets.get(index);
      long freeQuota = free / DEFAULT_BUCKET_COUNT + (index < free % DEFAULT_BUCKET_COUNT ? 1 : 0);
      bucket.setConfiguredCapacity(bucket.getHeld() + bucket.getPurchased() + freeQuota);
    }
    inventory.setConfiguredCapacity(configuredCapacity);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public UUID reserveQuantity(UUID eventId, UUID ticketTypeId, int quantity, UUID idempotencyKey) {
    try {
    if (quantity <= 0) throw new BusinessException(ErrorCode.INVALID_SELECTION);
    int start = Math.floorMod(Objects.hash(idempotencyKey, ticketTypeId), DEFAULT_BUCKET_COUNT);
    bucketRepository.flush();
    var heldBucket = bucketRepository.holdAvailableQuantity(eventId, ticketTypeId, start, quantity);
    if (heldBucket.isPresent()) {
      if (stageMetricsEnabled) meterRegistry.counter("purchase.inventory.reservations", "outcome", "fast").increment();
      return heldBucket.get();
    }
    if (stageMetricsEnabled) meterRegistry.counter("purchase.inventory.reservations", "outcome", "fallback").increment();
    var locked =
        bucketRepository.findLockedByEventIdAndTicketTypeIdOrderByBucketNoAsc(
            eventId, ticketTypeId);
    if (locked.size() != DEFAULT_BUCKET_COUNT)
      throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
    long totalFree =
        locked.stream()
            .mapToLong(b -> b.getConfiguredCapacity() - b.getHeld() - b.getPurchased())
            .sum();
    if (totalFree < quantity) {
      if (stageMetricsEnabled) meterRegistry.counter("purchase.inventory.reservations", "outcome", "insufficient").increment();
      throw new BusinessException(ErrorCode.INSUFFICIENT_QUANTITY);
    }
    TicketTypeInventoryBucket target =
        locked.stream()
            .max(
                Comparator.comparingLong(
                    b -> b.getConfiguredCapacity() - b.getHeld() - b.getPurchased()))
            .orElseThrow(() -> new BusinessException(ErrorCode.CONFIG_NOT_READY));
    long remaining =
        Math.max(
            0,
            quantity - (target.getConfiguredCapacity() - target.getHeld() - target.getPurchased()));
    for (TicketTypeInventoryBucket donor : locked) {
      if (remaining == 0) break;
      if (donor.getId().equals(target.getId())) continue;
      long donorFree = donor.getConfiguredCapacity() - donor.getHeld() - donor.getPurchased();
      long moved = Math.min(remaining, donorFree);
      if (moved > 0) {
        donor.setConfiguredCapacity(donor.getConfiguredCapacity() - moved);
        target.setConfiguredCapacity(target.getConfiguredCapacity() + moved);
        remaining -= moved;
      }
      if (remaining == 0) break;
    }
    target.setHeld(target.getHeld() + quantity);
    return target.getId();
      } catch (RuntimeException failure) {
      for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
        if (cause instanceof java.sql.SQLException sql && "55P03".equals(sql.getSQLState())) {
          if (stageMetricsEnabled) meterRegistry.counter("purchase.inventory.reservations", "outcome", "lock_timeout").increment();
          break;
        }
      }
      throw failure;
    }
}

  @Transactional(propagation = Propagation.MANDATORY)
  public List<TicketTypeInventoryBucket> lockReservationBuckets(
      Order order, Reservation reservation) {
    Set<UUID> bucketIds = new HashSet<>();
    Map<UUID, UUID> legacyTypeIds = new HashMap<>();
    for (ReservationAllocation allocation : reservation.getAllocations()) {
      if (allocation.getResourceKind() != ResourceKind.TICKET_TYPE) continue;
      if (!order.getEventId().equals(allocation.getEventId())
          || !allocation.getOrderItem().getTicketTypeId().equals(allocation.getTicketTypeId()))
        throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
      if (allocation.getInventoryBucket() == null)
        legacyTypeIds.put(allocation.getTicketTypeId(), allocation.getTicketTypeId());
      else bucketIds.add(allocation.getInventoryBucket().getId());
    }
    for (UUID ticketTypeId : legacyTypeIds.keySet())
      bucketIds.add(
          bucketRepository
              .findIdByEventIdAndTicketTypeIdAndBucketNo(order.getEventId(), ticketTypeId, 0)
              .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT)));
    if (bucketIds.isEmpty()) throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    var locked = bucketRepository.findLockedByIdInOrderByTicketTypeIdAscBucketNoAsc(bucketIds);
    if (locked.size() != bucketIds.size())
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    return locked;
  }
}
