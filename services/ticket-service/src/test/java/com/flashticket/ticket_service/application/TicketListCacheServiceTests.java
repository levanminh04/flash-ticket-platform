package com.flashticket.ticket_service.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.flashticket.ticket_service.application.event.BuyerTicketsChangedEvent;
import com.flashticket.ticket_service.cache.CacheInvalidationOutbox;
import com.flashticket.ticket_service.redis.service.RedisService;
import com.flashticket.ticket_service.web.TicketOperations;
import com.flashticket.ticket_service.web.TicketProblem;
import com.flashticket.ticket_service.web.TicketViews.TicketList;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

class TicketListCacheServiceTests {
  private TicketOperations operations;
  private RedisService redis;
  private JsonMapper json;
  private TicketListCacheService cache;
  private CacheInvalidationOutbox invalidations;
  private final UUID order = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private final String generationKey = "test:YnV5ZXI:generation";
  private final String dataKey = "test:YnV5ZXI:data:g1:order:" + order;
  private final TicketList tickets = new TicketList("COMPLETED", List.of());

  @BeforeEach
  void setUp() {
    operations = mock(TicketOperations.class);
    redis = mock(RedisService.class);
    json = new JsonMapper();
    invalidations = mock(CacheInvalidationOutbox.class);
    cache = new TicketListCacheService(operations, redis, json, invalidations);
    ReflectionTestUtils.setField(cache, "cacheTtl", Duration.ofSeconds(10));
    ReflectionTestUtils.setField(cache, "keyPrefix", "test:");
    when(redis.get(generationKey)).thenReturn("g1");
    when(operations.listTickets(any(), any())).thenReturn(tickets);
  }

  @Test
  void cacheHitReturnsTicketsWithoutDatabaseRead() {
    when(redis.get(dataKey)).thenReturn(json.writeValueAsString(tickets));
    assertThat(cache.listTickets(order, "buyer")).isEqualTo(tickets);
    verifyNoInteractions(operations);
    verify(redis, never()).set(anyString(), anyString(), any(Duration.class));
  }

  @Test
  void cacheMissStoresSuccessfulResponseWithFixedTtl() {
    assertThat(cache.listTickets(order, "buyer")).isSameAs(tickets);
    verify(operations).listTickets(order, "buyer");
    verify(redis).set(dataKey, json.writeValueAsString(tickets), Duration.ofSeconds(10));
    when(operations.listTickets(order, "buyer")).thenReturn(null);
    clearInvocations(redis);
    assertThat(cache.listTickets(order, "buyer")).isNull();
    verify(redis, never()).set(anyString(), anyString(), any(Duration.class));
  }

  @Test
  void keysSeparateBuyersAndOrders() {
    when(redis.get(dataKey)).thenReturn(json.writeValueAsString(tickets));
    assertThat(cache.listTickets(order, "buyer")).isEqualTo(tickets);
    UUID otherOrder = UUID.randomUUID();
    cache.listTickets(otherOrder, "buyer");
    when(operations.listTickets(order, "other"))
        .thenThrow(new TicketProblem(404, "RESOURCE_NOT_FOUND"));
    assertThatThrownBy(() -> cache.listTickets(order, "other")).isInstanceOf(TicketProblem.class);
    verify(operations).listTickets(otherOrder, "buyer");
    verify(operations).listTickets(order, "other");
    verify(operations, never()).listTickets(order, "buyer");
  }

  @Test
  void nonCompletedResponsesAreCachedButBusinessErrorsAreNot() {
    for (String state : List.of("PENDING", "FAILED")) {
      TicketList response = new TicketList(state, List.of());
      when(operations.listTickets(order, "buyer")).thenReturn(response);
      assertThat(cache.listTickets(order, "buyer")).isSameAs(response);
      verify(redis).set(dataKey, json.writeValueAsString(response), Duration.ofSeconds(10));
    }
    for (int status : List.of(404, 503)) {
      clearInvocations(redis);
      var failure = new TicketProblem(status, "RESOURCE_NOT_FOUND");
      doThrow(failure).when(operations).listTickets(order, "buyer");
      assertThatThrownBy(() -> cache.listTickets(order, "buyer")).isSameAs(failure);
      verify(redis, never()).set(anyString(), anyString(), any(Duration.class));
    }
  }

  @Test
  void brokenJsonIsEvictedAndReloaded() {
    for (String broken : List.of("{broken", "null")) {
      clearInvocations(redis);
      when(redis.get(dataKey)).thenReturn(broken);
      assertThat(cache.listTickets(order, "buyer")).isSameAs(tickets);
      verify(redis).clear(dataKey);
      verify(redis, never()).clear(generationKey);
      verify(redis).set(dataKey, json.writeValueAsString(tickets), Duration.ofSeconds(10));
    }
  }

