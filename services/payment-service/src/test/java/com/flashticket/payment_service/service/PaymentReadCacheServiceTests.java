package com.flashticket.payment_service.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.flashticket.payment_service.cache.CacheInvalidationOutbox;
import com.flashticket.payment_service.dto.response.*;
import com.flashticket.payment_service.entity.enums.*;
import com.flashticket.payment_service.event.*;
import com.flashticket.payment_service.exception.*;
import com.flashticket.payment_service.redis.service.RedisService;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
class PaymentReadCacheServiceTests {
  @Mock PaymentService paymentService;
  @Mock CacheInvalidationOutbox invalidations;
  @Mock RefundService refundService;
  @Mock FinanceService financeService;
  @Mock StringRedisTemplate stringRedisTemplate;
  @Mock ValueOperations<String, String> values;
  JsonMapper jsonMapper;
  RedisService redisService;
  PaymentReadCacheService cacheService;

  @BeforeEach
  void setUp() {
    jsonMapper = spy(JsonMapper.builder().build());
    redisService = new RedisService(stringRedisTemplate);
    cacheService =
        new PaymentReadCacheService(
            paymentService, refundService, financeService, redisService, jsonMapper, invalidations);
    ReflectionTestUtils.setField(cacheService, "keyPrefix", "test:");
    ReflectionTestUtils.setField(cacheService, "paymentStatusTtl", Duration.ofSeconds(2));
    ReflectionTestUtils.setField(cacheService, "refundListTtl", Duration.ofSeconds(10));
    ReflectionTestUtils.setField(cacheService, "refundProgressTtl", Duration.ofSeconds(5));
    ReflectionTestUtils.setField(cacheService, "reconciliationTtl", Duration.ofSeconds(30));
    // Chỉ giả lập I/O chuỗi; facade, serializer và wrapper Redis đều chạy thật.
    var stored = new HashMap<String, String>();
    lenient().when(stringRedisTemplate.opsForValue()).thenReturn(values);
    lenient()
        .when(values.get(anyString()))
        .thenAnswer(call -> stored.get(call.getArgument(0, String.class)));
    lenient()
        .when(values.setIfAbsent(anyString(), anyString()))
        .thenAnswer(call -> stored.putIfAbsent(call.getArgument(0), call.getArgument(1)) == null);
    lenient()
        .doAnswer(
            call -> {
              stored.put(call.getArgument(0), call.getArgument(1));
              return null;
            })
        .when(values)
        .set(anyString(), anyString());
    lenient()
        .doAnswer(
            call -> {
              stored.put(call.getArgument(0), call.getArgument(1));
              return null;
            })
        .when(values)
        .set(anyString(), anyString(), any(Duration.class));
    lenient()
        .when(stringRedisTemplate.delete(anyString()))
        .thenAnswer(call -> stored.remove(call.getArgument(0, String.class)) != null);
  }

