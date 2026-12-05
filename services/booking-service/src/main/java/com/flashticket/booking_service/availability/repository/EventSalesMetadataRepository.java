package com.flashticket.booking_service.availability.repository;

import com.flashticket.booking_service.entity.EventSalesMetadata;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

public interface EventSalesMetadataRepository extends Repository<EventSalesMetadata, UUID> {
  // Consumer ghi cùng dòng phải đợi các transaction đang giữ READ kết thúc.
  @Lock(LockModeType.PESSIMISTIC_READ)
  Optional<EventSalesMetadata> findForBookingByEventId(UUID eventId);

  // Chỉ khóa metadata; order vẫn được đọc lại sau khi lấy WRITE lock riêng.
  @Lock(LockModeType.PESSIMISTIC_READ)
  @Query(
      """
      select s from EventSalesMetadata s
      where s.eventId = (select o.eventId from Order o where o.id = :orderId)
      """)
  Optional<EventSalesMetadata> findForProcessingByOrderId(@Param("orderId") UUID orderId);

  // Chỉ khóa metadata; order được khóa sau để giữ thứ tự khóa giữa các luồng.
  @Lock(LockModeType.PESSIMISTIC_READ)
  @Query(
      """
      select s from EventSalesMetadata s
      where s.eventId = (
        select o.eventId from Order o
        where o.id = :orderId and o.buyerSubject = :buyerSubject)
      """)
  Optional<EventSalesMetadata> findForPurchaseByOrderIdAndBuyerSubject(
      @Param("orderId") UUID orderId, @Param("buyerSubject") String buyerSubject);
}
