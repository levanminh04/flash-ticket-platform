package com.flashticket.booking_service.reservation.repository;

import com.flashticket.booking_service.entity.Reservation;
import com.flashticket.booking_service.enums.ReservationState;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ReservationRepository extends JpaRepository<Reservation, UUID> {
  Optional<Reservation> findByOrderId(UUID orderId);

  @Query("select distinct r from Reservation r left join fetch r.allocations a left join fetch a.orderItem where r.order.id = :orderId")
  Optional<Reservation> findWithAllocationsByOrderId(@Param("orderId") UUID orderId);

  // Caller đã khóa order; lấy giờ thực sau khi chờ khóa trong cùng lượt đọc reservation.
  @Query(
      value =
          """
          select r.id as "id", r.event_id as "eventId", r.buyer_subject as "buyerSubject",
                 r.state as "state", r.expires_at as "expiresAt", clock_timestamp() as "decisionAt",
                 exists(select 1 from booking_schema.tbl_promotion_usages u
                   where u.reservation_id=r.id and u.state in ('HELD','USED')) as "hasPromotionUsage"
          from booking_schema.tbl_reservations r where r.order_id = :orderId
          """,
      nativeQuery = true)
  Optional<PurchaseReservation> findForPurchaseByOrderId(@Param("orderId") UUID orderId);

  interface PurchaseReservation {
    UUID getId();

    UUID getEventId();

    String getBuyerSubject();

    ReservationState getState();

    Instant getExpiresAt();

    Instant getDecisionAt();

    boolean getHasPromotionUsage();
  }
}
