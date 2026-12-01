package com.flashticket.booking_service.availability.repository;

import com.flashticket.booking_service.dto.projection.SeatStateProjection;
import com.flashticket.booking_service.entity.SeatInventory;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SeatInventoryRepository extends JpaRepository<SeatInventory, UUID> {
  @Query(
      """
      select new com.flashticket.booking_service.dto.projection.SeatStateProjection(s.seatId, s.state)
      from SeatInventory s where s.seatId in :seatIds
      """)
  List<SeatStateProjection> findAvailabilitySeatStates(@Param("seatIds") Collection<UUID> seatIds);

  // Khóa theo thứ tự ID để các đơn không chờ khóa ngược nhau.
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  List<SeatInventory> findLockedBySeatIdInOrderBySeatIdAsc(Collection<UUID> seatIds);
}