  @Test
  void cachesFourReadResponsesWithoutChangingContracts() {
    var order = UUID.randomUUID();
    var event = UUID.randomUUID();
    var now = Instant.parse("2026-11-29T00:00:00Z");
    var attempt =
        new PaymentStart(
            order,
            UUID.randomUUID(),
            PaymentAttemptState.PENDING,
            "100000",
            "VND",
            "https://gateway.example.test/pay",
            now.plusSeconds(600));
    var payment =
        new PaymentView(
            order,
            UUID.randomUUID(),
            attempt,
            null,
            List.of(
                new RefundView(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "100000",
                    RefundState.FAILED,
                    RefundReason.EVENT_CANCELLED)));
    var refund =
        new RefundAdminView(
            UUID.randomUUID(),
            order,
            UUID.randomUUID(),
            "100000",
            "VND",
            RefundReason.EVENT_CANCELLED,
            RefundState.FAILED,
            now,
            null,
            null,
            null,
            now,
            now,
            "FAILED");
    var page = new PageResponse<>(List.of(refund), 0, 20, 1, 1);
    var progress =
        new EventRefundProgressView(event, UUID.randomUUID(), true, 1, 1, 0, 0, null, now);
    var ledger =
        new EventReconciliationView(
            event,
            "owner",
            "VND",
            "100000",
            "0",
            "7500",
            "92500",
            "0.075",
            1L,
            now.minusSeconds(1),
            false,
            0,
            0,
            true,
            null,
            null,
            null,
            null,
            null,
            now);
    when(paymentService.getPayment(order, null, "buyer")).thenReturn(payment);
    when(refundService.getRefunds(RefundState.FAILED, 0, 20)).thenReturn(page);
    when(refundService.getEventRefundProgress(event)).thenReturn(progress);
    when(financeService.getReconciliation(event, "owner", false)).thenReturn(ledger);
    assertThat(cacheService.getPayment(order, null, "buyer")).isEqualTo(payment);
    assertThat(cacheService.getPayment(order, null, "buyer")).isEqualTo(payment);
    assertThat(cacheService.getRefunds(RefundState.FAILED, 0, 20)).isEqualTo(page);
    assertThat(cacheService.getRefunds(RefundState.FAILED, 0, 20).items().getFirst())
        .isInstanceOf(RefundAdminView.class)
        .isEqualTo(refund);
    assertThat(cacheService.getEventRefundProgress(event)).isEqualTo(progress);
    assertThat(cacheService.getEventRefundProgress(event)).isEqualTo(progress);
    assertThat(cacheService.getReconciliation(event, "owner", false)).isEqualTo(ledger);
    assertThat(cacheService.getReconciliation(event, "owner", false)).isEqualTo(ledger);
    verify(paymentService).getPayment(order, null, "buyer");
    verify(refundService).getRefunds(RefundState.FAILED, 0, 20);
    verify(refundService).getEventRefundProgress(event);
    verify(financeService).getReconciliation(event, "owner", false);
  }

  @Test
  void isolatesBuyerAndActorCacheKeys() {
    var order = UUID.randomUUID();
    var event = UUID.randomUUID();
    when(paymentService.getPayment(order, null, "buyer"))
        .thenReturn(new PaymentView(order, null, null, null, List.of()));
    when(paymentService.getPayment(order, null, "other"))
        .thenThrow(new PaymentException(PaymentErrorCode.RESOURCE_NOT_FOUND));
    cacheService.getPayment(order, null, "buyer");
    assertThatThrownBy(() -> cacheService.getPayment(order, null, "other"))
        .isInstanceOf(PaymentException.class);
    var now = Instant.now();
    var ledger =
        new EventReconciliationView(
            event, "owner", "VND", "0", "0", "0", "0", "0.075", 1L, now, false, 0, 0, false, null,
            null, null, null, null, now);
    when(financeService.getReconciliation(event, "owner", false)).thenReturn(ledger);
    when(financeService.getReconciliation(event, "owner", true)).thenReturn(ledger);
    when(financeService.getReconciliation(event, "other", false))
        .thenThrow(new PaymentException(PaymentErrorCode.RESOURCE_NOT_FOUND));
    cacheService.getReconciliation(event, "owner", false);
    cacheService.getReconciliation(event, "owner", true);
    assertThatThrownBy(() -> cacheService.getReconciliation(event, "other", false))
        .isInstanceOf(PaymentException.class);
    for (var state : List.of(RefundState.FAILED, RefundState.PENDING)) {
      for (int page = 0; page < 2; page++) {
        for (int size : List.of(10, 20)) {
          when(refundService.getRefunds(state, page, size))
              .thenReturn(new PageResponse<>(List.of(), page, size, 0, 0));
          assertThat(cacheService.getRefunds(state, page, size).page()).isEqualTo(page);
          verify(refundService).getRefunds(state, page, size);
        }
      }
    }
  }

