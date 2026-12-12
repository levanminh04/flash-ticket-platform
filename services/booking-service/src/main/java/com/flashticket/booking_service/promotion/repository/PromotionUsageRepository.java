package com.flashticket.booking_service.promotion.repository;

import com.flashticket.booking_service.entity.PromotionUsage;
import com.flashticket.booking_service.enums.Currency;
import com.flashticket.booking_service.enums.PromotionUsageState;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PromotionUsageRepository extends JpaRepository<PromotionUsage, UUID> {
  Optional<PromotionUsage> findByReservationIdAndStateIn(
      UUID reservationId, Collection<PromotionUsageState> states);

  @Query(
      value =
          """
          select u.event_id as "eventId", u.buyer_subject as "buyerSubject", u.state as "state",
                 u.expires_at as "expiresAt", u.discount as "discount", u.currency as "currency",
                 p.promotion_id as "promotionId", p.event_id as "promotionEventId",
                 p.configuration_snapshot -> 'configuration' ->> 'code' as "code",
                 coalesce(jsonb_typeof(p.configuration_snapshot -> 'configuration') = 'object', false)
                   as "configurationPresent"
          from booking_schema.tbl_promotion_usages u
          left join booking_schema.tbl_promotion_inventory p on p.promotion_id = u.promotion_id
          where u.reservation_id = :reservationId and u.state in ('HELD', 'USED')
          """,
      nativeQuery = true)
  Optional<PurchasePromotion> findForPurchaseByReservationId(
      @Param("reservationId") UUID reservationId);

  interface PurchasePromotion {
    UUID getEventId();

    String getBuyerSubject();

    PromotionUsageState getState();

    Instant getExpiresAt();

    BigDecimal getDiscount();

    Currency getCurrency();

    UUID getPromotionId();

    UUID getPromotionEventId();

    String getCode();

    boolean getConfigurationPresent();
  }

  boolean existsByPromotionPromotionIdAndBuyerSubjectAndStateIn(
      UUID promotionId, String buyerSubject, Collection<PromotionUsageState> states);
}
