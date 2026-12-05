package com.flashticket.payment_service.repository;

import com.flashticket.payment_service.entity.OrderPaymentSnapshot;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderPaymentSnapshotRepository extends JpaRepository<OrderPaymentSnapshot, UUID> {
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select s from OrderPaymentSnapshot s where s.orderId = :orderId")
  Optional<OrderPaymentSnapshot> findForUpdateByOrderId(@Param("orderId") UUID orderId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      """
      select s from OrderPaymentSnapshot s
      where s.orderId = (select a.orderId from PaymentAttempt a where a.id = :attemptId)
      """)
  Optional<OrderPaymentSnapshot> findForUpdateByAttemptId(@Param("attemptId") UUID attemptId);

  @Query("select s.eventId from OrderPaymentSnapshot s where s.orderId = :orderId")
  Optional<UUID> findEventIdByOrderId(@Param("orderId") UUID orderId);

  interface OrderPaymentAccess {
    UUID getOrderId();

    String getBuyerSubject();

    Instant getExpiresAt();

    UUID getAcceptedChargeId();
  }

  // Chưa xác nhận thanh toán vẫn trả snapshot, charge ID khi đó là null.
  @Query(
      """
      select s.orderId as orderId, s.buyerSubject as buyerSubject,
             s.expiresAt as expiresAt, c.chargeId as acceptedChargeId
      from OrderPaymentSnapshot s
      left join s.confirmation c
      where s.orderId = :orderId
      """)
  Optional<OrderPaymentAccess> findAccessByOrderId(@Param("orderId") UUID orderId);
}
