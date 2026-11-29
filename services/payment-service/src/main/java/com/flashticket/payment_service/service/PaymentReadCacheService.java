package com.flashticket.payment_service.service;

import com.flashticket.payment_service.dto.response.*;
import com.flashticket.payment_service.entity.enums.RefundState;
import com.flashticket.payment_service.event.*;
import com.flashticket.payment_service.redis.service.RedisService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentReadCacheService {
  private final PaymentService paymentService;
  private final RefundService refundService;
  private final FinanceService financeService;
  private final RedisService redisService;
  private final JsonMapper jsonMapper;

  @Value("${payment.read-cache.key-prefix:flash-ticket:dev:payment:client-read:v1:}")
  private String keyPrefix;

  @Value("${payment.read-cache.payment-status-ttl:PT2S}")
  private Duration paymentStatusTtl;

  @Value("${payment.read-cache.refund-list-ttl:PT10S}")
  private Duration refundListTtl;

  @Value("${payment.read-cache.refund-progress-ttl:PT5S}")
  private Duration refundProgressTtl;

  @Value("${payment.read-cache.reconciliation-ttl:PT30S}")
  private Duration reconciliationTtl;

  public PaymentView getPayment(UUID orderId, UUID requestId, String buyerSubject) {
    if (paymentStatusTtl.isZero()
        || paymentStatusTtl.isNegative()
        || requestId != null
        || buyerSubject == null
        || buyerSubject.isBlank()) {
      return paymentService.getPayment(orderId, requestId, buyerSubject);
    }
    String dataKey = null;
    try {
      var generationKey = keyPrefix + "order:" + orderId + ":generation";
      var generation = redisService.get(generationKey);
      if (generation == null) {
        redisService.setIfAbsent(generationKey, UUID.randomUUID().toString());
        generation = redisService.get(generationKey);
      }
      if (generation != null) {
        var buyerKey =
            Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(buyerSubject.getBytes(StandardCharsets.UTF_8));
        dataKey = keyPrefix + "order:" + orderId + ":data:" + generation + ":buyer:" + buyerKey;
        var json = redisService.get(dataKey);
        if (json != null) {
          try {
            var cached = jsonMapper.readValue(json, PaymentView.class);
            if (cached != null) return cached;
          } catch (JacksonException ex) {
            log.warn("Payment status cache JSON invalid: {}", ex.getClass().getSimpleName());
          }
          redisService.clear(dataKey);
        }
      }
    } catch (DataAccessException ex) {
      dataKey = null;
      log.warn("Payment status cache read unavailable: {}", ex.getClass().getSimpleName());
    }
    // Guard buyer và transaction DB phải nằm ngoài catch cache.
    var response = paymentService.getPayment(orderId, null, buyerSubject);
    if (dataKey != null) {
      try {
        // Giữ generation đã đọc trước DB; reader cũ không ghi vào generation mới.
        redisService.set(dataKey, jsonMapper.writeValueAsString(response), paymentStatusTtl);
      } catch (DataAccessException | JacksonException ex) {
        log.warn("Payment status cache write unavailable: {}", ex.getClass().getSimpleName());
      }
    }
    return response;
  }

  public PageResponse<RefundAdminView> getRefunds(RefundState state, int page, int size) {
    if (refundListTtl.isZero()
        || refundListTtl.isNegative()
        || state == null
        || page < 0
        || size < 1
        || size > 100) {
      return refundService.getRefunds(state, page, size);
    }
    String dataKey = null;
    try {
      var generationKey = keyPrefix + "refunds:generation";
      var generation = redisService.get(generationKey);
      if (generation == null) {
        redisService.setIfAbsent(generationKey, UUID.randomUUID().toString());
        generation = redisService.get(generationKey);
      }
      if (generation != null) {
        dataKey =
            keyPrefix
                + "refunds:data:"
                + generation
                + ":state:"
                + state
                + ":page:"
                + page
                + ":size:"
                + size;
        var json = redisService.get(dataKey);
        if (json != null) {
          try {
            var pageType =
                jsonMapper
                    .getTypeFactory()
                    .constructParametricType(PageResponse.class, RefundAdminView.class);
            PageResponse<RefundAdminView> cached = jsonMapper.readValue(json, pageType);
            if (cached != null) return cached;
          } catch (JacksonException ex) {
            log.warn("Refund list cache JSON invalid: {}", ex.getClass().getSimpleName());
          }
          redisService.clear(dataKey);
        }
      }
    } catch (DataAccessException ex) {
      dataKey = null;
      log.warn("Refund list cache read unavailable: {}", ex.getClass().getSimpleName());
    }
    var response = refundService.getRefunds(state, page, size);
    if (dataKey != null) {
      try {
        redisService.set(dataKey, jsonMapper.writeValueAsString(response), refundListTtl);
      } catch (DataAccessException | JacksonException ex) {
        log.warn("Refund list cache write unavailable: {}", ex.getClass().getSimpleName());
      }
    }
    return response;
  }

  public EventRefundProgressView getEventRefundProgress(UUID eventId) {
    if (refundProgressTtl.isZero() || refundProgressTtl.isNegative()) {
      return refundService.getEventRefundProgress(eventId);
    }
    String dataKey = null;
    try {
      var generationKey = keyPrefix + "event:" + eventId + ":refund-progress:generation";
      var generation = redisService.get(generationKey);
      if (generation == null) {
        redisService.setIfAbsent(generationKey, UUID.randomUUID().toString());
        generation = redisService.get(generationKey);
      }
      if (generation != null) {
        dataKey = keyPrefix + "event:" + eventId + ":refund-progress:data:" + generation;
        var json = redisService.get(dataKey);
        if (json != null) {
          try {
            var cached = jsonMapper.readValue(json, EventRefundProgressView.class);
            if (cached != null) return cached;
          } catch (JacksonException ex) {
            log.warn("Refund progress cache JSON invalid: {}", ex.getClass().getSimpleName());
          }
          redisService.clear(dataKey);
        }
      }
    } catch (DataAccessException ex) {
      dataKey = null;
      log.warn("Refund progress cache read unavailable: {}", ex.getClass().getSimpleName());
    }
    var response = refundService.getEventRefundProgress(eventId);
    if (dataKey != null) {
      try {
        redisService.set(dataKey, jsonMapper.writeValueAsString(response), refundProgressTtl);
      } catch (DataAccessException | JacksonException ex) {
        log.warn("Refund progress cache write unavailable: {}", ex.getClass().getSimpleName());
      }
    }
    return response;
  }

  public EventReconciliationView getReconciliation(
      UUID eventId, String actorSubject, boolean admin) {
    if (reconciliationTtl.isZero()
        || reconciliationTtl.isNegative()
        || actorSubject == null
        || actorSubject.isBlank()) {
      return financeService.getReconciliation(eventId, actorSubject, admin);
    }
    String dataKey = null;
    EventReconciliationView cached = null;
    try {
      var generationKey = keyPrefix + "event:" + eventId + ":reconciliation:generation";
      var generation = redisService.get(generationKey);
      if (generation == null) {
        redisService.setIfAbsent(generationKey, UUID.randomUUID().toString());
        generation = redisService.get(generationKey);
      }
      if (generation != null) {
        var actorKey =
            Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(actorSubject.getBytes(StandardCharsets.UTF_8));
        dataKey =
            keyPrefix
                + "event:"
                + eventId
                + ":reconciliation:data:"
                + generation
                + ":actor:"
                + actorKey
                + ":scope:"
                + (admin ? "ADMIN" : "ORGANIZER");
        var json = redisService.get(dataKey);
        if (json != null) {
          try {
            cached = jsonMapper.readValue(json, EventReconciliationView.class);
          } catch (JacksonException ex) {
            log.warn("Reconciliation cache JSON invalid: {}", ex.getClass().getSimpleName());
          }
          if (cached == null) redisService.clear(dataKey);
        }
      }
    } catch (DataAccessException ex) {
      dataKey = null;
      log.warn("Reconciliation cache read unavailable: {}", ex.getClass().getSimpleName());
    }
    if (cached != null) {
      // Owner có thể đổi bởi finance-configured; lỗi guard không được trả payload cũ.
      financeService.checkReconciliationAccess(eventId, actorSubject, admin);
      return cached;
    }
    var response = financeService.getReconciliation(eventId, actorSubject, admin);
    if (dataKey != null) {
      try {
        redisService.set(dataKey, jsonMapper.writeValueAsString(response), reconciliationTtl);
      } catch (DataAccessException | JacksonException ex) {
        log.warn("Reconciliation cache write unavailable: {}", ex.getClass().getSimpleName());
      }
    }
    return response;
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = false)
  public void invalidatePaymentCaches(PaymentChangedEvent event) {
    if (paymentStatusTtl.isPositive())
      invalidateGeneration(keyPrefix + "order:" + event.getOrderId() + ":generation");
    if (reconciliationTtl.isPositive())
      invalidateGeneration(
          keyPrefix + "event:" + event.getEventId() + ":reconciliation:generation");
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = false)
  public void invalidateRefundCaches(RefundChangedEvent event) {
    if (paymentStatusTtl.isPositive())
      invalidateGeneration(keyPrefix + "order:" + event.getOrderId() + ":generation");
    if (refundListTtl.isPositive()) invalidateGeneration(keyPrefix + "refunds:generation");
    if (refundProgressTtl.isPositive())
      invalidateGeneration(
          keyPrefix + "event:" + event.getEventId() + ":refund-progress:generation");
    if (reconciliationTtl.isPositive())
      invalidateGeneration(
          keyPrefix + "event:" + event.getEventId() + ":reconciliation:generation");
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = false)
  public void invalidateEventCaches(EventPaymentChangedEvent event) {
    if (refundProgressTtl.isPositive())
      invalidateGeneration(
          keyPrefix + "event:" + event.getEventId() + ":refund-progress:generation");
    if (reconciliationTtl.isPositive())
      invalidateGeneration(
          keyPrefix + "event:" + event.getEventId() + ":reconciliation:generation");
  }

  private void invalidateGeneration(String generationKey) {
    try {
      // Mỗi target bắt lỗi riêng: một key lỗi không bỏ các namespace còn lại sau commit.
      redisService.set(generationKey, UUID.randomUUID().toString());
    } catch (DataAccessException ex) {
      log.warn("Payment cache invalidation unavailable: {}", ex.getClass().getSimpleName());
    }
  }
}