  @Test
  void redisReadFailureFallsBackWithoutCacheWrite() {
    when(redis.get(generationKey)).thenThrow(new RedisConnectionFailureException("fixture"));
    assertThat(cache.listTickets(order, "buyer")).isSameAs(tickets);
    verify(operations).listTickets(order, "buyer");
    verify(redis, never()).set(anyString(), anyString(), any(Duration.class));
    reset(redis);
    doThrow(new RedisConnectionFailureException("fixture"))
        .when(redis)
        .setIfAbsent(anyString(), anyString());
    assertThat(cache.listTickets(order, "buyer")).isSameAs(tickets);
    verify(redis, never()).set(anyString(), anyString(), any(Duration.class));
    reset(redis);
    when(redis.get(generationKey)).thenReturn("g1");
    when(redis.get(dataKey)).thenReturn("null");
    doThrow(new RedisConnectionFailureException("fixture")).when(redis).clear(dataKey);
    assertThat(cache.listTickets(order, "buyer")).isSameAs(tickets);
    verify(redis, never()).set(anyString(), anyString(), any(Duration.class));
  }

  @Test
  void cacheWriteFailurePreservesSuccessfulDatabaseResponse() {
    doThrow(new RedisConnectionFailureException("fixture"))
        .when(redis)
        .set(anyString(), anyString(), any(Duration.class));
    assertThat(cache.listTickets(order, "buyer")).isSameAs(tickets);
    var mapper = mock(JsonMapper.class);
    when(mapper.writeValueAsString(tickets))
        .thenThrow(
            new tools.jackson.core.exc.StreamWriteException(
                (tools.jackson.core.JsonGenerator) null, "fixture"));
    var encodingCache = new TicketListCacheService(operations, redis, mapper, invalidations);
    ReflectionTestUtils.setField(encodingCache, "cacheTtl", Duration.ofSeconds(10));
    ReflectionTestUtils.setField(encodingCache, "keyPrefix", "test:");
    clearInvocations(redis);
    assertThat(encodingCache.listTickets(order, "buyer")).isSameAs(tickets);
    verify(redis, never()).set(anyString(), anyString(), any(Duration.class));
  }

  @Test
  void nonPositiveTtlAndMissingIdentityBypassRedis() {
    for (Duration ttl : List.of(Duration.ZERO, Duration.ofSeconds(-1))) {
      ReflectionTestUtils.setField(cache, "cacheTtl", ttl);
      assertThat(cache.listTickets(order, "buyer")).isSameAs(tickets);
      cache.enqueueBuyerTicketsInvalidation(new BuyerTicketsChangedEvent("buyer"));
    }
    ReflectionTestUtils.setField(cache, "cacheTtl", Duration.ofSeconds(10));
    cache.listTickets(order, null);
    cache.listTickets(order, " ");
    verifyNoInteractions(redis);
  }

  @Test
  void activeOuterTransactionBypassesRedis() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThat(cache.listTickets(order, "buyer")).isSameAs(tickets);
      verifyNoInteractions(redis);
    } finally {
      TransactionSynchronizationManager.clear();
    }
  }

  @Test
  void lateReaderWritesOnlyItsOriginalGeneration() {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var executor = Executors.newSingleThreadExecutor();
    when(operations.listTickets(order, "buyer"))
        .thenAnswer(
            invocation -> {
              entered.countDown();
              if (!release.await(5, TimeUnit.SECONDS))
                throw new IllegalStateException("Reader timed out");
              return tickets;
            });
    try {
      Future<TicketList> reader = executor.submit(() -> cache.listTickets(order, "buyer"));
      assertThatCode(() -> assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue())
          .doesNotThrowAnyException();
      cache.enqueueBuyerTicketsInvalidation(new BuyerTicketsChangedEvent("buyer"));
      when(redis.get(generationKey)).thenReturn("g2");
      release.countDown();
      assertThatCode(() -> assertThat(reader.get(5, TimeUnit.SECONDS)).isSameAs(tickets))
          .doesNotThrowAnyException();
      verify(redis).set(dataKey, json.writeValueAsString(tickets), Duration.ofSeconds(10));
      verify(redis, never())
          .set(eq("test:YnV5ZXI:data:g2:order:" + order), anyString(), any(Duration.class));
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void generationInitializationReadsTheWinningToken() {
    when(redis.get(generationKey)).thenReturn(null, "winner");
    cache.listTickets(order, "buyer");
    verify(redis).setIfAbsent(eq(generationKey), anyString());
    verify(redis)
        .set(
            eq("test:YnV5ZXI:data:winner:order:" + order), anyString(), eq(Duration.ofSeconds(10)));
    reset(redis);
    cache.listTickets(order, "buyer");
    verify(redis, never()).set(anyString(), anyString(), any(Duration.class));
  }

  @Test
  void enqueuesBuyerGenerationAndPropagatesOutboxFailure() {
    cache.enqueueBuyerTicketsInvalidation(new BuyerTicketsChangedEvent("buyer"));
    verify(invalidations).enqueue(List.of(generationKey));
    verifyNoInteractions(redis);
    var failure =
        new org.springframework.dao.DataAccessResourceFailureException("outbox unavailable");
    doThrow(failure).when(invalidations).enqueue(List.of(generationKey));
    assertThatThrownBy(
            () -> cache.enqueueBuyerTicketsInvalidation(new BuyerTicketsChangedEvent("buyer")))
        .isSameAs(failure);
  }
}