  @Test
  void checksReconciliationAccessOnEveryCacheHit() {
    var event = UUID.randomUUID();
    var now = Instant.now();
    var ledger =
        new EventReconciliationView(
            event, "owner", "VND", "0", "0", "0", "0", "0.075", 1L, now, false, 0, 0, false, null,
            null, null, null, null, now);
    when(financeService.getReconciliation(event, "owner", false)).thenReturn(ledger);
    cacheService.getReconciliation(event, "owner", false);
    verify(financeService, never()).checkReconciliationAccess(any(), any(), anyBoolean());
    assertThat(cacheService.getReconciliation(event, "owner", false)).isEqualTo(ledger);
    assertThat(cacheService.getReconciliation(event, "owner", false)).isEqualTo(ledger);
    verify(financeService, times(2)).checkReconciliationAccess(event, "owner", false);
    doThrow(new PaymentException(PaymentErrorCode.RESOURCE_NOT_FOUND))
        .when(financeService)
        .checkReconciliationAccess(event, "owner", false);
    assertThatThrownBy(() -> cacheService.getReconciliation(event, "owner", false))
        .isInstanceOf(PaymentException.class);
    doThrow(new DataAccessResourceFailureException("primary unavailable"))
        .when(financeService)
        .checkReconciliationAccess(event, "owner", false);
    assertThatThrownBy(() -> cacheService.getReconciliation(event, "owner", false))
        .isInstanceOf(DataAccessResourceFailureException.class);
    verify(financeService).getReconciliation(event, "owner", false);
  }

  @Test
  void bypassesCacheForRequestIdsAndInvalidInputs() {
    var order = UUID.randomUUID();
    var request = UUID.randomUUID();
    cacheService.getPayment(order, request, "buyer");
    cacheService.getPayment(order, null, " ");
    cacheService.getPayment(order, null, null);
    cacheService.getRefunds(null, 0, 20);
    cacheService.getRefunds(RefundState.FAILED, -1, 20);
    cacheService.getRefunds(RefundState.FAILED, 0, 0);
    cacheService.getRefunds(RefundState.FAILED, 0, 101);
    verifyNoInteractions(stringRedisTemplate);
    verify(paymentService).getPayment(order, request, "buyer");
    verify(refundService).getRefunds(RefundState.FAILED, 0, 101);
    when(refundService.getRefunds(RefundState.FAILED, 0, 100))
        .thenReturn(new PageResponse<>(List.of(), 0, 100, 0, 0));
    assertThat(cacheService.getRefunds(RefundState.FAILED, 0, 100).size()).isEqualTo(100);
    verify(values).set(anyString(), anyString(), eq(Duration.ofSeconds(10)));
  }

  @Test
  void usesFixedTtlsAndCachesEmptyRefundPages() {
    var order = UUID.randomUUID();
    var event = UUID.randomUUID();
    var now = Instant.now();
    when(paymentService.getPayment(order, null, "buyer"))
        .thenReturn(new PaymentView(order, null, null, null, List.of()));
    when(refundService.getRefunds(RefundState.FAILED, 0, 20))
        .thenReturn(new PageResponse<>(List.of(), 0, 20, 0, 0));
    when(refundService.getEventRefundProgress(event))
        .thenReturn(
            new EventRefundProgressView(event, UUID.randomUUID(), false, 0, 0, 0, 0, null, now));
    when(financeService.getReconciliation(event, "owner", false))
        .thenReturn(
            new EventReconciliationView(
                event, "owner", "VND", "0", "0", "0", "0", "0.075", 1L, now, false, 0, 0, false,
                null, null, null, null, null, now));
    for (int i = 0; i < 2; i++) {
      cacheService.getPayment(order, null, "buyer");
      assertThat(cacheService.getRefunds(RefundState.FAILED, 0, 20).items()).isEmpty();
      cacheService.getEventRefundProgress(event);
      cacheService.getReconciliation(event, "owner", false);
    }
    for (int seconds : List.of(2, 10, 5, 30))
      verify(values).set(anyString(), anyString(), eq(Duration.ofSeconds(seconds)));
    verify(stringRedisTemplate, never()).expire(anyString(), any(Duration.class));
    verify(refundService).getRefunds(RefundState.FAILED, 0, 20);
  }

