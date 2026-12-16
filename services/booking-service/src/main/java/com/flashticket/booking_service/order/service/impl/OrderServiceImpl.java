package com.flashticket.booking_service.order.service.impl;

import com.flashticket.booking_service.availability.event.AvailabilityChangedEvent;
import com.flashticket.booking_service.availability.repository.*;
import com.flashticket.booking_service.availability.service.QuantityInventoryBucketService;
import com.flashticket.booking_service.availability.service.SalesConfigurationCacheService;
import com.flashticket.booking_service.dto.message.AcceptPayment;
import com.flashticket.booking_service.dto.message.BookingIssuanceResult;
import com.flashticket.booking_service.dto.message.Envelope;
import com.flashticket.booking_service.dto.message.OrderCompleted;
import com.flashticket.booking_service.dto.message.PaymentDecision;
import com.flashticket.booking_service.dto.projection.OrderStateTotals;
import com.flashticket.booking_service.dto.projection.TicketTypeStateTotals;
import com.flashticket.booking_service.dto.request.CreateOrderRequest;
import com.flashticket.booking_service.dto.request.OrderSelection;
import com.flashticket.booking_service.dto.response.EventSalesStatisticsPage;
import com.flashticket.booking_service.dto.response.OrderPage;
import com.flashticket.booking_service.dto.response.OrderView;
import com.flashticket.booking_service.dto.response.SalesStatisticsChartView;
import com.flashticket.booking_service.dto.response.SalesStatisticsSummaryView;
import com.flashticket.booking_service.dto.response.SalesSummaryView;
import com.flashticket.booking_service.dto.snapshot.CachedSalesConfiguration;
import com.flashticket.booking_service.dto.snapshot.PurchaseEventDetails;
import com.flashticket.booking_service.dto.snapshot.PurchaseSnapshot;
import com.flashticket.booking_service.dto.snapshot.SeatSelectionSnapshot;
import com.flashticket.booking_service.dto.snapshot.SelectionSnapshot;
import com.flashticket.booking_service.entity.*;
import com.flashticket.booking_service.enums.Currency;
import com.flashticket.booking_service.enums.EventState;
import com.flashticket.booking_service.enums.OrderState;
import com.flashticket.booking_service.enums.PromotionUsageState;
import com.flashticket.booking_service.enums.ReservationState;
import com.flashticket.booking_service.enums.ResourceKind;
import com.flashticket.booking_service.enums.SalesGrouping;
import com.flashticket.booking_service.enums.SeatState;
import com.flashticket.booking_service.enums.SectorType;
import com.flashticket.booking_service.exception.BusinessException;
import com.flashticket.booking_service.exception.ErrorCode;
import com.flashticket.booking_service.mapper.MappingValueConverter;
import com.flashticket.booking_service.mapper.OutboxMessageMapper;
import com.flashticket.booking_service.messaging.repository.InboxMessageRepository;
import com.flashticket.booking_service.messaging.repository.OutboxMessageRepository;
import com.flashticket.booking_service.observability.AcceptPaymentObservation;
import com.flashticket.booking_service.order.event.BuyerOrdersChangedEvent;
import com.flashticket.booking_service.order.repository.IdempotencyRequestRepository;
import com.flashticket.booking_service.order.repository.OrderRepository;
import com.flashticket.booking_service.order.service.OrderService;
import com.flashticket.booking_service.order.service.OrderViewAssembler;
import com.flashticket.booking_service.promotion.repository.PromotionInventoryRepository;
import com.flashticket.booking_service.promotion.repository.PromotionUsageRepository;
import com.flashticket.booking_service.reservation.repository.ReservationRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.validation.Validator;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class OrderServiceImpl implements OrderService {
  private static final List<EventState> SALES_EVENT_STATES =
      List.of(EventState.PUBLISHED, EventState.CANCELLED);

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public SalesStatisticsSummaryView getSalesStatisticsSummary(
      String organizerSubject, LocalDate from, LocalDate to) {
    var filter = resolveSalesStatisticsFilter(organizerSubject, from, to);
    var orderTotals =
        organizerSubject == null
            ? orderRepository.sumSystemOrderTotalsByState(
                filter.fromInclusive, filter.toExclusive, SALES_EVENT_STATES)
            : orderRepository.sumOrganizerOrderTotalsByState(
                organizerSubject, filter.fromInclusive, filter.toExclusive, SALES_EVENT_STATES);
    var ticketTotals =
        organizerSubject == null
            ? orderRepository.sumSystemTicketTotalsByState(
                filter.fromInclusive, filter.toExclusive, SALES_EVENT_STATES)
            : orderRepository.sumOrganizerTicketTotalsByState(
                organizerSubject, filter.fromInclusive, filter.toExclusive, SALES_EVENT_STATES);
    var ordersByState = new EnumMap<OrderState, OrderStateTotals>(OrderState.class);
    for (var row : orderTotals) ordersByState.put(row.getState(), row);
    var ticketsByState = new EnumMap<OrderState, Long>(OrderState.class);
    for (var row : ticketTotals) ticketsByState.put(row.getState(), row.getTicketCount());
    var byState = new ArrayList<SalesSummaryView.StateSales>();
    long soldOrders = 0;
    long soldTickets = 0;
    var soldSubtotal = BigDecimal.ZERO;
    var soldDiscount = BigDecimal.ZERO;
    var soldRevenue = BigDecimal.ZERO;
    for (var state : OrderState.values()) {
      var row = ordersByState.get(state);
      long orderCount = row == null ? 0 : row.getOrderCount();
      long ticketCount = ticketsByState.getOrDefault(state, 0L);
      var subtotal = row == null ? BigDecimal.ZERO : row.getSubtotal();
      var discount = row == null ? BigDecimal.ZERO : row.getDiscount();
      var total = row == null ? BigDecimal.ZERO : row.getTotal();
      // Tổng nhiều đơn có thể vượt precision của một đơn; không dùng converter giới hạn 19 chữ số.
      byState.add(
          new SalesSummaryView.StateSales(
              state,
              orderCount,
              ticketCount,
              subtotal.toPlainString(),
              discount.toPlainString(),
              total.toPlainString()));
      if (SOLD_ORDER_STATES.contains(state)) {
        soldOrders += orderCount;
        soldTickets += ticketCount;
        soldSubtotal = soldSubtotal.add(subtotal);
        soldDiscount = soldDiscount.add(discount);
        soldRevenue = soldRevenue.add(total);
      }
    }
    return new SalesStatisticsSummaryView(
        filter.from,
        filter.to,
        organizerSubject,
        SALES_SUMMARY_ZONE.getId(),
        filter.asOf,
        Currency.VND,
        soldOrders,
        soldTickets,
        soldSubtotal.toPlainString(),
        soldDiscount.toPlainString(),
        soldRevenue.toPlainString(),
        byState);
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public SalesStatisticsChartView getSalesStatisticsChart(
      String organizerSubject, LocalDate from, LocalDate to, SalesGrouping groupBy) {
    if (groupBy == null) throw new BusinessException(ErrorCode.INVALID_REQUEST);
    var filter = resolveSalesStatisticsFilter(organizerSubject, from, to);
    var periodUnit =
        switch (groupBy) {
          case DAY -> ChronoUnit.DAYS;
          case WEEK -> ChronoUnit.WEEKS;
          case MONTH -> ChronoUnit.MONTHS;
        };
    int maxPeriods =
        switch (groupBy) {
          case DAY -> 366;
          case WEEK -> 104;
          case MONTH -> 60;
        };
    LocalDate firstPeriod;
    LocalDate endExclusive;
    int periodCount;
    try {
      // Tính cả kỳ đầu và kỳ cuối dù khoảng yêu cầu chỉ chứa một phần của kỳ.
      firstPeriod = getSalesPeriodStart(filter.from, groupBy);
      var lastPeriod = getSalesPeriodStart(filter.to, groupBy);
      long periods = periodUnit.between(firstPeriod, lastPeriod) + 1;
      if (periods > maxPeriods) throw new BusinessException(ErrorCode.INVALID_DATE_RANGE);
      endExclusive = lastPeriod.plus(1, periodUnit);
      periodCount = (int) periods;
    } catch (java.time.DateTimeException | ArithmeticException exception) {
      throw new BusinessException(ErrorCode.INVALID_DATE_RANGE);
    }
    // Hai query cho toàn khoảng, không query riêng từng ngày/tuần/tháng.
    var orderTotals =
        organizerSubject == null
            ? orderRepository.sumSystemDailyOrderSales(
                filter.fromInclusive, filter.toExclusive, SALES_EVENT_STATES, SOLD_ORDER_STATES)
            : orderRepository.sumOrganizerDailyOrderSales(
                organizerSubject,
                filter.fromInclusive,
                filter.toExclusive,
                SALES_EVENT_STATES,
                SOLD_ORDER_STATES);
    var ticketTotals =
        organizerSubject == null
            ? orderRepository.sumSystemDailyTicketSales(
                filter.fromInclusive, filter.toExclusive, SALES_EVENT_STATES, SOLD_ORDER_STATES)
            : orderRepository.sumOrganizerDailyTicketSales(
                organizerSubject,
                filter.fromInclusive,
                filter.toExclusive,
                SALES_EVENT_STATES,
                SOLD_ORDER_STATES);
    var counts = new HashMap<LocalDate, Long>();
    var tickets = new HashMap<LocalDate, Long>();
    var revenue = new HashMap<LocalDate, BigDecimal>();
    for (var row : orderTotals) {
      var period = getSalesPeriodStart(LocalDate.parse(row.getDay()), groupBy);
      counts.merge(period, row.getOrderCount(), Long::sum);
      revenue.merge(period, row.getRevenue(), BigDecimal::add);
    }
    for (var row : ticketTotals) {
      var period = getSalesPeriodStart(LocalDate.parse(row.getDay()), groupBy);
      tickets.merge(period, row.getTicketCount(), Long::sum);
    }
    var items = new ArrayList<SalesStatisticsChartView.PeriodSales>(periodCount);
    var period = firstPeriod;
    while (period.isBefore(endExclusive)) {
      var next = period.plus(1, periodUnit);
      items.add(
          new SalesStatisticsChartView.PeriodSales(
              period,
              next.minusDays(1),
              counts.getOrDefault(period, 0L),
              tickets.getOrDefault(period, 0L),
              revenue.getOrDefault(period, BigDecimal.ZERO).toPlainString()));
      period = next;
    }
    return new SalesStatisticsChartView(
        filter.from,
        filter.to,
        organizerSubject,
        SALES_SUMMARY_ZONE.getId(),
        filter.asOf,
        Currency.VND,
        groupBy,
        items);
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public EventSalesStatisticsPage getEventSalesStatistics(
      String organizerSubject,
      LocalDate from,
      LocalDate to,
      int page,
      int size,
      String sortBy,
      Sort.Direction direction) {
    if (page < 0
        || size < 1
        || size > 100
        || (long) page * size > Integer.MAX_VALUE
        || direction == null
        || sortBy == null
        || !List.of("soldOrderCount", "soldTicketCount", "soldRevenue").contains(sortBy))
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    var filter = resolveSalesStatisticsFilter(organizerSubject, from, to);
    var pageable = PageRequest.of(page, size, Sort.by(direction, sortBy).and(Sort.by("eventId")));
    boolean rankByTickets = sortBy.equals("soldTicketCount");
    // Xếp hạng toàn bộ snapshot đủ điều kiện trước LIMIT/OFFSET; left join giữ sự kiện số liệu 0.
    org.springframework.data.domain.Page<Object[]> ranks;
    if (rankByTickets) {
      ranks =
          organizerSubject == null
              ? orderRepository.findSystemEventTicketSales(
                  filter.fromInclusive,
                  filter.toExclusive,
                  SALES_EVENT_STATES,
                  SOLD_ORDER_STATES,
                  pageable)
              : orderRepository.findOrganizerEventTicketSales(
                  organizerSubject,
                  filter.fromInclusive,
                  filter.toExclusive,
                  SALES_EVENT_STATES,
                  SOLD_ORDER_STATES,
                  pageable);
    } else {
      ranks =
          organizerSubject == null
              ? orderRepository.findSystemEventOrderSales(
                  filter.fromInclusive,
                  filter.toExclusive,
                  SALES_EVENT_STATES,
                  SOLD_ORDER_STATES,
                  pageable)
              : orderRepository.findOrganizerEventOrderSales(
                  organizerSubject,
                  filter.fromInclusive,
                  filter.toExclusive,
                  SALES_EVENT_STATES,
                  SOLD_ORDER_STATES,
                  pageable);
    }
    var items = new ArrayList<EventSalesStatisticsPage.EventSales>();
    if (ranks.hasContent()) {
      var eventIds = ranks.getContent().stream().map(row -> (UUID) row[0]).toList();
      var counts = new HashMap<UUID, Long>();
      var tickets = new HashMap<UUID, Long>();
      var revenue = new HashMap<UUID, BigDecimal>();
      for (var row : ranks) {
        var id = (UUID) row[0];
        if (rankByTickets) tickets.put(id, ((Number) row[1]).longValue());
        else {
          counts.put(id, ((Number) row[1]).longValue());
          revenue.put(id, (BigDecimal) row[2]);
        }
      }
      // Chỉ bổ sung metric còn thiếu cho ID trang, không join item vào query tiền.
      if (rankByTickets) {
        for (var row :
            orderRepository.sumOrderSalesByEventIds(
                eventIds, filter.fromInclusive, filter.toExclusive, SOLD_ORDER_STATES)) {
          counts.put(row.getEventId(), row.getSoldOrderCount());
          revenue.put(row.getEventId(), row.getSoldRevenue());
        }
      } else {
        for (var row :
            orderRepository.sumTicketSalesByEventIds(
                eventIds, filter.fromInclusive, filter.toExclusive, SOLD_ORDER_STATES))
          tickets.put(row.getEventId(), row.getSoldTicketCount());
      }
      var snapshots = new HashMap<UUID, EventSalesSnapshot>();
      for (var snapshot : eventSalesSnapshotRepository.findAllById(eventIds))
        snapshots.put(snapshot.getEventId(), snapshot);
      for (var id : eventIds) {
        var snapshot = snapshots.get(id);
        items.add(
            new EventSalesStatisticsPage.EventSales(
                id,
                snapshot.getConfigurationSnapshot().eventTitle(),
                snapshot.getOrganizerSubject(),
                snapshot.getEventStatus(),
                counts.getOrDefault(id, 0L),
                tickets.getOrDefault(id, 0L),
                revenue.getOrDefault(id, BigDecimal.ZERO).toPlainString()));
      }
    }
    return new EventSalesStatisticsPage(
        filter.from,
        filter.to,
        organizerSubject,
        SALES_SUMMARY_ZONE.getId(),
        filter.asOf,
        Currency.VND,
        items,
        page,
        size,
        ranks.getTotalElements(),
        ranks.getTotalPages());
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public SalesSummaryView getEventSalesStatistics(
      String organizerSubject, UUID eventId, LocalDate from, LocalDate to) {
    var filter = resolveSalesStatisticsFilter(organizerSubject, from, to);
    return buildSalesSummary(organizerSubject, eventId, filter.from, filter.to, filter.asOf);
  }

  @Override
  @Transactional(readOnly = true)
  public String getSalesEventOrganizerSubject(UUID eventId, String viewerSubject, boolean admin) {
    if (eventId == null) throw new BusinessException(ErrorCode.INVALID_REQUEST);
    return eventSalesSnapshotRepository
        .findSalesOrganizerSubjectByEventId(eventId, SALES_EVENT_STATES)
        .filter(owner -> admin || owner.equals(viewerSubject))
        .orElseThrow(() -> new BusinessException(ErrorCode.EVENT_NOT_FOUND));
  }

  private SalesStatisticsFilter resolveSalesStatisticsFilter(
      String organizerSubject, LocalDate from, LocalDate to) {
    if (organizerSubject != null && organizerSubject.isBlank())
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    var asOf = orderRepository.currentDatabaseTime();
    var today = LocalDate.ofInstant(asOf, SALES_SUMMARY_ZONE);
    var requestedFrom = from == null ? today.withDayOfMonth(1) : from;
    var requestedTo = to == null ? today : to;
    if (requestedFrom.isAfter(requestedTo))
      throw new BusinessException(ErrorCode.INVALID_DATE_RANGE);
    try {
      return new SalesStatisticsFilter(
          organizerSubject,
          requestedFrom,
          requestedTo,
          requestedFrom.atStartOfDay(SALES_SUMMARY_ZONE).toInstant(),
          requestedTo.plusDays(1).atStartOfDay(SALES_SUMMARY_ZONE).toInstant(),
          asOf);
    } catch (java.time.DateTimeException | ArithmeticException exception) {
      throw new BusinessException(ErrorCode.INVALID_DATE_RANGE);
    }
  }

  private LocalDate getSalesPeriodStart(LocalDate day, SalesGrouping groupBy) {
    return switch (groupBy) {
      case DAY -> day;
      case WEEK -> day.minusDays(day.getDayOfWeek().getValue() - 1L);
      case MONTH -> day.withDayOfMonth(1);
    };
  }

  @lombok.Getter
  @lombok.AllArgsConstructor
  private static final class SalesStatisticsFilter {
    private final String organizerSubject;
    private final LocalDate from;
    private final LocalDate to;
    private final Instant fromInclusive;
    private final Instant toExclusive;
    private final Instant asOf;
  }

  // Ranh giới "ngày" của sales summary tính theo giờ Việt Nam, DB vẫn lưu Instant UTC.
  private static final ZoneId SALES_SUMMARY_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
  private static final List<OrderState> SOLD_ORDER_STATES =
      List.of(OrderState.ISSUING, OrderState.COMPLETED);

  private final OrderRepository orderRepository;
  private final IdempotencyRequestRepository idempotencyRequestRepository;
  private final OrderViewAssembler orderViewAssembler;
  private final EventSalesSnapshotRepository eventSalesSnapshotRepository;
  private final EventSalesMetadataRepository eventSalesMetadataRepository;
  private final SalesConfigurationCacheService salesConfigurationCacheService;
  private final PurchaseLimitRepository purchaseLimitRepository;

  private final TicketTypeInventoryBucketRepository ticketTypeInventoryBucketRepository;
  private final QuantityInventoryBucketService quantityInventoryBucketService;
  private final SectorInventoryRepository sectorInventoryRepository;
  private final SeatInventoryRepository seatInventoryRepository;
  private final ReservationRepository reservationRepository;
  private final JsonMapper objectMapper;
  private final PromotionUsageRepository promotionUsageRepository;
  private final Validator validator;
  private final InboxMessageRepository inboxMessageRepository;
  private final OutboxMessageRepository outboxMessageRepository;
  private final OutboxMessageMapper outboxMessageMapper;
  private final PromotionInventoryRepository promotionInventoryRepository;
  private final ApplicationEventPublisher applicationEventPublisher;
  private final MappingValueConverter mappingValueConverter;
  private final MeterRegistry meterRegistry;

  @jakarta.persistence.PersistenceContext private jakarta.persistence.EntityManager entityManager;

  @Value("${purchase.stage-metrics-enabled:false}")
  private boolean stageMetricsEnabled;

  @Value("${booking.reservation.hold-duration}")
  private Duration reservationHoldDuration;

  @Value("${booking.reservation.lock-timeout}")
  private String reservationLockTimeout;

  @Override
  @Transactional
  public void cancelOrderForEventCancellation(UUID orderId) {
    if (orderId == null) throw new BusinessException(ErrorCode.INVALID_REQUEST);
    orderRepository.configureTransactionLockTimeout(reservationLockTimeout);
    var storedSnapshot =
        eventSalesMetadataRepository.findForProcessingByOrderId(orderId).orElse(null);
    if (storedSnapshot == null) {
      // Order đã mất thì không còn việc; thiếu metadata của order còn tồn tại vẫn là lỗi.
      if (orderRepository.findEventIdById(orderId).isEmpty()) return;
      throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
    }
    var eventId = storedSnapshot.getEventId();
    if (storedSnapshot.getEventStatus() != EventState.CANCELLED) return;
    var lockedOrder = orderRepository.findLockedById(orderId).orElse(null);
    if (lockedOrder == null
        || !List.of(
                OrderState.PENDING_PAYMENT,
                OrderState.ISSUING,
                OrderState.COMPLETED,
                OrderState.CANCELLED)
            .contains(lockedOrder.getLifecycleState())) return;
    var storedReservation =
        reservationRepository
            .findByOrderId(orderId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
    // Callback/worker khác có thể đã release trong lúc chờ khóa order.
    if (storedReservation.getState() == ReservationState.RELEASED) return;
    if (storedReservation.getState() == ReservationState.COMMITTED) {
      if (lockedOrder.getLifecycleState() == OrderState.PENDING_PAYMENT)
        throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
      // Helper cũ trả purchased/USED; không giả message FAILED hoặc gọi Payment.
      releaseResourcesAfterIssuanceFailure(lockedOrder);
    } else if (storedReservation.getState() == ReservationState.HELD) {
      if (lockedOrder.getLifecycleState() != OrderState.PENDING_PAYMENT
          && lockedOrder.getLifecycleState() != OrderState.CANCELLED)
        throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
      var allocations = storedReservation.getAllocations();
      var limitId = new PurchaseLimitId();
      limitId.setEventId(eventId);
      limitId.setBuyerSubject(lockedOrder.getBuyerSubject());
      var lockedLimit =
          purchaseLimitRepository
              .findLockedById(limitId)
              .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
      SectorInventory lockedSector = null;
      List<SeatInventory> lockedSeats = List.of();
      if (lockedOrder.getSalesMode() == com.flashticket.booking_service.enums.SalesMode.QUANTITY) {
        // QUANTITY cập nhật counter nguyên tử ở bước phân xử bên dưới.
      } else if (allocations.stream()
          .allMatch(a -> a.getResourceKind() == ResourceKind.STANDING_SECTOR)) {
        lockedSector =
            sectorInventoryRepository
                .findLockedBySectorId(lockedOrder.getSectorId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
      } else if (allocations.stream().allMatch(a -> a.getResourceKind() == ResourceKind.SEAT)) {
        lockedSeats =
            seatInventoryRepository.findLockedBySeatIdInOrderBySeatIdAsc(
                allocations.stream().map(ReservationAllocation::getSeatId).toList());
      } else throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
      var storedUsage =
          promotionUsageRepository
              .findByReservationIdAndStateIn(
                  storedReservation.getId(),
                  List.of(
                      PromotionUsageState.HELD,
                      PromotionUsageState.USED,
                      PromotionUsageState.RELEASED))
              .orElse(null);
      PromotionInventory lockedPromotion = null;
      if (storedUsage != null)
        lockedPromotion =
            promotionInventoryRepository
                .findLockedByPromotionId(storedUsage.getPromotion().getPromotionId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
      updatePurchaseLimitForPaymentDecision(
          lockedOrder, storedReservation, lockedLimit, ReservationState.RELEASED);
      if (lockedOrder.getSalesMode() == com.flashticket.booking_service.enums.SalesMode.QUANTITY)
        updateQuantityInventoryForPaymentDecision(
            lockedOrder,
            storedReservation,
            quantityInventoryBucketService.lockReservationBuckets(lockedOrder, storedReservation),
            ReservationState.RELEASED);
      else if (lockedSector != null)
        updateStandingInventoryForPaymentDecision(
            lockedOrder, storedReservation, lockedSector, ReservationState.RELEASED);
      else
        updateSeatedInventoryForPaymentDecision(
            lockedOrder, storedReservation, lockedSeats, ReservationState.RELEASED);
      updatePromotionUsageForPaymentDecision(
          lockedOrder, storedUsage, lockedPromotion, ReservationState.RELEASED);
      allocations.forEach(a -> a.setState(ReservationState.RELEASED));
      storedReservation.setState(ReservationState.RELEASED);
      reservationRepository.save(storedReservation);
    } else throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    // Hủy event không chờ expiry; giữ accepted/frozen để đối chiếu khoản thu đến trễ.
    lockedOrder.setLifecycleState(OrderState.CANCELLED);
    lockedOrder.setUpdatedAt(orderRepository.currentDatabaseTime());
    orderRepository.save(lockedOrder);
    applicationEventPublisher.publishEvent(
        new BuyerOrdersChangedEvent(lockedOrder.getBuyerSubject()));
    // Toàn bộ release và order commit cùng nhau; lỗi commit đi ra worker để retry.
  }

  @Override
  @Transactional(readOnly = true)
  public OrderView getOrder(String buyerSubject, UUID orderId) {
    if (buyerSubject == null || buyerSubject.isBlank())
      throw new BusinessException(ErrorCode.UNAUTHENTICATED);
    if (orderId == null) throw new BusinessException(ErrorCode.INVALID_REQUEST);
    var order =
        orderRepository
            .findByIdAndBuyerSubject(orderId, buyerSubject)
            .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
    var eventTitleByEventId = new HashMap<UUID, String>();
    for (var title :
        eventSalesSnapshotRepository.findEventTitlesByEventIdIn(List.of(order.getEventId())))
      eventTitleByEventId.put(title.getEventId(), title.getEventTitle());
    return orderViewAssembler.toViews(List.of(order), eventTitleByEventId).getFirst();
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public OrderPage getOrders(String buyerSubject, OrderState state, int page, int size) {
    // Id/count và chi tiết cùng snapshot để đơn đổi state giữa hai query vẫn khớp bộ lọc.
    if (buyerSubject == null || buyerSubject.isBlank())
      throw new BusinessException(ErrorCode.UNAUTHENTICATED);
    // Giới hạn kích thước trang 1..100 theo B13 §9.
    if (page < 0 || size < 1 || size > 100) throw new BusinessException(ErrorCode.INVALID_REQUEST);
    var pageRequest = PageRequest.of(page, size);
    var orderPageRows =
        orderRepository.findBuyerOrderPageWithTitles(
            buyerSubject, state == null ? null : state.name(), size, pageRequest.getOffset());
    long totalElements = orderRepository.countBuyerOrdersBySubjectAndState(buyerSubject, state);
    var orderViews = new ArrayList<OrderView>();
    if (!orderPageRows.isEmpty()) {
      var orderIds = orderPageRows.stream().map(row -> row.getOrderId()).toList();
      var orderById = new HashMap<UUID, Order>();
      for (Order order : orderRepository.findWithItemsByIdIn(orderIds))
        orderById.put(order.getId(), order);
      // Query IN không giữ thứ tự; tên và id đã cùng lấy từ trang trước khi fetch items.
      var orderedOrders = new ArrayList<Order>();
      var eventTitleByEventId = new HashMap<UUID, String>();
      for (var row : orderPageRows) {
        var order = orderById.get(row.getOrderId());
        orderedOrders.add(order);
        eventTitleByEventId.put(order.getEventId(), row.getEventTitle());
      }
      orderViews.addAll(orderViewAssembler.toViews(orderedOrders, eventTitleByEventId));
    }
    int totalPages = (int) Math.ceil((double) totalElements / size);
    return new OrderPage(orderViews, page, size, totalElements, totalPages);
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public SalesSummaryView getSalesSummary(
      String organizerSubject, UUID eventId, LocalDate from, LocalDate to) {
    return buildSalesSummary(organizerSubject, eventId, from, to, null);
  }

  private SalesSummaryView buildSalesSummary(
      String organizerSubject, UUID eventId, LocalDate from, LocalDate to, Instant resolvedAsOf) {
    // Số đơn/tiền và số vé cùng snapshot dù transaction khác đang cập nhật đơn.
    if (organizerSubject == null || organizerSubject.isBlank())
      throw new BusinessException(ErrorCode.UNAUTHENTICATED);
    if (eventId == null) throw new BusinessException(ErrorCode.INVALID_REQUEST);
    // Event của organizer khác trả giống event không tồn tại để không lộ eventId của người khác.
    var storedSnapshot =
        eventSalesSnapshotRepository
            .findById(eventId)
            .filter(snapshot -> organizerSubject.equals(snapshot.getOrganizerSubject()))
            .orElseThrow(() -> new BusinessException(ErrorCode.EVENT_NOT_FOUND));
    var asOf = resolvedAsOf == null ? orderRepository.currentDatabaseTime() : resolvedAsOf;
    var requestedFrom =
        from != null
            ? from
            : LocalDate.ofInstant(storedSnapshot.getSaleStartsAt(), SALES_SUMMARY_ZONE);
    var requestedTo = to != null ? to : LocalDate.ofInstant(asOf, SALES_SUMMARY_ZONE);
    if (requestedFrom.isAfter(requestedTo))
      throw new BusinessException(ErrorCode.INVALID_DATE_RANGE);
    // Lọc theo thời điểm tạo đơn: [from 00:00, to+1 00:00) giờ VN.
    var fromInclusive = requestedFrom.atStartOfDay(SALES_SUMMARY_ZONE).toInstant();
    var toExclusive = requestedTo.plusDays(1).atStartOfDay(SALES_SUMMARY_ZONE).toInstant();

    var orderTotalsByState = new EnumMap<OrderState, OrderStateTotals>(OrderState.class);
    for (OrderStateTotals orderTotals :
        orderRepository.sumOrderTotalsByState(eventId, fromInclusive, toExclusive))
      orderTotalsByState.put(orderTotals.getState(), orderTotals);
    var ticketCountByState = new EnumMap<OrderState, Long>(OrderState.class);
    var soldQuantityByTicketTypeId = new LinkedHashMap<UUID, Long>();
    var soldLineSubtotalByTicketTypeId = new HashMap<UUID, BigDecimal>();
    var ticketTypeNameById = new HashMap<UUID, String>();
    for (TicketTypeStateTotals ticketTypeTotals :
        orderRepository.sumTicketTypeTotalsByState(eventId, fromInclusive, toExclusive)) {
      ticketCountByState.merge(
          ticketTypeTotals.getState(), ticketTypeTotals.getQuantity(), Long::sum);
      if (!SOLD_ORDER_STATES.contains(ticketTypeTotals.getState())) continue;
      // ISSUING và COMPLETED của cùng loại vé gộp thành một dòng đã bán.
      soldQuantityByTicketTypeId.merge(
          ticketTypeTotals.getTicketTypeId(), ticketTypeTotals.getQuantity(), Long::sum);
      soldLineSubtotalByTicketTypeId.merge(
          ticketTypeTotals.getTicketTypeId(), ticketTypeTotals.getLineSubtotal(), BigDecimal::add);
      ticketTypeNameById.putIfAbsent(
          ticketTypeTotals.getTicketTypeId(), ticketTypeTotals.getTicketTypeName());
    }

    var byState = new ArrayList<SalesSummaryView.StateSales>();
    long soldOrderCount = 0;
    long soldTicketCount = 0;
    var soldSubtotal = BigDecimal.ZERO;
    var soldDiscount = BigDecimal.ZERO;
    var soldRevenue = BigDecimal.ZERO;
    // Trả đủ mọi trạng thái, trạng thái không có đơn trả 0 để FE theo dõi được.
    for (OrderState state : OrderState.values()) {
      var orderTotals = orderTotalsByState.get(state);
      long orderCount = orderTotals == null ? 0 : orderTotals.getOrderCount();
      long ticketCount = ticketCountByState.getOrDefault(state, 0L);
      var subtotal = orderTotals == null ? BigDecimal.ZERO : orderTotals.getSubtotal();
      var discount = orderTotals == null ? BigDecimal.ZERO : orderTotals.getDiscount();
      var total = orderTotals == null ? BigDecimal.ZERO : orderTotals.getTotal();
      byState.add(
          new SalesSummaryView.StateSales(
              state,
              orderCount,
              ticketCount,
              mappingValueConverter.toMoney(subtotal),
              mappingValueConverter.toMoney(discount),
              mappingValueConverter.toMoney(total)));
      if (SOLD_ORDER_STATES.contains(state)) {
        soldOrderCount += orderCount;
        soldTicketCount += ticketCount;
        soldSubtotal = soldSubtotal.add(subtotal);
        soldDiscount = soldDiscount.add(discount);
        soldRevenue = soldRevenue.add(total);
      }
    }
    var byTicketType = new ArrayList<SalesSummaryView.TicketTypeSales>();
    for (var soldQuantity : soldQuantityByTicketTypeId.entrySet())
      byTicketType.add(
          new SalesSummaryView.TicketTypeSales(
              soldQuantity.getKey(),
              ticketTypeNameById.get(soldQuantity.getKey()),
              soldQuantity.getValue(),
              mappingValueConverter.toMoney(
                  soldLineSubtotalByTicketTypeId.get(soldQuantity.getKey()))));

    return new SalesSummaryView(
        eventId,
        storedSnapshot.getConfigurationSnapshot().eventTitle(),
        requestedFrom,
        requestedTo,
        SALES_SUMMARY_ZONE.getId(),
        asOf,
        Currency.VND,
        soldOrderCount,
        soldTicketCount,
        mappingValueConverter.toMoney(soldSubtotal),
        mappingValueConverter.toMoney(soldDiscount),
        mappingValueConverter.toMoney(soldRevenue),
        byState,
        byTicketType);
  }

  @Override
  @Transactional
  public OrderView cancelOrder(String buyerSubject, UUID orderId) {
    if (buyerSubject == null || buyerSubject.isBlank())
      throw new BusinessException(ErrorCode.UNAUTHENTICATED);
    if (orderId == null) throw new BusinessException(ErrorCode.INVALID_REQUEST);
    orderRepository.configureTransactionLockTimeout(reservationLockTimeout);
    var storedSnapshot =
        eventSalesMetadataRepository
            .findForPurchaseByOrderIdAndBuyerSubject(orderId, buyerSubject)
            .orElse(null);
    if (storedSnapshot == null) {
      // Chỉ nhánh lỗi cần lookup riêng để phân biệt sai buyer/order với thiếu metadata.
      orderRepository
          .findEventIdByIdAndBuyerSubject(orderId, buyerSubject)
          .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
      throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
    }
    var eventId = storedSnapshot.getEventId();
    var lockedOrder =
        orderRepository
            .findLockedByIdAndBuyerSubject(orderId, buyerSubject)
            .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
    // Yêu cầu hủy trước có thể đã commit trong lúc chờ khóa; không trả tài nguyên lần hai.
    if (lockedOrder.getLifecycleState() == OrderState.CANCELLED)
      return orderViewAssembler.toView(lockedOrder);
    if (lockedOrder.getLifecycleState() == OrderState.EXPIRED)
      throw new BusinessException(ErrorCode.ORDER_EXPIRED);
    if (lockedOrder.getLifecycleState() != OrderState.PENDING_PAYMENT)
      throw new BusinessException(ErrorCode.ORDER_NOT_CANCELLABLE);
    if (storedSnapshot.getEventStatus() == EventState.CANCELLED)
      throw new BusinessException(ErrorCode.EVENT_NOT_ON_SALE);
    if (lockedOrder.getAcceptedChargeId() != null || lockedOrder.getAcceptedAt() != null)
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    var storedReservation =
        reservationRepository
            .findByOrderId(orderId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
    if (storedReservation.getState() != ReservationState.HELD)
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    var allocations = storedReservation.getAllocations();
    var limitId = new PurchaseLimitId();
    limitId.setEventId(eventId);
    limitId.setBuyerSubject(buyerSubject);
    var lockedLimit =
        purchaseLimitRepository
            .findLockedById(limitId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
    SectorInventory lockedSector = null;
    List<SeatInventory> lockedSeats = List.of();
    if (lockedOrder.getSalesMode() == com.flashticket.booking_service.enums.SalesMode.QUANTITY) {
      // QUANTITY cập nhật counter nguyên tử ở bước phân xử bên dưới.
    } else if (allocations.stream()
        .allMatch(a -> a.getResourceKind() == ResourceKind.STANDING_SECTOR)) {
      lockedSector =
          sectorInventoryRepository
              .findLockedBySectorId(lockedOrder.getSectorId())
              .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
    } else if (allocations.stream().allMatch(a -> a.getResourceKind() == ResourceKind.SEAT)) {
      lockedSeats =
          seatInventoryRepository.findLockedBySeatIdInOrderBySeatIdAsc(
              allocations.stream().map(ReservationAllocation::getSeatId).toList());
    } else throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    var storedUsage =
        promotionUsageRepository
            .findByReservationIdAndStateIn(
                storedReservation.getId(),
                List.of(
                    PromotionUsageState.HELD,
                    PromotionUsageState.USED,
                    PromotionUsageState.RELEASED))
            .orElse(null);
    PromotionInventory lockedPromotion = null;
    if (storedUsage != null)
      lockedPromotion =
          promotionInventoryRepository
              .findLockedByPromotionId(storedUsage.getPromotion().getPromotionId())
              .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
    var lockedBuckets =
        lockedOrder.getSalesMode() == com.flashticket.booking_service.enums.SalesMode.QUANTITY
            ? quantityInventoryBucketService.lockReservationBuckets(lockedOrder, storedReservation)
            : List.<TicketTypeInventoryBucket>of();
    Instant decisionAt = orderRepository.currentDatabaseTime();
    if (!decisionAt.isBefore(lockedOrder.getExpiresAt()))
      throw new BusinessException(ErrorCode.ORDER_EXPIRED);
    if (!lockedBuckets.isEmpty())
      updateQuantityInventoryForPaymentDecision(
          lockedOrder, storedReservation, lockedBuckets, ReservationState.RELEASED);
    updatePurchaseLimitForPaymentDecision(
        lockedOrder, storedReservation, lockedLimit, ReservationState.RELEASED);
    if (lockedSector != null)
      updateStandingInventoryForPaymentDecision(
          lockedOrder, storedReservation, lockedSector, ReservationState.RELEASED);
    else if (lockedOrder.getSalesMode() != com.flashticket.booking_service.enums.SalesMode.QUANTITY)
      updateSeatedInventoryForPaymentDecision(
          lockedOrder, storedReservation, lockedSeats, ReservationState.RELEASED);
    updatePromotionUsageForPaymentDecision(
        lockedOrder, storedUsage, lockedPromotion, ReservationState.RELEASED);
    allocations.forEach(a -> a.setState(ReservationState.RELEASED));
    storedReservation.setState(ReservationState.RELEASED);
    reservationRepository.save(storedReservation);
    lockedOrder.setLifecycleState(OrderState.CANCELLED);
    lockedOrder.setUpdatedAt(decisionAt);
    orderRepository.save(lockedOrder);
    applicationEventPublisher.publishEvent(
        new BuyerOrdersChangedEvent(lockedOrder.getBuyerSubject()));
    // Proxy commit xong mới trả về controller; lỗi flush/commit phải đi ra ngoài.
    return orderViewAssembler.toView(lockedOrder);
  }

  @Override
  @Transactional
  public void expireOrder(UUID orderId) {
    if (orderId == null) throw new BusinessException(ErrorCode.INVALID_REQUEST);
    orderRepository.configureTransactionLockTimeout(reservationLockTimeout);
    var storedSnapshot =
        eventSalesMetadataRepository.findForProcessingByOrderId(orderId).orElse(null);
    if (storedSnapshot == null) {
      // Order đã mất thì không còn việc; thiếu metadata của order còn tồn tại vẫn là lỗi.
      if (orderRepository.findEventIdById(orderId).isEmpty()) return;
      throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
    }
    var eventId = storedSnapshot.getEventId();
    var lockedOrder = orderRepository.findLockedById(orderId).orElse(null);
    // Payment có thể đã commit trong lúc worker chờ khóa order.
    if (lockedOrder == null || lockedOrder.getLifecycleState() != OrderState.PENDING_PAYMENT)
      return;
    if (lockedOrder.getAcceptedChargeId() != null || lockedOrder.getAcceptedAt() != null)
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    var storedReservation =
        reservationRepository
            .findByOrderId(orderId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
    if (storedReservation.getState() != ReservationState.HELD)
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    var allocations = storedReservation.getAllocations();
    var limitId = new PurchaseLimitId();
    limitId.setEventId(eventId);
    limitId.setBuyerSubject(lockedOrder.getBuyerSubject());
    var lockedLimit =
        purchaseLimitRepository
            .findLockedById(limitId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
    SectorInventory lockedSector = null;
    List<SeatInventory> lockedSeats = List.of();
    if (lockedOrder.getSalesMode() == com.flashticket.booking_service.enums.SalesMode.QUANTITY) {
      // QUANTITY cập nhật counter nguyên tử ở bước phân xử bên dưới.
    } else if (allocations.stream()
        .allMatch(a -> a.getResourceKind() == ResourceKind.STANDING_SECTOR)) {
      lockedSector =
          sectorInventoryRepository
              .findLockedBySectorId(lockedOrder.getSectorId())
              .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
    } else if (allocations.stream().allMatch(a -> a.getResourceKind() == ResourceKind.SEAT)) {
      lockedSeats =
          seatInventoryRepository.findLockedBySeatIdInOrderBySeatIdAsc(
              allocations.stream().map(ReservationAllocation::getSeatId).toList());
    } else throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    var storedUsage =
        promotionUsageRepository
            .findByReservationIdAndStateIn(
                storedReservation.getId(),
                List.of(
                    PromotionUsageState.HELD,
                    PromotionUsageState.USED,
                    PromotionUsageState.RELEASED))
            .orElse(null);
    PromotionInventory lockedPromotion = null;
    if (storedUsage != null)
      lockedPromotion =
          promotionInventoryRepository
              .findLockedByPromotionId(storedUsage.getPromotion().getPromotionId())
              .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
    var lockedBuckets =
        lockedOrder.getSalesMode() == com.flashticket.booking_service.enums.SalesMode.QUANTITY
            ? quantityInventoryBucketService.lockReservationBuckets(lockedOrder, storedReservation)
            : List.<TicketTypeInventoryBucket>of();
    Instant decisionAt = orderRepository.currentDatabaseTime();
    if (decisionAt.isBefore(lockedOrder.getExpiresAt())) return;
    if (!lockedBuckets.isEmpty())
      updateQuantityInventoryForPaymentDecision(
          lockedOrder, storedReservation, lockedBuckets, ReservationState.RELEASED);
    updatePurchaseLimitForPaymentDecision(
        lockedOrder, storedReservation, lockedLimit, ReservationState.RELEASED);
    if (lockedSector != null)
      updateStandingInventoryForPaymentDecision(
          lockedOrder, storedReservation, lockedSector, ReservationState.RELEASED);
    else if (lockedOrder.getSalesMode() != com.flashticket.booking_service.enums.SalesMode.QUANTITY)
      updateSeatedInventoryForPaymentDecision(
          lockedOrder, storedReservation, lockedSeats, ReservationState.RELEASED);
    updatePromotionUsageForPaymentDecision(
        lockedOrder, storedUsage, lockedPromotion, ReservationState.RELEASED);
    allocations.forEach(a -> a.setState(ReservationState.RELEASED));
    storedReservation.setState(ReservationState.RELEASED);
    reservationRepository.save(storedReservation);
    lockedOrder.setLifecycleState(
        storedSnapshot.getEventStatus() == EventState.CANCELLED
            ? OrderState.CANCELLED
            : OrderState.EXPIRED);
    lockedOrder.setUpdatedAt(decisionAt);
    orderRepository.save(lockedOrder);
    applicationEventPublisher.publishEvent(
        new BuyerOrdersChangedEvent(lockedOrder.getBuyerSubject()));
    // Lỗi flush/commit phải đi ra service proxy để worker nhận lỗi sau rollback.
  }

  @Override
  @Transactional
  public void processBookingIssuanceResult(Envelope<BookingIssuanceResult> message) {
    if (message == null
        || !validator.validate(message).isEmpty()
        || !message.aggregateId().equals(message.data().orderId())
        || !("ticket.issued.v1".equals(message.messageType())
                && message.data().state() == BookingIssuanceResult.State.COMPLETED
            || "booking.issuance-failed.v1".equals(message.messageType())
                && message.data().state() == BookingIssuanceResult.State.FAILED))
      throw new BusinessException(ErrorCode.INVALID_MESSAGE);
    String payloadHash = calculateIssuanceResultHash(message);
    orderRepository.configureTransactionLockTimeout(reservationLockTimeout);
    var storedSnapshot =
        eventSalesMetadataRepository
            .findForProcessingByOrderId(message.data().orderId())
            .orElseThrow(() -> new BusinessException(ErrorCode.ISSUANCE_RESULT_NOT_READY));
    UUID eventId = storedSnapshot.getEventId();
    var lockedOrder =
        orderRepository
            .findLockedById(message.data().orderId())
            .orElseThrow(() -> new BusinessException(ErrorCode.ISSUANCE_RESULT_NOT_READY));
    var receiptId = new InboxMessageId();
    receiptId.setConsumerName("booking.issuance-result");
    receiptId.setMessageId(message.messageId());
    // Hai queue có thể cùng xử lý order; message khác vừa commit trong lúc chờ khóa.
    var receipt = inboxMessageRepository.findById(receiptId);
    if (receipt.isPresent()) {
      if (!payloadHash.equals(receipt.get().getPayloadHash()))
        throw new BusinessException(ErrorCode.MESSAGE_ID_CONFLICT);
      return;
    }
    validateIssuanceResult(lockedOrder, message);
    OrderState previousState = lockedOrder.getLifecycleState();
    boolean cancelled =
        previousState == OrderState.CANCELLED
            || storedSnapshot.getEventStatus() == EventState.CANCELLED;
    boolean completed = message.data().state() == BookingIssuanceResult.State.COMPLETED;
    if (!completed && previousState != OrderState.ISSUANCE_FAILED) {
      // Trả purchased/used, kể cả event đóng bán/hủy; không chạy lại khi FAILED đã commit.
      releaseResourcesAfterIssuanceFailure(lockedOrder);
      lockedOrder.setLifecycleState(cancelled ? OrderState.CANCELLED : OrderState.ISSUANCE_FAILED);
    } else if (completed && previousState == OrderState.ISSUING) {
      lockedOrder.setLifecycleState(cancelled ? OrderState.CANCELLED : OrderState.COMPLETED);
    }
    Instant processedAt = orderRepository.currentDatabaseTime();
    if (previousState != lockedOrder.getLifecycleState()) {
      lockedOrder.setUpdatedAt(processedAt);
      orderRepository.save(lockedOrder);
      applicationEventPublisher.publishEvent(
          new BuyerOrdersChangedEvent(lockedOrder.getBuyerSubject()));
    }
    if (completed && !cancelled) enqueueOrderCompleted(message, processedAt);
    persistIssuanceResultReceipt(message, payloadHash, processedAt);
    // Không gọi broker ở đây: order, counter, inbox và outbox commit cùng nhau.
  }

  private String calculateIssuanceResultHash(Envelope<BookingIssuanceResult> message) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(objectMapper.writeValueAsBytes(message)));
    } catch (NoSuchAlgorithmException exception) {
      throw new BusinessException(ErrorCode.INTERNAL_ERROR, exception);
    }
  }

  private void validateIssuanceResult(Order lockedOrder, Envelope<BookingIssuanceResult> message) {
    if (lockedOrder.getLifecycleState() == OrderState.PENDING_PAYMENT
        && lockedOrder.getAcceptedChargeId() == null)
      throw new BusinessException(ErrorCode.ISSUANCE_RESULT_NOT_READY);
    var frozen = lockedOrder.getFrozenPurchaseSnapshot();
    if (lockedOrder.getAcceptedChargeId() == null
        || lockedOrder.getAcceptedAt() == null
        || !lockedOrder.getAcceptedChargeId().equals(message.data().chargeId())
        || frozen == null
        || !validator.validate(frozen).isEmpty()
        || !lockedOrder.getId().equals(frozen.orderId())
        || !lockedOrder.getEventId().equals(frozen.eventId())
        || !lockedOrder.getBuyerSubject().equals(frozen.buyerSubject())
        || !Objects.equals(lockedOrder.getPaymentFrozenAt(), frozen.frozenAt())
        || !Objects.equals(
            lockedOrder.getPaymentSnapshotVersion(), Long.valueOf(frozen.sourceOrderVersion()))
        || !message.aggregateVersion().equals(frozen.sourceOrderVersion())
        || !List.of(
                OrderState.ISSUING,
                OrderState.COMPLETED,
                OrderState.ISSUANCE_FAILED,
                OrderState.CANCELLED)
            .contains(lockedOrder.getLifecycleState()))
      throw new BusinessException(ErrorCode.ISSUANCE_RESULT_CONFLICT);
    boolean completed = message.data().state() == BookingIssuanceResult.State.COMPLETED;
    if (completed
            && (lockedOrder.getLifecycleState() == OrderState.ISSUANCE_FAILED
                || frozen.items().stream().mapToLong(PurchaseSnapshot.Item::quantity).sum()
                    != message.data().ticketCount())
        || !completed && lockedOrder.getLifecycleState() == OrderState.COMPLETED)
      throw new BusinessException(ErrorCode.ISSUANCE_RESULT_CONFLICT);
    // Không lưu/đối chiếu issuanceId; Payment chịu trách nhiệm kiểm đợt phát vé của Saga.
  }

  private void releaseResourcesAfterIssuanceFailure(Order lockedOrder) {
    var storedReservation =
        reservationRepository
            .findByOrderId(lockedOrder.getId())
            .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
    var allocations = storedReservation.getAllocations();
    if (!lockedOrder.getEventId().equals(storedReservation.getEventId())
        || !lockedOrder.getBuyerSubject().equals(storedReservation.getBuyerSubject())
        || !lockedOrder.getExpiresAt().equals(storedReservation.getExpiresAt())
        || !List.of(ReservationState.COMMITTED, ReservationState.RELEASED)
            .contains(storedReservation.getState())
        || allocations.isEmpty()
        || allocations.stream()
            .anyMatch(
                a ->
                    a.getState() != storedReservation.getState()
                        || !lockedOrder.getId().equals(a.getOrderId())
                        || !lockedOrder.getEventId().equals(a.getEventId())
                        || !lockedOrder.getId().equals(a.getOrderItem().getOrder().getId())
                        || a.getQuantity() == null
                        || a.getQuantity() <= 0))
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    var frozen = lockedOrder.getFrozenPurchaseSnapshot();
    if (lockedOrder.getItems().size() != frozen.items().size()
        || lockedOrder.getSalesMode() != frozen.mode()
        || !Objects.equals(lockedOrder.getSectorId(), frozen.sectorId()))
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    for (var storedItem : lockedOrder.getItems()) {
      var frozenItem =
          frozen.items().stream()
              .filter(i -> i.orderItemId().equals(storedItem.getId()))
              .findFirst()
              .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
      long allocated =
          allocations.stream()
              .filter(a -> a.getOrderItem().getId().equals(storedItem.getId()))
              .mapToLong(ReservationAllocation::getQuantity)
              .sum();
      if (allocated != storedItem.getQuantity()
          || allocated != frozenItem.quantity()
          || !storedItem.getEventId().equals(lockedOrder.getEventId())
          || !storedItem.getTicketTypeId().equals(frozenItem.ticketTypeId())
          || !Objects.equals(storedItem.getSectorId(), frozenItem.sectorId())
          || storedItem.getSelectionSnapshot() == null
          || storedItem.getSelectionSnapshot().seats() == null
          || !new HashSet<>(storedItem.getSelectionSnapshot().seats())
              .equals(new HashSet<>(frozenItem.seats())))
        throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    }
    if (allocations.stream()
        .anyMatch(
            a ->
                lockedOrder.getItems().stream()
                    .noneMatch(i -> i.getId().equals(a.getOrderItem().getId()))))
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    var limitId = new PurchaseLimitId();
    limitId.setEventId(lockedOrder.getEventId());
    limitId.setBuyerSubject(lockedOrder.getBuyerSubject());
    var lockedLimit =
        purchaseLimitRepository
            .findLockedById(limitId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
    SectorInventory lockedSector = null;
    List<SeatInventory> lockedSeats = List.of();
    boolean releaseInventory = storedReservation.getState() == ReservationState.COMMITTED;
    if (releaseInventory) {
      if (lockedOrder.getSalesMode() == com.flashticket.booking_service.enums.SalesMode.QUANTITY) {
        // QUANTITY cập nhật counter nguyên tử ở bước phân xử bên dưới.
      } else if (allocations.stream()
          .allMatch(a -> a.getResourceKind() == ResourceKind.STANDING_SECTOR)) {
        lockedSector =
            sectorInventoryRepository
                .findLockedBySectorId(lockedOrder.getSectorId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
      } else if (allocations.stream().allMatch(a -> a.getResourceKind() == ResourceKind.SEAT)) {
        lockedSeats =
            seatInventoryRepository.findLockedBySeatIdInOrderBySeatIdAsc(
                allocations.stream().map(ReservationAllocation::getSeatId).toList());
      } else throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    }
    var storedUsage =
        promotionUsageRepository
            .findByReservationIdAndStateIn(
                storedReservation.getId(),
                List.of(
                    PromotionUsageState.HELD,
                    PromotionUsageState.USED,
                    PromotionUsageState.RELEASED))
            .orElse(null);
    PromotionInventory lockedPromotion = null;
    if (storedUsage != null)
      lockedPromotion =
          promotionInventoryRepository
              .findLockedByPromotionId(storedUsage.getPromotion().getPromotionId())
              .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
    if ((storedUsage == null) != (frozen.promotion() == null))
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    if (releaseInventory) {
      releasePurchasedLimit(lockedOrder, storedReservation, lockedLimit);
      if (lockedOrder.getSalesMode() == com.flashticket.booking_service.enums.SalesMode.QUANTITY)
        releasePurchasedQuantityInventory(
            lockedOrder,
            storedReservation,
            quantityInventoryBucketService.lockReservationBuckets(lockedOrder, storedReservation));
      else if (lockedSector != null)
        releasePurchasedStandingInventory(lockedOrder, storedReservation, lockedSector);
      else releasePurchasedSeatInventory(lockedOrder, storedReservation, lockedSeats);
      allocations.forEach(a -> a.setState(ReservationState.RELEASED));
      storedReservation.setState(ReservationState.RELEASED);
      reservationRepository.save(storedReservation);
    }
    releaseUsedPromotion(lockedOrder, storedUsage, lockedPromotion);
  }

  private void releasePurchasedQuantityInventory(
      Order lockedOrder,
      Reservation storedReservation,
      List<TicketTypeInventoryBucket> lockedBuckets) {
    for (var bucket : lockedBuckets) {
      long quantity =
          storedReservation.getAllocations().stream()
              .filter(
                  a ->
                      a.getTicketTypeId().equals(bucket.getInventory().getTicketTypeId())
                          && (a.getInventoryBucket() == null
                              ? bucket.getBucketNo() == 0
                              : a.getInventoryBucket().getId().equals(bucket.getId())))
              .mapToLong(ReservationAllocation::getQuantity)
              .sum();
      if (quantity <= 0
          || !lockedOrder.getEventId().equals(bucket.getEventId())
          || bucket.getPurchased() < quantity)
        throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
      bucket.setPurchased(bucket.getPurchased() - quantity);
    }
    applicationEventPublisher.publishEvent(new AvailabilityChangedEvent(lockedOrder.getEventId()));
  }

  private void releasePurchasedStandingInventory(
      Order lockedOrder, Reservation storedReservation, SectorInventory lockedSector) {
    if (!lockedOrder.getEventId().equals(lockedSector.getEventId())
        || !lockedOrder.getSectorId().equals(lockedSector.getSectorId())
        || lockedSector.getSectorType() != SectorType.STANDING
        || storedReservation.getAllocations().stream()
            .anyMatch(
                a ->
                    a.getResourceKind() != ResourceKind.STANDING_SECTOR
                        || !lockedSector.getSectorId().equals(a.getSectorId())
                        || !lockedSector.getSectorId().equals(a.getOrderItem().getSectorId())))
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    long quantity =
        storedReservation.getAllocations().stream()
            .mapToLong(ReservationAllocation::getQuantity)
            .sum();
    if (lockedSector.getPurchased() < quantity)
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    lockedSector.setPurchased(lockedSector.getPurchased() - quantity);
    sectorInventoryRepository.save(lockedSector);
    // Listener chỉ vô hiệu hóa cache sau khi transaction bao ngoài commit thành công.
    applicationEventPublisher.publishEvent(new AvailabilityChangedEvent(lockedOrder.getEventId()));
  }

  private void releasePurchasedSeatInventory(
      Order lockedOrder, Reservation storedReservation, List<SeatInventory> lockedSeats) {
    var allocations = storedReservation.getAllocations();
    if (lockedSeats.size() != allocations.size())
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    for (var lockedSeat : lockedSeats) {
      var allocation =
          allocations.stream()
              .filter(a -> lockedSeat.getSeatId().equals(a.getSeatId()))
              .findFirst()
              .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
      if (allocation.getResourceKind() != ResourceKind.SEAT
          || allocation.getQuantity() != 1
          || lockedSeat.getState() != SeatState.PURCHASED
          || !storedReservation.getId().equals(lockedSeat.getCurrentReservationId())
          || !lockedOrder.getEventId().equals(lockedSeat.getEventId())
          || !lockedOrder.getSectorId().equals(lockedSeat.getSectorId())
          || lockedSeat.getSectorType() != SectorType.SEATED
          || !allocation.getOrderItem().getTicketTypeId().equals(lockedSeat.getTicketTypeId())
          || allocation.getOrderItem().getSelectionSnapshot().seats().stream()
              .noneMatch(s -> s.seatId().equals(lockedSeat.getSeatId()))
          || lockedSeat.getReservationGeneration() <= 0)
        throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
      // Chỉ trả ghế còn thuộc reservation này; không sửa ghế đã được R2 giữ lại.
      lockedSeat.setState(
          Boolean.TRUE.equals(lockedSeat.getIsHidden())
              ? SeatState.UNAVAILABLE
              : SeatState.AVAILABLE);
      lockedSeat.setCurrentReservationId(null);
    }
    seatInventoryRepository.saveAll(lockedSeats);
    // Listener chỉ vô hiệu hóa cache sau khi transaction bao ngoài commit thành công.
    applicationEventPublisher.publishEvent(new AvailabilityChangedEvent(lockedOrder.getEventId()));
  }

  private void releasePurchasedLimit(
      Order lockedOrder, Reservation storedReservation, PurchaseLimit lockedPurchaseLimit) {
    int quantity =
        Math.toIntExact(
            storedReservation.getAllocations().stream()
                .mapToLong(ReservationAllocation::getQuantity)
                .sum());
    if (!lockedOrder.getEventId().equals(lockedPurchaseLimit.getId().getEventId())
        || !lockedOrder.getBuyerSubject().equals(lockedPurchaseLimit.getId().getBuyerSubject())
        || lockedPurchaseLimit.getPurchased() < quantity)
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    lockedPurchaseLimit.setPurchased(lockedPurchaseLimit.getPurchased() - quantity);
    purchaseLimitRepository.save(lockedPurchaseLimit);
  }

  private void releaseUsedPromotion(
      Order lockedOrder, PromotionUsage storedUsage, PromotionInventory lockedPromotion) {
    if (storedUsage == null) return;
    var promotion = lockedOrder.getFrozenPurchaseSnapshot().promotion();
    if (promotion == null
        || !promotion.promotionId().equals(lockedPromotion.getPromotionId())
        || !lockedOrder.getEventId().equals(lockedPromotion.getEventId())
        || !lockedOrder.getEventId().equals(storedUsage.getEventId())
        || !lockedOrder.getBuyerSubject().equals(storedUsage.getBuyerSubject())
        || !lockedOrder.getExpiresAt().equals(storedUsage.getExpiresAt())
        || lockedOrder.getCurrency() != storedUsage.getCurrency()
        || lockedOrder.getDiscount().compareTo(storedUsage.getDiscount()) != 0
        || !List.of(PromotionUsageState.USED, PromotionUsageState.RELEASED)
            .contains(storedUsage.getState()))
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    if (storedUsage.getState() == PromotionUsageState.RELEASED) return;
    if (lockedPromotion.getUsed() < 1)
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    lockedPromotion.setUsed(lockedPromotion.getUsed() - 1);
    storedUsage.setState(PromotionUsageState.RELEASED);
    promotionUsageRepository.save(storedUsage);
    promotionInventoryRepository.save(lockedPromotion);
  }

  private void persistIssuanceResultReceipt(
      Envelope<BookingIssuanceResult> message, String payloadHash, Instant processedAt) {
    var id = new InboxMessageId();
    id.setConsumerName("booking.issuance-result");
    id.setMessageId(message.messageId());
    var receipt = new InboxMessage();
    receipt.setId(id);
    receipt.setPayloadHash(payloadHash);
    receipt.setProcessedAt(processedAt);
    // Version null => INSERT; trùng messageId phải rollback, không ghi đè receipt.
    inboxMessageRepository.save(receipt);
  }

  private void enqueueOrderCompleted(Envelope<BookingIssuanceResult> message, Instant occurredAt) {
    UUID responseId =
        UUID.nameUUIDFromBytes(
            ("booking.order-completed:" + message.messageId()).getBytes(StandardCharsets.UTF_8));
    var data = message.data();
    var response =
        new Envelope<>(
            responseId,
            "booking.order-completed.v1",
            1,
            data.orderId(),
            message.aggregateVersion(),
            occurredAt,
            message.correlationId(),
            message.messageId(),
            message.traceparent(),
            new OrderCompleted(
                data.orderId(), data.chargeId(), data.issuanceId(), data.ticketCount()));
    outboxMessageRepository.save(outboxMessageMapper.toEntity(response));
  }

  @Override
  @Transactional
  public PaymentDecision acceptPayment(Envelope<AcceptPayment> message) {
    var observation = new AcceptPaymentObservation(meterRegistry, stageMetricsEnabled);
    observation.transaction();
    return observation.measure(
        "processing",
        () -> {
          if (message == null
              || !validator.validate(message).isEmpty()
              || !"booking.accept-payment.v1".equals(message.messageType())
              || !message.aggregateId().equals(message.data().orderId())
              || !message.aggregateVersion().equals(message.data().sourceOrderVersion()))
            throw new BusinessException(ErrorCode.INVALID_MESSAGE);
          String payloadHash =
              observation.measure("payload_hash", () -> calculateAcceptPaymentHash(message));
          if (stageMetricsEnabled)
            observation.measure(
                "connection_acquire",
                () ->
                    entityManager
                        .unwrap(org.hibernate.Session.class)
                        .doWork(connection -> connection.getMetaData()));
          observation.measure(
              "transaction_setup",
              () -> orderRepository.configureTransactionLockTimeout(reservationLockTimeout));
          var storedSnapshot =
              observation.measure(
                  "metadata_lock",
                  () ->
                      eventSalesMetadataRepository
                          .findForProcessingByOrderId(message.data().orderId())
                          .orElseThrow(() -> new BusinessException(ErrorCode.CONFIG_NOT_READY)));
          UUID eventId = storedSnapshot.getEventId();
          var lockedOrder =
              observation.measure(
                  "order_lock",
                  () ->
                      orderRepository
                          .findLockedById(message.data().orderId())
                          .orElseThrow(() -> new BusinessException(ErrorCode.CONFIG_NOT_READY)));
          var receiptId = new InboxMessageId();
          receiptId.setConsumerName("booking.accept-payment");
          receiptId.setMessageId(message.messageId());
          // Message khác có thể đã commit trong lúc chờ khóa order.
          var receipt =
              observation.measure("inbox_lookup", () -> inboxMessageRepository.findById(receiptId));
          if (receipt.isPresent()) {
            if (!payloadHash.equals(receipt.get().getPayloadHash()))
              throw new BusinessException(ErrorCode.MESSAGE_ID_CONFLICT);
            if (receipt.get().getResponsePayload() == null)
              throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
            var replayed =
                objectMapper.treeToValue(receipt.get().getResponsePayload(), PaymentDecision.class);
            if (!validator.validate(replayed).isEmpty()
                || !lockedOrder.getId().equals(replayed.orderId())
                || !message.data().chargeId().equals(replayed.chargeId()))
              throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
            return replayed;
          }
          observation.measure(
              "snapshot_validation", () -> validatePaymentSnapshot(lockedOrder, message.data()));
          OrderState previousState = lockedOrder.getLifecycleState();
          PaymentDecision decision;
          if (lockedOrder.getAcceptedChargeId() != null) {
            // Charge đã nhận phải được phân xử trước deadline, không đổi ACCEPTED thành LATE.
            if (lockedOrder.getAcceptedAt() == null)
              throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
            boolean sameCharge =
                lockedOrder.getAcceptedChargeId().equals(message.data().chargeId());
            decision =
                new PaymentDecision(
                    lockedOrder.getId(),
                    message.data().chargeId(),
                    sameCharge
                        ? lockedOrder.getAcceptedAt()
                        : orderRepository.currentDatabaseTime(),
                    sameCharge
                        ? PaymentDecision.Outcome.ACCEPTED
                        : PaymentDecision.Outcome.DUPLICATE,
                    lockedOrder.getAcceptedChargeId());
          } else {
            // Order is already locked and managed; only hydrate its items, not the full order/JSON
            // again.
            observation.measure(
                "load_items", () -> org.hibernate.Hibernate.initialize(lockedOrder.getItems()));
            var storedReservation =
                observation.measure(
                    "load_reservation",
                    () ->
                        reservationRepository
                            .findWithAllocationsByOrderId(lockedOrder.getId())
                            .orElseThrow(
                                () -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT)));
            decision =
                settlePendingPayment(
                    lockedOrder, storedReservation, storedSnapshot, message.data(), observation);
          }
          observation.measure(
              "persist_decision", () -> persistPaymentDecision(message, payloadHash, decision));
          if (previousState != lockedOrder.getLifecycleState())
            applicationEventPublisher.publishEvent(
                new BuyerOrdersChangedEvent(lockedOrder.getBuyerSubject()));
          return decision;
        });
  }

  private String calculateAcceptPaymentHash(Envelope<AcceptPayment> message) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(objectMapper.writeValueAsBytes(message)));
    } catch (NoSuchAlgorithmException exception) {
      throw new BusinessException(ErrorCode.INTERNAL_ERROR, exception);
    }
  }

  private void validatePaymentSnapshot(Order lockedOrder, AcceptPayment requestedPayment) {
    var frozen = lockedOrder.getFrozenPurchaseSnapshot();
    if (frozen == null
        || !validator.validate(frozen).isEmpty()
        || lockedOrder.getPaymentFrozenAt() == null
        || !lockedOrder.getId().equals(frozen.orderId())
        || !lockedOrder.getEventId().equals(frozen.eventId())
        || !lockedOrder.getBuyerSubject().equals(frozen.buyerSubject())
        || !lockedOrder.getExpiresAt().equals(frozen.expiresAt())
        || !lockedOrder.getPaymentFrozenAt().equals(frozen.frozenAt())
        || !Objects.equals(
            lockedOrder.getPaymentSnapshotVersion(), Long.valueOf(frozen.sourceOrderVersion()))
        || !requestedPayment.sourceOrderVersion().equals(frozen.sourceOrderVersion())
        || requestedPayment.currency() != frozen.currency()
        || lockedOrder.getCurrency() != frozen.currency()
        || new BigDecimal(requestedPayment.amount()).signum() <= 0
        || new BigDecimal(requestedPayment.amount()).compareTo(lockedOrder.getTotal()) != 0
        || new BigDecimal(frozen.total()).compareTo(lockedOrder.getTotal()) != 0
        || new BigDecimal(frozen.subtotal()).compareTo(lockedOrder.getSubtotal()) != 0
        || new BigDecimal(frozen.discount()).compareTo(lockedOrder.getDiscount()) != 0)
      throw new BusinessException(ErrorCode.PAYMENT_SNAPSHOT_MISMATCH);
  }

  private PaymentDecision settlePendingPayment(
      Order lockedOrder,
      Reservation storedReservation,
      EventSalesMetadata storedSnapshot,
      AcceptPayment requestedPayment,
      AcceptPaymentObservation observation) {
    var allocations = storedReservation.getAllocations();
    observation.measure(
        "validate_reservation_items",
        () -> {
          if (!storedReservation.getEventId().equals(lockedOrder.getEventId())
              || !storedReservation.getBuyerSubject().equals(lockedOrder.getBuyerSubject())
              || !storedReservation.getExpiresAt().equals(lockedOrder.getExpiresAt())
              || storedReservation.getState() == ReservationState.COMMITTED
              || !List.of(OrderState.PENDING_PAYMENT, OrderState.EXPIRED, OrderState.CANCELLED)
                  .contains(lockedOrder.getLifecycleState()))
            throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
          if (lockedOrder.getItems().size()
                  != lockedOrder.getFrozenPurchaseSnapshot().items().size()
              || lockedOrder.getSalesMode() != lockedOrder.getFrozenPurchaseSnapshot().mode()
              || !Objects.equals(
                  lockedOrder.getSectorId(), lockedOrder.getFrozenPurchaseSnapshot().sectorId()))
            throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
          if (allocations.isEmpty()
              || allocations.stream()
                  .anyMatch(
                      a ->
                          !lockedOrder.getId().equals(a.getOrderId())
                              || !lockedOrder.getEventId().equals(a.getEventId())
                              || !lockedOrder.getId().equals(a.getOrderItem().getOrder().getId())
                              || a.getQuantity() == null
                              || a.getQuantity() <= 0
                              || a.getState() != storedReservation.getState()))
            throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
          var allocatedQuantityByItemId = new HashMap<UUID, Long>();
          for (var allocation : allocations)
            allocatedQuantityByItemId.merge(
                allocation.getOrderItem().getId(), (long) allocation.getQuantity(), Long::sum);
          var frozenItemById = new HashMap<UUID, PurchaseSnapshot.Item>();
          for (var frozenItem : lockedOrder.getFrozenPurchaseSnapshot().items())
            frozenItemById.putIfAbsent(frozenItem.orderItemId(), frozenItem);
          var storedItemIds = new HashSet<UUID>();
          for (var storedItem : lockedOrder.getItems()) {
            storedItemIds.add(storedItem.getId());
            long allocated = allocatedQuantityByItemId.getOrDefault(storedItem.getId(), 0L);
            var frozenItem = frozenItemById.get(storedItem.getId());
            if (frozenItem == null)
              throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
            if (allocated != storedItem.getQuantity()
                || allocated != frozenItem.quantity()
                || !storedItem.getTicketTypeId().equals(frozenItem.ticketTypeId())
                || !lockedOrder.getEventId().equals(storedItem.getEventId())
                || !Objects.equals(storedItem.getSectorId(), frozenItem.sectorId())
                || storedItem.getSelectionSnapshot() == null
                || storedItem.getSelectionSnapshot().seats() == null
                || !new HashSet<>(storedItem.getSelectionSnapshot().seats())
                    .equals(new HashSet<>(frozenItem.seats()))
                || storedItem.getUnitPrice().compareTo(new BigDecimal(frozenItem.unitPrice())) != 0
                || storedItem.getLineSubtotal().compareTo(new BigDecimal(frozenItem.lineSubtotal()))
                    != 0) throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
          }
          if (!storedItemIds.containsAll(allocatedQuantityByItemId.keySet()))
            throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
        });
    // Reservation cùng order đang được giữ dưới order lock; nạp voucher trước khóa inventory.
    var hasPromotion = lockedOrder.getFrozenPurchaseSnapshot().promotion() != null;
    var storedUsage =
        hasPromotion
            ? observation.measure(
                "load_promotion_usage",
                () ->
                    promotionUsageRepository
                        .findByReservationIdAndStateIn(
                            storedReservation.getId(),
                            List.of(
                                PromotionUsageState.HELD,
                                PromotionUsageState.USED,
                                PromotionUsageState.RELEASED))
                        .orElse(null))
            : null;
    if ((storedUsage == null) != (lockedOrder.getFrozenPurchaseSnapshot().promotion() == null))
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    if (storedUsage != null
        && (!storedUsage.getEventId().equals(lockedOrder.getEventId())
            || !storedUsage.getBuyerSubject().equals(lockedOrder.getBuyerSubject())
            || storedUsage.getDiscount().compareTo(lockedOrder.getDiscount()) != 0
            || storedUsage.getCurrency() != lockedOrder.getCurrency()
            || !storedUsage.getExpiresAt().equals(lockedOrder.getExpiresAt())
            || !lockedOrder
                .getFrozenPurchaseSnapshot()
                .promotion()
                .promotionId()
                .equals(storedUsage.getPromotion().getPromotionId())))
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    var limitId = new PurchaseLimitId();
    limitId.setEventId(lockedOrder.getEventId());
    limitId.setBuyerSubject(lockedOrder.getBuyerSubject());
    var lockedLimit =
        observation.measure(
            "purchase_limit_lock",
            () ->
                purchaseLimitRepository
                    .findLockedById(limitId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT)));
    SectorInventory lockedSector = null;
    List<SeatInventory> lockedSeats = List.of();
    List<TicketTypeInventoryBucket> lockedTypes = List.of();
    if (storedReservation.getState() == ReservationState.HELD) {
      if (lockedOrder.getSalesMode() == com.flashticket.booking_service.enums.SalesMode.QUANTITY) {
        if (allocations.stream().anyMatch(a -> a.getResourceKind() != ResourceKind.TICKET_TYPE))
          throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
        // QUANTITY cập nhật counter nguyên tử ở bước phân xử bên dưới.
      } else if (allocations.stream()
          .allMatch(a -> a.getResourceKind() == ResourceKind.STANDING_SECTOR)) {
        lockedSector =
            observation.measure(
                "inventory_lock",
                () ->
                    sectorInventoryRepository
                        .findLockedBySectorId(lockedOrder.getSectorId())
                        .orElseThrow(
                            () -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT)));
      } else if (allocations.stream().allMatch(a -> a.getResourceKind() == ResourceKind.SEAT)) {
        lockedSeats =
            observation.measure(
                "inventory_lock",
                () ->
                    seatInventoryRepository.findLockedBySeatIdInOrderBySeatIdAsc(
                        allocations.stream().map(ReservationAllocation::getSeatId).toList()));
      } else throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    }
    PromotionInventory lockedPromotion = null;
    if (storedUsage != null) {
      lockedPromotion =
          observation.measure(
              "promotion_lock",
              () ->
                  promotionInventoryRepository
                      .findLockedByPromotionId(storedUsage.getPromotion().getPromotionId())
                      .orElseThrow(
                          () -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT)));
    }
    if (storedUsage != null
        && !storedUsage.getPromotion().getPromotionId().equals(lockedPromotion.getPromotionId()))
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    if (storedReservation.getState() == ReservationState.HELD
        && lockedOrder.getSalesMode() == com.flashticket.booking_service.enums.SalesMode.QUANTITY)
      lockedTypes =
          observation.measure(
              "inventory_lock",
              () ->
                  quantityInventoryBucketService.lockReservationBuckets(
                      lockedOrder, storedReservation));
    // Đồng hồ phải đọc sau mọi bước có thể chờ khóa inventory/promotion.
    Instant decisionAt =
        observation.measure("decision_clock", () -> orderRepository.currentDatabaseTime());
    boolean cancelled =
        storedSnapshot.getEventStatus() == EventState.CANCELLED
            || lockedOrder.getLifecycleState() == OrderState.CANCELLED;
    boolean late =
        lockedOrder.getLifecycleState() == OrderState.EXPIRED
            || !decisionAt.isBefore(lockedOrder.getExpiresAt());
    boolean accepted = !cancelled && !late;
    if (accepted && storedReservation.getState() != ReservationState.HELD)
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    ReservationState targetState =
        accepted ? ReservationState.COMMITTED : ReservationState.RELEASED;
    final var decisionLimit = lockedLimit;
    final var decisionTypes = lockedTypes;
    final var decisionSector = lockedSector;
    final var decisionSeats = lockedSeats;
    final var decisionPromotion = lockedPromotion;
    observation.measure(
        "apply_changes",
        () -> {
          if (storedReservation.getState() == ReservationState.HELD) {
            updatePurchaseLimitForPaymentDecision(
                lockedOrder, storedReservation, decisionLimit, targetState);
            if (lockedOrder.getSalesMode()
                == com.flashticket.booking_service.enums.SalesMode.QUANTITY) {
              updateQuantityInventoryForPaymentDecision(
                  lockedOrder, storedReservation, decisionTypes, targetState);
            } else if (decisionSector != null)
              updateStandingInventoryForPaymentDecision(
                  lockedOrder, storedReservation, decisionSector, targetState);
            else
              updateSeatedInventoryForPaymentDecision(
                  lockedOrder, storedReservation, decisionSeats, targetState);
            updatePromotionUsageForPaymentDecision(
                lockedOrder, storedUsage, decisionPromotion, targetState);
            allocations.forEach(a -> a.setState(targetState));
            storedReservation.setState(targetState);
            reservationRepository.save(storedReservation);
          } else if (storedUsage != null && storedUsage.getState() != PromotionUsageState.RELEASED)
            throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
          if (accepted) {
            lockedOrder.setLifecycleState(OrderState.ISSUING);
            lockedOrder.setAcceptedChargeId(requestedPayment.chargeId());
            lockedOrder.setAcceptedAt(decisionAt);
          } else if (lockedOrder.getLifecycleState() == OrderState.PENDING_PAYMENT) {
            lockedOrder.setLifecycleState(cancelled ? OrderState.CANCELLED : OrderState.EXPIRED);
          }
          lockedOrder.setUpdatedAt(decisionAt);
          orderRepository.save(lockedOrder);
        });
    return new PaymentDecision(
        lockedOrder.getId(),
        requestedPayment.chargeId(),
        decisionAt,
        accepted
            ? PaymentDecision.Outcome.ACCEPTED
            : cancelled ? PaymentDecision.Outcome.CANCELLED : PaymentDecision.Outcome.LATE,
        accepted ? requestedPayment.chargeId() : null);
  }

  private void updateQuantityInventoryForPaymentDecision(
      Order lockedOrder,
      Reservation storedReservation,
      List<TicketTypeInventoryBucket> lockedBuckets,
      ReservationState targetState) {
    for (var bucket : lockedBuckets) {
      long quantity =
          storedReservation.getAllocations().stream()
              .filter(
                  a ->
                      a.getTicketTypeId().equals(bucket.getInventory().getTicketTypeId())
                          && (a.getInventoryBucket() == null
                              ? bucket.getBucketNo() == 0
                              : a.getInventoryBucket().getId().equals(bucket.getId())))
              .mapToLong(ReservationAllocation::getQuantity)
              .sum();
      if (quantity <= 0
          || !lockedOrder.getEventId().equals(bucket.getEventId())
          || bucket.getHeld() < quantity)
        throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
      bucket.setHeld(bucket.getHeld() - quantity);
      if (targetState == ReservationState.COMMITTED)
        bucket.setPurchased(Math.addExact(bucket.getPurchased(), quantity));
    }
    if (targetState == ReservationState.RELEASED)
      applicationEventPublisher.publishEvent(
          new AvailabilityChangedEvent(lockedOrder.getEventId()));
  }

  private void updateStandingInventoryForPaymentDecision(
      Order lockedOrder,
      Reservation storedReservation,
      SectorInventory lockedSector,
      ReservationState targetState) {
    if (!lockedOrder.getEventId().equals(lockedSector.getEventId())
        || lockedSector.getSectorType() != SectorType.STANDING
        || storedReservation.getAllocations().stream()
            .anyMatch(
                a ->
                    a.getResourceKind() != ResourceKind.STANDING_SECTOR
                        || !lockedSector.getSectorId().equals(a.getSectorId())))
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    long quantity =
        storedReservation.getAllocations().stream()
            .mapToLong(ReservationAllocation::getQuantity)
            .sum();
    if (lockedSector.getHeld() < quantity)
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    lockedSector.setHeld(lockedSector.getHeld() - quantity);
    if (targetState == ReservationState.COMMITTED)
      lockedSector.setPurchased(Math.addExact(lockedSector.getPurchased(), quantity));
    sectorInventoryRepository.save(lockedSector);
    // Listener chỉ vô hiệu hóa cache sau khi transaction bao ngoài commit thành công.
    applicationEventPublisher.publishEvent(new AvailabilityChangedEvent(lockedOrder.getEventId()));
  }

  private void updateSeatedInventoryForPaymentDecision(
      Order lockedOrder,
      Reservation storedReservation,
      List<SeatInventory> lockedSeats,
      ReservationState targetState) {
    var allocations = storedReservation.getAllocations();
    if (lockedSeats.size() != allocations.size())
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    for (var lockedSeat : lockedSeats) {
      var allocation =
          allocations.stream()
              .filter(a -> lockedSeat.getSeatId().equals(a.getSeatId()))
              .findFirst()
              .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT));
      if (allocation.getResourceKind() != ResourceKind.SEAT
          || allocation.getQuantity() != 1
          || lockedSeat.getState() != SeatState.HELD
          || !storedReservation.getId().equals(lockedSeat.getCurrentReservationId())
          || !lockedOrder.getEventId().equals(lockedSeat.getEventId())
          || !lockedOrder.getSectorId().equals(lockedSeat.getSectorId())
          || !allocation.getOrderItem().getTicketTypeId().equals(lockedSeat.getTicketTypeId())
          || allocation.getOrderItem().getSelectionSnapshot().seats().stream()
              .noneMatch(s -> s.seatId().equals(lockedSeat.getSeatId()))
          || lockedSeat.getReservationGeneration() <= 0)
        throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
      if (targetState == ReservationState.COMMITTED) {
        if (Boolean.TRUE.equals(lockedSeat.getIsHidden()))
          throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
        lockedSeat.setState(SeatState.PURCHASED);
      } else {
        lockedSeat.setState(
            Boolean.TRUE.equals(lockedSeat.getIsHidden())
                ? SeatState.UNAVAILABLE
                : SeatState.AVAILABLE);
        lockedSeat.setCurrentReservationId(null);
      }
    }
    seatInventoryRepository.saveAll(lockedSeats);
    // Listener chỉ vô hiệu hóa cache sau khi transaction bao ngoài commit thành công.
    applicationEventPublisher.publishEvent(new AvailabilityChangedEvent(lockedOrder.getEventId()));
  }

  private void updatePurchaseLimitForPaymentDecision(
      Order lockedOrder,
      Reservation storedReservation,
      PurchaseLimit lockedPurchaseLimit,
      ReservationState targetState) {
    int quantity =
        Math.toIntExact(
            storedReservation.getAllocations().stream()
                .mapToLong(ReservationAllocation::getQuantity)
                .sum());
    if (!lockedOrder.getEventId().equals(lockedPurchaseLimit.getId().getEventId())
        || !lockedOrder.getBuyerSubject().equals(lockedPurchaseLimit.getId().getBuyerSubject())
        || lockedPurchaseLimit.getHeld() < quantity)
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    lockedPurchaseLimit.setHeld(lockedPurchaseLimit.getHeld() - quantity);
    if (targetState == ReservationState.COMMITTED)
      lockedPurchaseLimit.setPurchased(Math.addExact(lockedPurchaseLimit.getPurchased(), quantity));
    purchaseLimitRepository.save(lockedPurchaseLimit);
  }

  private void updatePromotionUsageForPaymentDecision(
      Order lockedOrder,
      PromotionUsage storedUsage,
      PromotionInventory lockedPromotion,
      ReservationState targetState) {
    if (storedUsage == null) {
      if (lockedOrder.getDiscount().signum() != 0)
        throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
      return;
    }
    // Usage đã lấy theo reservation; helper dùng được cả trước khi order có frozen snapshot.
    if (!storedUsage.getPromotion().getPromotionId().equals(lockedPromotion.getPromotionId())
        || !lockedOrder.getEventId().equals(lockedPromotion.getEventId())
        || !storedUsage.getEventId().equals(lockedOrder.getEventId())
        || !storedUsage.getBuyerSubject().equals(lockedOrder.getBuyerSubject())
        || !storedUsage.getExpiresAt().equals(lockedOrder.getExpiresAt())
        || storedUsage.getDiscount().compareTo(lockedOrder.getDiscount()) != 0
        || storedUsage.getCurrency() != lockedOrder.getCurrency()
        || storedUsage.getGeneration() <= 0
        || storedUsage.getState() != PromotionUsageState.HELD
        || lockedPromotion.getHeld() < 1)
      throw new BusinessException(ErrorCode.RESERVATION_DATA_CONFLICT);
    lockedPromotion.setHeld(lockedPromotion.getHeld() - 1);
    if (targetState == ReservationState.COMMITTED) {
      lockedPromotion.setUsed(Math.addExact(lockedPromotion.getUsed(), 1));
      storedUsage.setState(PromotionUsageState.USED);
    } else storedUsage.setState(PromotionUsageState.RELEASED);
    promotionUsageRepository.save(storedUsage);
    promotionInventoryRepository.save(lockedPromotion);
  }

  private void persistPaymentDecision(
      Envelope<AcceptPayment> message, String payloadHash, PaymentDecision decision) {
    if (!validator.validate(decision).isEmpty())
      throw new BusinessException(ErrorCode.INVALID_MESSAGE);
    var id = new InboxMessageId();
    id.setConsumerName("booking.accept-payment");
    id.setMessageId(message.messageId());
    var receipt = new InboxMessage();
    receipt.setId(id);
    receipt.setPayloadHash(payloadHash);
    // Đây là mốc ghi inbox, không phân xử hạn vé; tránh query giờ DB làm flush thêm khi giữ khóa.
    receipt.setProcessedAt(Instant.now());
    receipt.setResponsePayload(objectMapper.valueToTree(decision));
    // Version null: ID gán trước vẫn INSERT; PK chặn receipt cạnh tranh khác order.
    inboxMessageRepository.save(receipt);
    UUID responseId =
        UUID.nameUUIDFromBytes(
            ("booking.payment-decision:" + message.messageId()).getBytes(StandardCharsets.UTF_8));
    var envelope =
        new Envelope<>(
            responseId,
            "booking.payment-decision.v1",
            1,
            decision.orderId(),
            message.data().sourceOrderVersion(),
            decision.decisionAt(),
            message.correlationId(),
            message.messageId(),
            message.traceparent(),
            decision);
    outboxMessageRepository.save(outboxMessageMapper.toEntity(envelope));
  }

  @Override
  @Transactional
  public PurchaseSnapshot preparePurchaseSnapshot(String buyerSubject, UUID orderId) {
    Timer.Sample totalSample = stageMetricsEnabled ? Timer.start(meterRegistry) : null;
    try {
      if (buyerSubject == null || buyerSubject.isBlank())
        throw new BusinessException(ErrorCode.UNAUTHENTICATED);
      if (orderId == null) throw new BusinessException(ErrorCode.INVALID_REQUEST);
      Timer.Sample setupSample = stageMetricsEnabled ? Timer.start(meterRegistry) : null;
      orderRepository.configureTransactionLockTimeout(reservationLockTimeout);
      if (setupSample != null)
        setupSample.stop(
            Timer.builder("purchase.stage.duration")
                .tag("service", "booking")
                .tag("stage", "transaction_setup")
                .tag("outcome", "complete")
                .register(meterRegistry));
      long metadataStarted = stageMetricsEnabled ? System.nanoTime() : 0;
      var storedSnapshot =
          eventSalesMetadataRepository
              .findForPurchaseByOrderIdAndBuyerSubject(orderId, buyerSubject)
              .orElse(null);
      if (storedSnapshot == null) {
        // Chỉ nhánh lỗi mới cần query riêng để giữ nguyên phân loại lỗi cũ.
        orderRepository
            .findEventIdByIdAndBuyerSubject(orderId, buyerSubject)
            .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
        throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
      }
      UUID eventId = storedSnapshot.getEventId();
      if (stageMetricsEnabled)
        Timer.builder("purchase.stage.duration")
            .tag("service", "booking")
            .tag("stage", "metadata")
            .tag("outcome", "success")
            .register(meterRegistry)
            .record(System.nanoTime() - metadataStarted, java.util.concurrent.TimeUnit.NANOSECONDS);
      long orderLockStarted = stageMetricsEnabled ? System.nanoTime() : 0;
      var lockedOrder =
          orderRepository
              .findLockedByIdAndBuyerSubject(orderId, buyerSubject)
              .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
      if (stageMetricsEnabled)
        Timer.builder("purchase.stage.duration")
            .tag("service", "booking")
            .tag("stage", "order_lock")
            .tag("outcome", "success")
            .register(meterRegistry)
            .record(
                System.nanoTime() - orderLockStarted, java.util.concurrent.TimeUnit.NANOSECONDS);
      long reservationStarted = stageMetricsEnabled ? System.nanoTime() : 0;
      var storedReservation =
          reservationRepository
              .findForPurchaseByOrderId(orderId)
              .orElseThrow(() -> new BusinessException(ErrorCode.CONFIG_NOT_READY));
      if (stageMetricsEnabled)
        Timer.builder("purchase.stage.duration")
            .tag("service", "booking")
            .tag("stage", "reservation")
            .tag("outcome", "success")
            .register(meterRegistry)
            .record(
                System.nanoTime() - reservationStarted, java.util.concurrent.TimeUnit.NANOSECONDS);
      var decisionAt = storedReservation.getDecisionAt();
      if (storedSnapshot.getEventStatus() == EventState.CANCELLED
          || lockedOrder.getLifecycleState() != OrderState.PENDING_PAYMENT
          || storedReservation.getState() != ReservationState.HELD)
        throw new BusinessException(ErrorCode.ORDER_NOT_PAYABLE);
      if (!decisionAt.isBefore(lockedOrder.getExpiresAt()))
        throw new BusinessException(ErrorCode.ORDER_EXPIRED);
      if (!eventId.equals(storedReservation.getEventId())
          || !buyerSubject.equals(storedReservation.getBuyerSubject())
          || !lockedOrder.getExpiresAt().equals(storedReservation.getExpiresAt()))
        throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
      // Cùng khóa với apply voucher: đọc lại sau khi chờ, không cố định tiền lần thứ hai.
      if (lockedOrder.getPaymentFrozenAt() != null) {
        var frozen = lockedOrder.getFrozenPurchaseSnapshot();
        if (frozen == null
            || !validator.validate(frozen).isEmpty()
            || !lockedOrder.getId().equals(frozen.orderId())
            || !eventId.equals(frozen.eventId())
            || !buyerSubject.equals(frozen.buyerSubject())
            || !Objects.equals(
                lockedOrder.getPaymentSnapshotVersion(), Long.valueOf(frozen.sourceOrderVersion()))
            || !lockedOrder.getPaymentFrozenAt().equals(frozen.frozenAt())
            || !lockedOrder.getExpiresAt().equals(frozen.expiresAt())
            || !lockedOrder.getTotal().toPlainString().equals(frozen.total())
            || !lockedOrder.getSubtotal().toPlainString().equals(frozen.subtotal())
            || !lockedOrder.getDiscount().toPlainString().equals(frozen.discount()))
          throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
        return frozen;
      }
      if (lockedOrder.getFrozenPurchaseSnapshot() != null
          || lockedOrder.getPaymentSnapshotVersion() != null)
        throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
      var storedUsage =
          storedReservation.getHasPromotionUsage()
              ? promotionUsageRepository
                  .findForPurchaseByReservationId(storedReservation.getId())
                  .orElse(null)
              : null;
      if (storedUsage != null
          && (storedUsage.getState() != PromotionUsageState.HELD
              || !eventId.equals(storedUsage.getEventId())
              || !buyerSubject.equals(storedUsage.getBuyerSubject())
              || !lockedOrder.getExpiresAt().equals(storedUsage.getExpiresAt())
              || storedUsage.getDiscount().compareTo(lockedOrder.getDiscount()) != 0
              || storedUsage.getCurrency() != lockedOrder.getCurrency()))
        throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
      Timer.Sample configurationSample = stageMetricsEnabled ? Timer.start(meterRegistry) : null;
      PurchaseEventDetails purchaseDetails;
      try {
        purchaseDetails =
            salesConfigurationCacheService.getPurchaseDetails(
                eventId, storedSnapshot.getSourceConfigVersion());
      } finally {
        if (configurationSample != null)
          configurationSample.stop(
              Timer.builder("purchase.stage.duration")
                  .tag("service", "booking")
                  .tag("stage", "configuration")
                  .tag("outcome", "complete")
                  .register(meterRegistry));
      }
      var frozen = buildPurchaseSnapshot(lockedOrder, purchaseDetails, storedUsage, decisionAt);
      if (!validator.validate(frozen).isEmpty())
        throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
      // Không so version order với config hiện tại để từ chối: tiền lấy từ OrderItem đã lưu.
      lockedOrder.setFrozenPurchaseSnapshot(frozen);
      lockedOrder.setPaymentFrozenAt(decisionAt);
      lockedOrder.setPaymentSnapshotVersion(1L);
      lockedOrder.setUpdatedAt(decisionAt);
      orderRepository.save(lockedOrder);
      applicationEventPublisher.publishEvent(
          new BuyerOrdersChangedEvent(lockedOrder.getBuyerSubject()));
      return frozen;
    } finally {
      if (totalSample != null)
        totalSample.stop(
            Timer.builder("purchase.stage.duration")
                .tag("service", "booking")
                .tag("stage", "freeze_body")
                .tag("outcome", "complete")
                .register(meterRegistry));
    }
  }

  private PurchaseSnapshot buildPurchaseSnapshot(
      Order lockedOrder,
      PurchaseEventDetails storedConfiguration,
      PromotionUsageRepository.PurchasePromotion storedPromotionUsage,
      Instant decisionAt) {
    if (storedConfiguration == null
        || !lockedOrder.getEventId().equals(storedConfiguration.getEventId())
        || lockedOrder.getSalesMode() != storedConfiguration.getMode())
      throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
    if (lockedOrder.getItems().isEmpty()
        || lockedOrder.getItems().stream()
            .anyMatch(
                storedItem ->
                    !lockedOrder.getEventId().equals(storedItem.getEventId())
                        || storedItem.getCurrency() != lockedOrder.getCurrency()
                        || storedItem.getSelectionSnapshot() == null
                        || storedItem.getSelectionSnapshot().seats() == null))
      throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
    if (storedPromotionUsage != null
        && (!lockedOrder.getEventId().equals(storedPromotionUsage.getPromotionEventId())
            || !storedPromotionUsage.getConfigurationPresent()))
      throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
    var items =
        lockedOrder.getItems().stream()
            .sorted(Comparator.comparing(OrderItem::getId))
            .map(
                item ->
                    new PurchaseSnapshot.Item(
                        item.getId(),
                        item.getTicketTypeId(),
                        item.getTicketTypeName(),
                        item.getQuantity(),
                        item.getUnitPrice().toPlainString(),
                        item.getLineSubtotal().toPlainString(),
                        item.getSectorId(),
                        item.getSelectionSnapshot().seats().stream()
                            .sorted(Comparator.comparing(SeatSelectionSnapshot::seatId))
                            .toList()))
            .toList();
    var promotion =
        storedPromotionUsage == null
            ? null
            : new PurchaseSnapshot.AppliedPromotionSnapshot(
                storedPromotionUsage.getPromotionId(),
                storedPromotionUsage.getCode(),
                storedPromotionUsage.getDiscount().toPlainString());
    return new PurchaseSnapshot(
        1,
        lockedOrder.getId(),
        lockedOrder.getEventId(),
        lockedOrder.getBuyerSubject(),
        lockedOrder.getCustomerEmail(),
        storedConfiguration.getSourceConfigVersion(),
        "1",
        decisionAt,
        lockedOrder.getExpiresAt(),
        lockedOrder.getCurrency(),
        storedConfiguration.getEventTitle(),
        storedConfiguration.getEventStartsAt(),
        storedConfiguration.getEventEndsAt(),
        storedConfiguration.getVenueName(),
        lockedOrder.getSalesMode(),
        lockedOrder.getSectorId(),
        lockedOrder.getSubtotal().toPlainString(),
        lockedOrder.getDiscount().toPlainString(),
        lockedOrder.getTotal().toPlainString(),
        promotion,
        items);
  }

  @Override
  @Transactional
  @Retryable(
      includes = {
        DataIntegrityViolationException.class,
        ObjectOptimisticLockingFailureException.class
      },
      maxRetries = 1,
      delay = 0)
  public OrderView createOrder(
      String buyerSubject, UUID idempotencyKey, CreateOrderRequest request) {
    Timer.Sample totalSample = stageMetricsEnabled ? Timer.start(meterRegistry) : null;
    Timer.Sample afterInventorySample = null;
    try {
      if (buyerSubject == null || buyerSubject.isBlank())
        throw new BusinessException(ErrorCode.UNAUTHENTICATED);
      if (idempotencyKey == null
          || request == null
          || request.getEventId() == null
          || request.getSelection() == null) throw new BusinessException(ErrorCode.INVALID_REQUEST);
      if (reservationHoldDuration == null
          || reservationHoldDuration.isZero()
          || reservationHoldDuration.isNegative())
        throw new BusinessException(ErrorCode.INVALID_RESERVATION_DURATION);

      // Chỉ đặt timeout cho transaction này; commit/rollback sẽ trả lại cấu hình phiên.
      orderRepository.configureTransactionLockTimeout(reservationLockTimeout);

      String requestHash = calculateCreateOrderRequestHash(request);
      IdempotencyRequestId requestId = new IdempotencyRequestId();
      requestId.setActorSubject(buyerSubject);
      requestId.setOperation("CREATE_ORDER");
      requestId.setRequestKey(idempotencyKey);
      Optional<OrderView> replay = findReplayedOrder(requestId, requestHash);
      if (replay.isPresent()) return replay.get();

      // Nhiều đơn cùng đọc snapshot; consumer sửa cấu hình phải chờ transaction này.
      EventSalesMetadata snapshot =
          eventSalesMetadataRepository
              .findForBookingByEventId(request.getEventId())
              .orElseThrow(() -> new BusinessException(ErrorCode.CONFIG_NOT_READY));

      // Cold cache được nạp trước khi giữ WRITE lock buyer limit và inventory.
      CachedSalesConfiguration cachedConfiguration;
      try {
        cachedConfiguration =
            salesConfigurationCacheService.getConfiguration(
                request.getEventId(), snapshot.getSourceConfigVersion());
      } catch (BusinessException ex) {
        replay = findReplayedOrder(requestId, requestHash);
        if (replay.isPresent()) return replay.get();
        throw ex;
      }

      PurchaseLimitId limitId = new PurchaseLimitId();
      limitId.setEventId(request.getEventId());
      limitId.setBuyerSubject(buyerSubject);
      PurchaseLimit limit = purchaseLimitRepository.findLockedById(limitId).orElse(null);
      if (limit == null) {
        limit = new PurchaseLimit();
        limit.setId(limitId);
        limit.setConfiguredLimit(snapshot.getPurchaseLimit());
        limit.setSourceConfigVersion(snapshot.getSourceConfigVersion());
        limit.setHeld(0);
        limit.setPurchased(0);
        // INSERT trước khóa inventory để PK phân xử hai đơn đầu của cùng buyer.
        // Trùng PK thì rollback và thử lại trong transaction mới.
        limit = purchaseLimitRepository.saveAndFlush(limit);
      }
      // Request cùng key có thể đã commit trong lúc chờ khóa buyer limit.
      replay = findReplayedOrder(requestId, requestHash);
      if (replay.isPresent()) return replay.get();

      Order order = new Order();
      order.setEventId(request.getEventId());
      order.setBuyerSubject(buyerSubject);
      order.setSalesMode(snapshot.getSalesMode());
      if (request.getSelection() instanceof OrderSelection.StandingSelection standing)
        order.setSectorId(standing.getSectorId());
      else if (request.getSelection() instanceof OrderSelection.SeatedSelection seated)
        order.setSectorId(seated.getSectorId());
      order.setCustomerEmail(request.getCustomerEmail());
      order.setCurrency(Currency.VND);
      order.setSourceConfigVersion(snapshot.getSourceConfigVersion());
      BusinessException preparationFailure = null;
      long preparedQuantity = 0;
      try {
        populateOrderItems(order, request, cachedConfiguration);
        preparedQuantity = order.getItems().stream().mapToLong(OrderItem::getQuantity).sum();
      } catch (BusinessException invalidPreparation) {
        // Replay và sale window vẫn được phân xử trước lỗi chuẩn bị items.
        preparationFailure = invalidPreparation;
      }

      OrderSelection selection = request.getSelection();
      Map<UUID, UUID> bucketIdByTicketTypeId = new HashMap<>();
      // Ghi order/items trước khóa inventory; lỗi phía sau vẫn rollback cùng transaction.
      if (preparationFailure == null) {
        Instant preparedAt = orderRepository.currentDatabaseTime();
        if (snapshot.getEventStatus() != EventState.PUBLISHED
            || preparedAt.isBefore(snapshot.getSaleStartsAt())
            || !preparedAt.isBefore(snapshot.getSaleEndsAt()))
          throw new BusinessException(ErrorCode.EVENT_NOT_ON_SALE);
        order.setLifecycleState(OrderState.PENDING_PAYMENT);
        order.setCreatedAt(preparedAt);
        order.setUpdatedAt(preparedAt);
        order.setExpiresAt(preparedAt.plus(reservationHoldDuration));
        // QUANTITY flush order/items cùng buyer/receipt trước CAS bucket trong reserveQuantity.
        // Giữ INSERT ngoài đoạn khóa inventory; các mode khác vẫn flush ngay như cũ.
        order =
            selection instanceof OrderSelection.QuantitySelection
                ? orderRepository.save(order)
                : orderRepository.saveAndFlush(order);
        if (preparedQuantity > Integer.MAX_VALUE)
          throw new BusinessException(ErrorCode.INVALID_SELECTION);
        if ((long) limit.getHeld() + limit.getPurchased() + preparedQuantity
            > snapshot.getPurchaseLimit())
          throw new BusinessException(ErrorCode.PURCHASE_LIMIT_EXCEEDED);
        limit.setConfiguredLimit(snapshot.getPurchaseLimit());
        limit.setSourceConfigVersion(snapshot.getSourceConfigVersion());
        limit.setHeld(Math.toIntExact(limit.getHeld() + preparedQuantity));
        purchaseLimitRepository.save(limit);

        IdempotencyRequest receipt = new IdempotencyRequest();
        receipt.setId(requestId);
        receipt.setRequestHash(requestHash);
        receipt.setResourceId(order.getId());
        receipt.setResponseStatus(201);
        receipt.setCreatedAt(preparedAt);
        // INSERT receipt và cập nhật limit được flush trước inventory; lỗi sau rollback chung.
        idempotencyRequestRepository.save(receipt);
        applicationEventPublisher.publishEvent(
            new BuyerOrdersChangedEvent(order.getBuyerSubject()));
        if (selection instanceof OrderSelection.QuantitySelection)
          applicationEventPublisher.publishEvent(new AvailabilityChangedEvent(order.getEventId()));
      }
      SectorInventory standingSector = null;
      List<SeatInventory> seats = List.of();
      Timer.Sample inventorySample = stageMetricsEnabled ? Timer.start(meterRegistry) : null;
      try {
        if (selection instanceof OrderSelection.QuantitySelection) {
          if (preparationFailure == null) {
            for (var item :
                order.getItems().stream()
                    .sorted(Comparator.comparing(item -> item.getTicketTypeId().toString()))
                    .toList()) {
              bucketIdByTicketTypeId.put(
                  item.getTicketTypeId(),
                  quantityInventoryBucketService.reserveQuantity(
                      order.getEventId(),
                      item.getTicketTypeId(),
                      item.getQuantity(),
                      idempotencyKey));
            }
          }
        } else if (selection instanceof OrderSelection.StandingSelection standing) {
          standingSector =
              sectorInventoryRepository.findLockedBySectorId(standing.getSectorId()).orElse(null);
        } else if (selection instanceof OrderSelection.SeatedSelection seated) {
          seats = seatInventoryRepository.findLockedBySeatIdInOrderBySeatIdAsc(seated.getSeatIds());
        } else {
          throw new BusinessException(ErrorCode.INVALID_SELECTION);
        }

      } finally {
        if (inventorySample != null)
          inventorySample.stop(
              Timer.builder("purchase.stage.duration")
                  .tag("service", "booking")
                  .tag("stage", "inventory_update")
                  .tag("outcome", "complete")
                  .register(meterRegistry));
      }
      afterInventorySample = stageMetricsEnabled ? Timer.start(meterRegistry) : null;
      // Replay đã phân xử dưới khóa buyer limit; giữ khóa đó đến hết transaction.
      Instant decisionAt = orderRepository.currentDatabaseTime();
      if (snapshot.getEventStatus() != EventState.PUBLISHED
          || decisionAt.isBefore(snapshot.getSaleStartsAt())
          || !decisionAt.isBefore(snapshot.getSaleEndsAt()))
        throw new BusinessException(ErrorCode.EVENT_NOT_ON_SALE);

      if (preparationFailure != null) throw preparationFailure;
      order.setLifecycleState(OrderState.PENDING_PAYMENT);
      order.setCreatedAt(decisionAt);
      order.setUpdatedAt(decisionAt);
      order.setExpiresAt(decisionAt.plus(reservationHoldDuration));

      // FK reservation gồm expires_at: flush hạn mới trước INSERT reservation.
      order = orderRepository.saveAndFlush(order);
      Reservation reservation = new Reservation();
      reservation.setOrder(order);
      reservation.setEventId(order.getEventId());
      reservation.setBuyerSubject(buyerSubject);
      reservation.setState(ReservationState.HELD);
      reservation.setExpiresAt(order.getExpiresAt());
      reservation.setCreatedAt(decisionAt);
      reservation = reservationRepository.save(reservation);

      if (selection instanceof OrderSelection.QuantitySelection)
        reserveQuantityTickets(order, reservation, bucketIdByTicketTypeId);
      else if (selection instanceof OrderSelection.StandingSelection selected)
        reserveStandingTickets(order, reservation, selected, standingSector);
      else if (selection instanceof OrderSelection.SeatedSelection selected)
        reserveSeatedTickets(order, reservation, selected, seats);

      return orderViewAssembler.toView(order);
    } finally {
      if (afterInventorySample != null)
        afterInventorySample.stop(
            Timer.builder("purchase.stage.duration")
                .tag("service", "booking")
                .tag("stage", "after_inventory")
                .tag("outcome", "complete")
                .register(meterRegistry));
      if (totalSample != null)
        totalSample.stop(
            Timer.builder("purchase.stage.duration")
                .tag("service", "booking")
                .tag("stage", "create_body")
                .tag("outcome", "complete")
                .register(meterRegistry));
    }
  }

  private String calculateCreateOrderRequestHash(CreateOrderRequest request) {
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256").digest(objectMapper.writeValueAsBytes(request));
      return HexFormat.of().formatHex(hash);
    } catch (NoSuchAlgorithmException exception) {
      throw new BusinessException(ErrorCode.INTERNAL_ERROR, exception);
    }
  }

  private Optional<OrderView> findReplayedOrder(
      IdempotencyRequestId requestId, String requestHash) {
    Optional<IdempotencyRequest> receipt = idempotencyRequestRepository.findById(requestId);
    if (receipt.isEmpty()) return Optional.empty();
    if (!requestHash.equals(receipt.get().getRequestHash()))
      throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT);
    Order order =
        orderRepository
            .findById(receipt.get().getResourceId())
            .orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_ERROR));
    if (!requestId.getActorSubject().equals(order.getBuyerSubject()))
      throw new BusinessException(ErrorCode.INTERNAL_ERROR);
    return Optional.of(orderViewAssembler.toView(order));
  }

  private void populateOrderItems(
      Order order, CreateOrderRequest request, CachedSalesConfiguration cachedConfiguration) {
    var configuration = cachedConfiguration.getConfiguration();
    OrderSelection selection = request.getSelection();
    if (configuration == null || !configuration.eventId().equals(order.getEventId()))
      throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
    if (!configuration.mode().name().equals(selection.getMode()))
      throw new BusinessException(ErrorCode.INVALID_SELECTION);

    var types = cachedConfiguration.getTicketTypesById();
    Map<UUID, Integer> quantities = new TreeMap<>();
    Map<UUID, List<SeatSelectionSnapshot>> selectedSeats = new HashMap<>();

    if (selection instanceof OrderSelection.QuantitySelection quantity) {
      for (var item : quantity.getItems()) {
        var type = types.get(item.getTicketTypeId());
        if (type == null
            || type.sectorId() != null
            || item.getQuantity() <= 0
            || quantities.put(item.getTicketTypeId(), item.getQuantity()) != null)
          throw new BusinessException(ErrorCode.INVALID_SELECTION);
      }
    } else if (selection instanceof OrderSelection.StandingSelection standing) {
      var sector = cachedConfiguration.getSectorsById().get(standing.getSectorId());
      if (sector == null || sector.kind() != SectorType.STANDING)
        throw new BusinessException(ErrorCode.INVALID_SELECTION);
      for (var item : standing.getItems()) {
        var type = types.get(item.getTicketTypeId());
        if (type == null
            || !standing.getSectorId().equals(type.sectorId())
            || item.getQuantity() <= 0
            || quantities.put(item.getTicketTypeId(), item.getQuantity()) != null)
          throw new BusinessException(ErrorCode.INVALID_SELECTION);
      }
    } else if (selection instanceof OrderSelection.SeatedSelection seated) {
      var sector = cachedConfiguration.getSectorsById().get(seated.getSectorId());
      if (sector == null || sector.kind() != SectorType.SEATED)
        throw new BusinessException(ErrorCode.INVALID_SELECTION);
      var seats = cachedConfiguration.getSeatsById();
      Set<UUID> seen = new HashSet<>();
      for (UUID seatId : seated.getSeatIds()) {
        var seat = seats.get(seatId);
        if (!seen.add(seatId) || seat == null || !seated.getSectorId().equals(seat.sectorId()))
          throw new BusinessException(ErrorCode.INVALID_SELECTION);
        var type = types.get(seat.ticketTypeId());
        if (type == null || !seated.getSectorId().equals(type.sectorId()))
          throw new BusinessException(ErrorCode.INVALID_SELECTION);
        if (seat.isHidden()) throw new BusinessException(ErrorCode.SEAT_UNAVAILABLE);
        quantities.merge(seat.ticketTypeId(), 1, Integer::sum);
        selectedSeats
            .computeIfAbsent(seat.ticketTypeId(), ignored -> new ArrayList<>())
            .add(
                new SeatSelectionSnapshot(
                    seat.seatId(), seat.seatLabel(), seat.rowName(), seat.seatNumber()));
      }
    }

    if (quantities.isEmpty()) throw new BusinessException(ErrorCode.INVALID_SELECTION);
    BigDecimal subtotal = BigDecimal.ZERO;
    for (var entry : quantities.entrySet()) {
      var type = types.get(entry.getKey());
      if (type.currency() != Currency.VND) throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
      BigDecimal unitPrice = new BigDecimal(type.unitPrice());
      BigDecimal lineSubtotal = unitPrice.multiply(BigDecimal.valueOf(entry.getValue()));
      subtotal = subtotal.add(lineSubtotal);
      if (lineSubtotal.precision() > 19 || subtotal.precision() > 19)
        throw new BusinessException(ErrorCode.ORDER_AMOUNT_EXCEEDED);
      OrderItem item = new OrderItem();
      item.setEventId(order.getEventId());
      item.setTicketTypeId(type.ticketTypeId());
      item.setSectorId(order.getSectorId());
      item.setSalesMode(order.getSalesMode());
      item.setTicketTypeName(type.name());
      item.setQuantity(entry.getValue());
      item.setUnitPrice(unitPrice);
      item.setLineSubtotal(lineSubtotal);
      item.setCurrency(Currency.VND);
      item.setSelectionSnapshot(
          new SelectionSnapshot(1, selectedSeats.getOrDefault(type.ticketTypeId(), List.of())));
      order.addItem(item);
    }
    if (subtotal.signum() <= 0) throw new BusinessException(ErrorCode.NON_POSITIVE_TOTAL);
    order.setSubtotal(subtotal);
    order.setDiscount(BigDecimal.ZERO);
    order.setTotal(subtotal);
  }

  private void reserveQuantityTickets(
      Order order, Reservation reservation, Map<UUID, UUID> bucketIdByTicketTypeId) {
    for (OrderItem item : order.getItems())
      addReservationAllocation(
          reservation,
          item,
          ResourceKind.TICKET_TYPE,
          item.getTicketTypeId(),
          item.getQuantity(),
          ticketTypeInventoryBucketRepository.getReferenceById(
              bucketIdByTicketTypeId.get(item.getTicketTypeId())));
    // Event cache đã đăng ký trong createOrder; listener tạo job trước commit cùng transaction.
  }

  private void reserveStandingTickets(
      Order order,
      Reservation reservation,
      OrderSelection.StandingSelection selection,
      SectorInventory lockedSector) {
    if (lockedSector == null) throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
    if (!order.getEventId().equals(lockedSector.getEventId())
        || !selection.getSectorId().equals(lockedSector.getSectorId())
        || lockedSector.getSectorType() != SectorType.STANDING)
      throw new BusinessException(ErrorCode.INVALID_SELECTION);
    long quantity = order.getItems().stream().mapToLong(OrderItem::getQuantity).sum();
    // Mọi loại vé đứng cùng sector dùng một pool; chỉ tăng held một lần.
    if (lockedSector.getHeld()
        > lockedSector.getConfiguredCapacity() - lockedSector.getPurchased() - quantity)
      throw new BusinessException(ErrorCode.INSUFFICIENT_QUANTITY);
    lockedSector.setHeld(lockedSector.getHeld() + quantity);
    for (OrderItem item : order.getItems())
      addReservationAllocation(
          reservation,
          item,
          ResourceKind.STANDING_SECTOR,
          lockedSector.getSectorId(),
          item.getQuantity(),
          null);
    sectorInventoryRepository.save(lockedSector);
    // Listener chỉ vô hiệu hóa cache sau khi transaction bao ngoài commit thành công.
    applicationEventPublisher.publishEvent(new AvailabilityChangedEvent(order.getEventId()));
  }

  private void reserveSeatedTickets(
      Order order,
      Reservation reservation,
      OrderSelection.SeatedSelection selection,
      List<SeatInventory> lockedSeats) {
    if (lockedSeats.size() != selection.getSeatIds().size())
      throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
    for (SeatInventory seat : lockedSeats) {
      if (!order.getEventId().equals(seat.getEventId())
          || !selection.getSectorId().equals(seat.getSectorId())
          || seat.getSectorType() != SectorType.SEATED)
        throw new BusinessException(ErrorCode.INVALID_SELECTION);
      if (Boolean.TRUE.equals(seat.getIsHidden())
          || seat.getState() != SeatState.AVAILABLE
          || seat.getCurrentReservationId() != null)
        throw new BusinessException(ErrorCode.SEAT_UNAVAILABLE);
      OrderItem item =
          order.getItems().stream()
              .filter(
                  candidate ->
                      candidate.getTicketTypeId().equals(seat.getTicketTypeId())
                          && candidate.getSelectionSnapshot().seats().stream()
                              .anyMatch(selected -> selected.seatId().equals(seat.getSeatId())))
              .findFirst()
              .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_SELECTION));

      // Đánh dấu đúng reservation đang giữ ghế và tăng generation cho lần giữ mới.
      seat.setState(SeatState.HELD);
      seat.setCurrentReservationId(reservation.getId());
      seat.setReservationGeneration(Math.addExact(seat.getReservationGeneration(), 1));
      OrderItemSeatId assignmentId = new OrderItemSeatId();
      assignmentId.setOrderItemId(item.getId());
      assignmentId.setSeatId(seat.getSeatId());
      OrderItemSeat assignment = new OrderItemSeat();
      assignment.setId(assignmentId);
      assignment.setOrderId(order.getId());
      assignment.setEventId(order.getEventId());
      assignment.setSectorId(seat.getSectorId());
      item.addSeatAssignment(assignment);
      addReservationAllocation(reservation, item, ResourceKind.SEAT, seat.getSeatId(), 1, null);
    }
    seatInventoryRepository.saveAll(lockedSeats);
    // Listener chỉ vô hiệu hóa cache sau khi transaction bao ngoài commit thành công.
    applicationEventPublisher.publishEvent(new AvailabilityChangedEvent(order.getEventId()));
  }

  private void addReservationAllocation(
      Reservation reservation,
      OrderItem item,
      ResourceKind resourceKind,
      UUID resourceId,
      int quantity,
      TicketTypeInventoryBucket inventoryBucket) {
    ReservationAllocation allocation = new ReservationAllocation();
    allocation.setOrderId(reservation.getOrder().getId());
    allocation.setOrderItem(item);
    allocation.setEventId(reservation.getEventId());
    allocation.setResourceKind(resourceKind);
    allocation.setQuantity(quantity);
    allocation.setState(ReservationState.HELD);
    allocation.setInventoryBucket(inventoryBucket);
    switch (resourceKind) {
      case TICKET_TYPE -> allocation.setTicketTypeId(resourceId);
      case STANDING_SECTOR -> allocation.setSectorId(resourceId);
      case SEAT -> allocation.setSeatId(resourceId);
    }
    reservation.addAllocation(allocation);
  }
}
