package com.flashticket.payment_service.repository;

import com.flashticket.payment_service.entity.EventFinanceSnapshot;
import jakarta.persistence.LockModeType;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface EventFinanceSnapshotRepository extends JpaRepository<EventFinanceSnapshot, UUID> {
  // Chỉ khóa finance; snapshot và Saga vẫn được khóa sau theo thứ tự hiện có.
  @Lock(LockModeType.PESSIMISTIC_READ)
  @Query(
      """
      select e from EventFinanceSnapshot e
      where e.eventId = (
        select s.eventId from OrderPaymentSnapshot s where s.orderId = :orderId)
      """)
  java.util.Optional<EventFinanceSnapshot> findForProcessingByOrderId(
      @Param("orderId") UUID orderId);

  @Lock(LockModeType.PESSIMISTIC_READ)
  @Query("select e from EventFinanceSnapshot e where e.eventId = :eventId")
  java.util.Optional<EventFinanceSnapshot> findForProcessingByEventId(
      @Param("eventId") UUID eventId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select e from EventFinanceSnapshot e where e.eventId = :eventId")
  java.util.Optional<EventFinanceSnapshot> findForUpdateByEventId(@Param("eventId") UUID eventId);
}