  @Test
  void bypassesDisabledCacheNamespaces() {
    for (var ttl : List.of(Duration.ZERO, Duration.ofSeconds(-1))) {
      for (var field :
          List.of("paymentStatusTtl", "refundListTtl", "refundProgressTtl", "reconciliationTtl"))
        ReflectionTestUtils.setField(cacheService, field, ttl);
      var order = UUID.randomUUID();
      var event = UUID.randomUUID();
      cacheService.getPayment(order, null, "buyer");
      cacheService.getRefunds(RefundState.FAILED, 0, 20);
      cacheService.getEventRefundProgress(event);
      cacheService.getReconciliation(event, "owner", false);
      cacheService.enqueuePaymentInvalidation(new PaymentChangedEvent(order, event));
      cacheService.enqueueRefundInvalidation(new RefundChangedEvent(order, event));
      cacheService.enqueueEventInvalidation(new EventPaymentChangedEvent(event));
    }
    verifyNoInteractions(stringRedisTemplate);
    ReflectionTestUtils.setField(cacheService, "refundListTtl", Duration.ofSeconds(10));
    cacheService.enqueueRefundInvalidation(
        new RefundChangedEvent(UUID.randomUUID(), UUID.randomUUID()));
    verify(invalidations).enqueue(List.of("test:refunds:generation"));
    verify(invalidations, times(6)).enqueue(List.of());
    verifyNoInteractions(stringRedisTemplate);
  }

  @Test
  void fallsBackOnRedisAndJsonFailures() {
    var order = UUID.randomUUID();
    var generationKey = "test:order:" + order + ":generation";
    var dataKey = "test:order:" + order + ":data:g1:buyer:YnV5ZXI";
    var response = new PaymentView(order, null, null, null, List.of());
    when(paymentService.getPayment(order, null, "buyer")).thenReturn(response);
    when(values.get(generationKey)).thenReturn("g1");
    for (String corrupt : List.of("{broken", "null")) {
      when(values.get(dataKey)).thenReturn(corrupt);
      assertThat(cacheService.getPayment(order, null, "buyer")).isEqualTo(response);
    }
    verify(stringRedisTemplate, times(2)).delete(dataKey);
    clearInvocations(values);
    when(values.get(dataKey)).thenThrow(new DataAccessResourceFailureException("test"));
    assertThat(cacheService.getPayment(order, null, "buyer")).isEqualTo(response);
    verify(values, never()).set(anyString(), anyString(), any(Duration.class));
    doReturn("{broken").when(values).get(dataKey);
    when(stringRedisTemplate.delete(dataKey))
        .thenThrow(new DataAccessResourceFailureException("test"));
    assertThat(cacheService.getPayment(order, null, "buyer")).isEqualTo(response);
    verify(values, never()).set(anyString(), anyString(), any(Duration.class));
    when(values.get(dataKey)).thenReturn(null);
    doThrow(new DataAccessResourceFailureException("test"))
        .when(values)
        .set(eq(dataKey), anyString(), any(Duration.class));
    assertThat(cacheService.getPayment(order, null, "buyer")).isEqualTo(response);
    doThrow(mock(JacksonException.class)).when(jsonMapper).writeValueAsString(response);
    assertThat(cacheService.getPayment(order, null, "buyer")).isEqualTo(response);
    var event = UUID.randomUUID();
    var now = Instant.now();
    var page = new PageResponse<RefundAdminView>(List.of(), 0, 20, 0, 0);
    var progress =
        new EventRefundProgressView(event, UUID.randomUUID(), false, 0, 0, 0, 0, null, now);
    var ledger =
        new EventReconciliationView(
            event, "owner", "VND", "0", "0", "0", "0", "0.075", 1L, now, false, 0, 0, false, null,
            null, null, null, null, now);
    when(refundService.getRefunds(RefundState.FAILED, 0, 20)).thenReturn(page);
    when(refundService.getEventRefundProgress(event)).thenReturn(progress);
    when(financeService.getReconciliation(event, "owner", false)).thenReturn(ledger);
    doThrow(new DataAccessResourceFailureException("generation unavailable"))
        .when(values)
        .get(anyString());
    assertThat(cacheService.getPayment(order, null, "buyer")).isEqualTo(response);
    assertThat(cacheService.getRefunds(RefundState.FAILED, 0, 20)).isEqualTo(page);
    assertThat(cacheService.getEventRefundProgress(event)).isEqualTo(progress);
    assertThat(cacheService.getReconciliation(event, "owner", false)).isEqualTo(ledger);
    verify(financeService, never()).checkReconciliationAccess(any(), any(), anyBoolean());
  }

