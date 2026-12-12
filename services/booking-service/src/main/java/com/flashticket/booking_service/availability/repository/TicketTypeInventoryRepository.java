package com.flashticket.booking_service.availability.repository;

import com.flashticket.booking_service.entity.TicketTypeInventory;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface TicketTypeInventoryRepository extends JpaRepository<TicketTypeInventory, UUID> {
  @Query(
      """
      select distinct i.eventId from TicketTypeInventory i
      where i.inventoryBucketCount is null and exists (
        select s.eventId from EventSalesSnapshot s
        where s.eventId = i.eventId and s.salesMode = com.flashticket.booking_service.enums.SalesMode.QUANTITY)
      order by i.eventId
      """)
  @Transactional(readOnly = false)
  List<UUID> findUnbucketedEventIds(Pageable pageable);

  List<TicketTypeInventory> findByEventIdOrderByTicketTypeIdAsc(UUID eventId);
}
