package com.flashticket.booking_service.availability.repository;

import com.flashticket.booking_service.entity.EventSalesMetadata;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.repository.Repository;

public interface EventSalesMetadataRepository extends Repository<EventSalesMetadata, UUID> {
  // Consumer ghi cùng dòng phải đợi các transaction đang giữ READ kết thúc.
  @Lock(LockModeType.PESSIMISTIC_READ)
  Optional<EventSalesMetadata> findForBookingByEventId(UUID eventId);
}
