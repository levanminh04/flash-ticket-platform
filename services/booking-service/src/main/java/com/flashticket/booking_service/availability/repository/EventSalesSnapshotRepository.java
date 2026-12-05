package com.flashticket.booking_service.availability.repository;

import com.flashticket.booking_service.dto.projection.EventTitleProjection;
import com.flashticket.booking_service.entity.EventSalesSnapshot;
import com.flashticket.booking_service.enums.EventState;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface EventSalesSnapshotRepository extends JpaRepository<EventSalesSnapshot, UUID> {
  // Chỉ đọc JSON khi cache miss, không đưa full entity vào persistence context.
  @Query(
      "select s.configurationSnapshot from EventSalesSnapshot s where s.eventId = :eventId and s.sourceConfigVersion = :sourceConfigVersion")
  Optional<Object> findConfigurationByEventIdAndSourceConfigVersion(
      @Param("eventId") UUID eventId, @Param("sourceConfigVersion") Long sourceConfigVersion);

  // JSON text hẹp để Jackson map DTO, không hydrate hoặc truyền cả seat map.
  @Query(
      value =
          """
          select cast(jsonb_build_object(
              'eventId', s.configuration_snapshot -> 'eventId',
              'sourceConfigVersion', s.configuration_snapshot -> 'sourceConfigVersion',
              'mode', s.configuration_snapshot -> 'mode',
              'eventTitle', s.configuration_snapshot -> 'eventTitle',
              'eventStartsAt', s.configuration_snapshot -> 'eventStartsAt',
              'eventEndsAt', s.configuration_snapshot -> 'eventEndsAt',
              'venueName', s.configuration_snapshot -> 'venueName') as text)
          from booking_schema.tbl_event_sales_snapshots s
          where s.event_id = :eventId and s.source_config_version = :sourceConfigVersion
          """,
      nativeQuery = true)
  Optional<String> findPurchaseDetailsJsonByEventIdAndSourceConfigVersion(
      @Param("eventId") UUID eventId, @Param("sourceConfigVersion") Long sourceConfigVersion);

  @Query(
      value =
          """
          select s.event_id as "eventId",
                 s.configuration_snapshot ->> 'eventTitle' as "eventTitle"
          from booking_schema.tbl_event_sales_snapshots s
          where s.event_id in (:eventIds)
          """,
      nativeQuery = true)
  List<EventTitleProjection> findEventTitlesByEventIdIn(@Param("eventIds") List<UUID> eventIds);

  // Chỉ đọc owner để kiểm quyền trước cache, không khóa hoặc tải JSON cấu hình.
  @Query(
      "select s.organizerSubject from EventSalesSnapshot s where s.eventId = :eventId and s.eventStatus in :eventStates")
  Optional<String> findSalesOrganizerSubjectByEventId(
      @Param("eventId") UUID eventId, @Param("eventStates") List<EventState> eventStates);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<EventSalesSnapshot> findByEventId(UUID eventId);

  // Nhiều đơn được đọc cùng lúc; consumer cập nhật phải chờ các đơn kết thúc.
  @Lock(LockModeType.PESSIMISTIC_READ)
  Optional<EventSalesSnapshot> findForBookingByEventId(UUID eventId);
}