  @Test
  void propagatesDatabaseAndAuthorizationErrors() {
    var order = UUID.randomUUID();
    for (var failure :
        List.of(
            new PaymentException(PaymentErrorCode.PAYMENT_NOT_READY),
            new PaymentException(PaymentErrorCode.RESOURCE_NOT_FOUND),
            new DataAccessResourceFailureException("DB unavailable"))) {
      doThrow(failure).when(paymentService).getPayment(order, null, "buyer");
      assertThatThrownBy(() -> cacheService.getPayment(order, null, "buyer")).isSameAs(failure);
    }
    verify(values, never()).set(anyString(), anyString(), any(Duration.class));
  }

  @Test
  void keepsOldReadersInTheirOriginalGeneration() {
    var order = UUID.randomUUID();
    var event = UUID.randomUUID();
    var generationKey = "test:order:" + order + ":generation";
    values.set(generationKey, "g1");
    var response = new PaymentView(order, null, null, null, List.of());
    when(paymentService.getPayment(order, null, "buyer"))
        .thenAnswer(
            call -> {
              // Worker đổi token trong lúc reader đang đọc DB.
              values.set(generationKey, UUID.randomUUID().toString());
              return response;
            });
    assertThat(cacheService.getPayment(order, null, "buyer")).isEqualTo(response);
    verify(values)
        .set(
            eq("test:order:" + order + ":data:g1:buyer:YnV5ZXI"),
            anyString(),
            eq(Duration.ofSeconds(2)));
    assertThat(cacheService.getPayment(order, null, "buyer")).isEqualTo(response);
    verify(paymentService, times(2)).getPayment(order, null, "buyer");
  }

  @Test
  void enqueuesAllTargetsAndPropagatesOutboxFailure() {
    var order = UUID.randomUUID();
    var event = UUID.randomUUID();
    var orderKey = "test:order:" + order + ":generation";
    var progressKey = "test:event:" + event + ":refund-progress:generation";
    var ledgerKey = "test:event:" + event + ":reconciliation:generation";
    cacheService.enqueuePaymentInvalidation(new PaymentChangedEvent(order, event));
    cacheService.enqueueRefundInvalidation(new RefundChangedEvent(order, event));
    cacheService.enqueueEventInvalidation(new EventPaymentChangedEvent(event));
    verify(invalidations).enqueue(List.of(orderKey, ledgerKey));
    var refundKeys = List.of(orderKey, "test:refunds:generation", progressKey, ledgerKey);
    verify(invalidations).enqueue(refundKeys);
    verify(invalidations).enqueue(List.of(progressKey, ledgerKey));
    verifyNoInteractions(stringRedisTemplate);
    var failure = new DataAccessResourceFailureException("outbox unavailable");
    doThrow(failure).when(invalidations).enqueue(refundKeys);
    assertThatThrownBy(
            () -> cacheService.enqueueRefundInvalidation(new RefundChangedEvent(order, event)))
        .isSameAs(failure);
  }

  @Test
  void initializesMissingGenerationWithoutReusingOldTokens() {
    var order = UUID.randomUUID();
    var generationKey = "test:order:" + order + ":generation";
    var response = new PaymentView(order, null, null, null, List.of());
    when(paymentService.getPayment(order, null, "buyer")).thenReturn(response);
    when(values.get(generationKey)).thenReturn(null, "winner", null, null);
    when(values.setIfAbsent(eq(generationKey), anyString())).thenReturn(false);
    assertThat(cacheService.getPayment(order, null, "buyer")).isEqualTo(response);
    var token = ArgumentCaptor.forClass(String.class);
    verify(values).setIfAbsent(eq(generationKey), token.capture());
    assertThatCode(() -> UUID.fromString(token.getValue())).doesNotThrowAnyException();
    verify(values)
        .set(
            eq("test:order:" + order + ":data:winner:buyer:YnV5ZXI"),
            anyString(),
            eq(Duration.ofSeconds(2)));
    clearInvocations(values);
    assertThat(cacheService.getPayment(order, null, "buyer")).isEqualTo(response);
    verify(values, never()).set(anyString(), anyString(), any(Duration.class));
  }
}
