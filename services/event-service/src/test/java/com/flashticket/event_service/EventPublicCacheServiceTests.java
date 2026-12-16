package com.flashticket.event_service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.flashticket.event_service.api.EventViews;
import com.flashticket.event_service.application.EventPublicCacheService;
import com.flashticket.event_service.application.EventService;
import com.flashticket.event_service.application.event.PublicEventDataChangedEvent;
import com.flashticket.event_service.cache.CacheInvalidationOutbox;
import com.flashticket.event_service.config.EventJsonConfig;
import com.flashticket.event_service.redis.service.RedisService;
import com.flashticket.event_service.web.EventProblem;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

class EventPublicCacheServiceTests {
  private EventService events;
  private RedisService redis;
  private JsonMapper json;
  private EventPublicCacheService cache;
  private CacheInvalidationOutbox invalidations;
  private Map<String, String> store;

  @BeforeEach
  void setUp() {
    events = mock(EventService.class);
    redis = mock(RedisService.class);
    store = new ConcurrentHashMap<>();
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
        .withUserConfiguration(EventJsonConfig.class)
        .run(context -> json = context.getBean(JsonMapper.class));
    invalidations = mock(CacheInvalidationOutbox.class);
    cache = new EventPublicCacheService(events, redis, json, invalidations);
    ReflectionTestUtils.setField(cache, "enabled", true);
    ReflectionTestUtils.setField(cache, "keyPrefix", "fixture:event:");
    for (String field : List.of("listTtl", "detailTtl", "homeTtl", "categoriesTtl", "venuesTtl"))
      ReflectionTestUtils.setField(cache, field, Duration.ofSeconds(30));
    when(redis.get(anyString())).thenAnswer(i -> store.get(i.getArgument(0, String.class)));
    when(redis.setIfAbsent(anyString(), anyString()))
        .thenAnswer(i -> store.putIfAbsent(i.getArgument(0), i.getArgument(1)) == null);
    doAnswer(
            i -> {
              store.put(i.getArgument(0), i.getArgument(1));
              return null;
            })
        .when(redis)
        .set(anyString(), anyString());
    doAnswer(
            i -> {
              store.put(i.getArgument(0), i.getArgument(1));
              return null;
            })
        .when(redis)
        .set(anyString(), anyString(), any(Duration.class));
    doAnswer(
            i -> {
              store.remove(i.getArgument(0, String.class));
              return null;
            })
        .when(redis)
        .clear(anyString());
  }

  @Test
  void cachesAllFiveResponseTypesWithoutCallingDatabaseOnHit() {
    UUID id = UUID.randomUUID();
    var detail = EventViews.publicView(SeatMapOptimizationTests.sampleEvent(id));
    var compact = EventViews.compactPublicView(SeatMapOptimizationTests.sampleEvent(id));
    var home = HomeDiscoveryTests.sampleDiscovery(2);
    var categories = List.of(new EventViews.Lookup(id, "Music", null));
    var venues = List.of(new EventViews.Venue(id, "Venue", "Address", null, null, null));
    when(events.readPublic(id)).thenReturn(detail);
    when(events.homeDiscovery()).thenReturn(home);
    when(events.categories()).thenReturn(categories);
    when(events.venues()).thenReturn(venues);
    doReturn(new EventViews.Page<>(List.of(detail), null))
        .when(events)
        .listPublic(null, null, null, null, null, null, false, 20, null, false, true);
    doReturn(new EventViews.Page<>(List.of(compact), "next"))
        .when(events)
        .listPublic(null, null, null, null, null, null, false, 20, null, true, true);
    for (int attempt = 0; attempt < 3; attempt++) {
      assertThat(cache.readPublic(id)).isEqualTo(detail);
      assertThat(cache.homeDiscovery()).isEqualTo(home);
      assertThat(cache.categories()).isEqualTo(categories);
      assertThat(cache.venues()).isEqualTo(venues);
      assertThat(
              cache
                  .listPublic(null, null, null, null, null, null, false, 20, null, false, true)
                  .items()
                  .getFirst())
          .isEqualTo(detail);
      assertThat(
              cache
                  .listPublic(null, null, null, null, null, null, false, 20, null, true, true)
                  .items()
                  .getFirst())
          .isEqualTo(compact);
    }
    verify(events).readPublic(id);
    verify(events).homeDiscovery();
    verify(events).categories();
    verify(events).venues();
    verify(events).listPublic(null, null, null, null, null, null, false, 20, null, false, true);
    verify(events).listPublic(null, null, null, null, null, null, false, 20, null, true, true);
    // SeatMap DTO thật roundtrip, không trả raw Map khi cache hit.
    var seatMap =
        json.readValue(SeatMapFixtures.map(false), com.flashticket.event_service.api.SeatMap.class)
            .publicView();
    var withMap =
        new EventViews.Public(
            detail.eventId(),
            detail.organizerSubject(),
            detail.title(),
            detail.shortDescription(),
            detail.description(),
            detail.categoryId(),
            detail.startsAt(),
            detail.endsAt(),
            detail.venueName(),
            detail.mode(),
            detail.images(),
            detail.ticketTypes(),
            seatMap);
    // Tạo cache miss cho serializer; worker được kiểm trong integration test.
    store.put("fixture:event:generation", UUID.randomUUID().toString());
    when(events.readPublic(id)).thenReturn(withMap);
    assertThat(cache.readPublic(id)).isEqualTo(withMap);
    // SeatLayout là bean không có value-equality; so dữ liệu JSON sau roundtrip.
    tools.jackson.databind.JsonNode cachedJson = json.valueToTree(cache.readPublic(id));
    assertThat(cachedJson).isEqualTo(json.valueToTree(withMap));
    verify(events, times(2)).readPublic(id);
    var optionalCard =
        new EventViews.HomeCard(
            id, "owner", "No banner", null, detail.startsAt(), null, null, null, null, null);
    var optionalHome =
        new EventViews.HomeDiscovery(1, List.of(optionalCard), List.of(), List.of(), List.of());
    when(events.homeDiscovery()).thenReturn(optionalHome);
    store.put("fixture:event:generation", UUID.randomUUID().toString());
    assertThat(cache.homeDiscovery()).isEqualTo(optionalHome);
    assertThat(cache.homeDiscovery()).isEqualTo(optionalHome);
    verify(events, times(2)).homeDiscovery();
  }

  @Test
  void separatesEveryPublicListParameterAndPreservesInvalidRequests() {
    doReturn(new EventViews.Page<>(List.of(), null))
        .when(events)
        .listPublic(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            anyBoolean(),
            anyInt(),
            any(),
            anyBoolean(),
            anyBoolean());
    for (int change = -1; change < 11; change++) {
      cache.listPublic(
          change == 0 ? "Đêm|\"\\" : null,
          change == 1 ? UUID.randomUUID() : null,
          change == 2 ? LocalDate.of(2027, 1, 1) : null,
          change == 3 ? LocalDate.of(2027, 2, 1) : null,
          change == 4 ? new BigDecimal("100.00") : null,
          change == 5 ? "Venue|name" : null,
          change == 6,
          change == 7 ? 21 : 20,
          change == 8 ? "cursor" : null,
          change == 9,
          change != 10);
    }
    assertThat(store.keySet().stream().filter(k -> k.contains(":list:"))).hasSize(12);
    cache.listPublic("", null, null, null, null, null, false, 20, null, false, true);
    cache.listPublic(" ", null, null, null, null, null, false, 20, null, false, true);
    assertThat(store.keySet().stream().filter(k -> k.contains(":list:"))).hasSize(14);
    doThrow(new EventProblem(400, "INVALID_CURSOR", "cursor"))
        .when(events)
        .listPublic(null, null, null, null, null, null, false, 20, "bad", false, true);
    assertThatThrownBy(
            () ->
                cache.listPublic(null, null, null, null, null, null, false, 20, "bad", false, true))
        .isInstanceOf(EventProblem.class);
    verify(events).listPublic(null, null, null, null, null, null, false, 20, "bad", false, true);
  }

  @Test
  void bypassesOversizedListKeysWithoutChangingHttpBehavior() {
    String query = "Đ".repeat(2048);
    doReturn(new EventViews.Page<>(List.of(), null))
        .when(events)
        .listPublic(query, null, null, null, null, null, false, 20, null, false, true);
    cache.listPublic(query, null, null, null, null, null, false, 20, null, false, true);
    verifyNoInteractions(redis);
    verify(events).listPublic(query, null, null, null, null, null, false, 20, null, false, true);
  }

  @Test
  void keepsSlowReadersInTheirOriginalGeneration() {
    for (String endpoint : List.of("home", "list")) {
      for (boolean sourceFails : List.of(false, true)) {
        store.clear();
        clearInvocations(events);
        store.put("fixture:event:generation", "old");
        Object response =
            endpoint.equals("home")
                ? HomeDiscoveryTests.sampleDiscovery(1)
                : new EventViews.Page<>(List.of(), null);
        var sourceFailure = EventProblem.missing();
        var ownerAtDatabase = new CountDownLatch(1);
        var releaseOwner = new CountDownLatch(1);
        var readersMissed = new CountDownLatch(2);
        var readerThreads = ConcurrentHashMap.<Long>newKeySet();
        var sourceCalls = new AtomicInteger();
        doAnswer(
                i -> {
                  String key = i.getArgument(0);
                  String cached = store.get(key);
                  if (cached == null
                      && key.startsWith("fixture:event:data:old:")
                      && readerThreads.add(Thread.currentThread().threadId()))
                    readersMissed.countDown();
                  return cached;
                })
            .when(redis)
            .get(anyString());
        org.mockito.stubbing.Answer<Object> load =
            i -> {
              if (sourceCalls.incrementAndGet() == 1) {
                ownerAtDatabase.countDown();
                assertThat(releaseOwner.await(10, TimeUnit.SECONDS)).isTrue();
              }
              if (sourceFails) throw sourceFailure;
              return response;
            };
        Callable<Object> read;
        if (endpoint.equals("home")) {
          doAnswer(load).when(events).homeDiscovery();
          read = cache::homeDiscovery;
        } else {
          doAnswer(load)
              .when(events)
              .listPublic(null, null, null, null, null, null, false, 20, null, false, true);
          read =
              () ->
                  cache.listPublic(
                      null, null, null, null, null, null, false, 20, null, false, true);
        }
        var executor = Executors.newFixedThreadPool(2);
        try {
          var owner = executor.submit(read);
          assertThat(ownerAtDatabase.await(10, TimeUnit.SECONDS)).isTrue();
          var waiter = executor.submit(read);
          assertThat(readersMissed.await(10, TimeUnit.SECONDS)).isTrue();
          // Request thứ hai phải chờ cùng lần đọc, không chạy một query mới trước owner.
          assertThatThrownBy(() -> waiter.get(100, TimeUnit.MILLISECONDS))
              .isInstanceOf(TimeoutException.class);
          store.put("fixture:event:generation", "new");
          releaseOwner.countDown();
          for (var future : List.of(owner, waiter)) {
            if (sourceFails) {
              var failure = catchThrowable(() -> future.get(10, TimeUnit.SECONDS));
              assertThat(failure).isInstanceOf(ExecutionException.class);
              assertThat(failure.getCause()).isSameAs(sourceFailure);
            } else assertThat(future.get(10, TimeUnit.SECONDS)).isSameAs(response);
          }
          assertThat(sourceCalls).hasValue(1);
          assertThat(store.keySet()).noneMatch(key -> key.startsWith("fixture:event:data:new:"));
          if (sourceFails)
            assertThat(store.keySet()).noneMatch(key -> key.startsWith("fixture:event:data:old:"));
          else
            assertThat(store.keySet()).anyMatch(key -> key.startsWith("fixture:event:data:old:"));
          // Lỗi hoặc token cũ không được giữ thành cache cho request mới.
          if (endpoint.equals("home")) doReturn(response).when(events).homeDiscovery();
          else
            doReturn(response)
                .when(events)
                .listPublic(null, null, null, null, null, null, false, 20, null, false, true);
          assertThat(read.call()).isSameAs(response);
          if (endpoint.equals("home")) verify(events, times(2)).homeDiscovery();
          else
            verify(events, times(2))
                .listPublic(null, null, null, null, null, null, false, 20, null, false, true);
        } catch (Exception failure) {
          throw new AssertionError(failure);
        } finally {
          releaseOwner.countDown();
          executor.shutdownNow();
        }
      }
    }
  }

  @Test
  void recreatesMissingGenerationWithSetIfAbsent() {
    when(events.categories()).thenReturn(List.of());
    when(redis.setIfAbsent(eq("fixture:event:generation"), anyString()))
        .thenAnswer(
            i -> {
              store.put("fixture:event:generation", "concurrent-writer");
              return false;
            });
    cache.categories();
    assertThat(store).containsKey("fixture:event:data:concurrent-writer:categories");
    store.remove("fixture:event:generation");
    when(redis.setIfAbsent(eq("fixture:event:generation"), anyString()))
        .thenAnswer(
            i -> {
              store.put(i.getArgument(0), i.getArgument(1));
              return true;
            });
    cache.categories();
    assertThat(store.get("fixture:event:generation"))
        .isNotEqualTo("concurrent-writer")
        .isNotEqualTo("0");
  }

  @Test
  void fallsBackForRedisFailuresAndCorruptJson() {
    var response = HomeDiscoveryTests.sampleDiscovery(1);
    when(events.homeDiscovery()).thenReturn(response);
    store.put("fixture:event:generation", "token");
    assertThat(cache.homeDiscovery()).isEqualTo(response);
    assertThat(cache.homeDiscovery()).isEqualTo(response);
    assertThat(cache.homeDiscovery()).isEqualTo(response);
    // Redis đổi JSON trong cùng generation => không được trả DTO đã giải mã trước đó.
    var replacement = HomeDiscoveryTests.sampleDiscovery(2);
    store.put("fixture:event:data:token:home", json.writeValueAsString(replacement));
    assertThat(cache.homeDiscovery()).isEqualTo(replacement);
    // Redis miss/corrupt/lỗi vẫn phải đi DB, kể cả DTO replacement còn trong L1.
    store.remove("fixture:event:data:token:home");
    assertThat(cache.homeDiscovery()).isEqualTo(response);
    for (String invalidJson : List.of("{broken", "null", "{}")) {
      store.put("fixture:event:data:token:home", invalidJson);
      assertThat(cache.homeDiscovery()).isEqualTo(response);
    }
    verify(redis, times(3)).clear("fixture:event:data:token:home");
    var failure = new DataAccessResourceFailureException("fixture Redis fault");
    doThrow(failure).when(redis).get("fixture:event:data:token:home");
    clearInvocations(redis);
    assertThat(cache.homeDiscovery()).isEqualTo(response);
    verify(redis, never()).set(anyString(), anyString(), any(Duration.class));
    doAnswer(i -> store.get(i.getArgument(0, String.class))).when(redis).get(anyString());
    store.put("fixture:event:data:token:home", "bad");
    doThrow(failure).when(redis).clear(anyString());
    assertThat(cache.homeDiscovery()).isEqualTo(response);
    store.remove("fixture:event:data:token:home");
    doThrow(failure).when(redis).set(anyString(), anyString(), any(Duration.class));
    assertThat(cache.homeDiscovery()).isEqualTo(response);
    doThrow(failure).when(redis).get("fixture:event:generation");
    assertThat(cache.homeDiscovery()).isEqualTo(response);
    when(events.homeDiscovery()).thenThrow(new DataAccessResourceFailureException("DB fault"));
    assertThatThrownBy(() -> cache.homeDiscovery()).hasMessage("DB fault");
  }

  @Test
  void bypassesDisabledOrNonPositiveTtlsAndCachesValidEmptyResults() {
    when(events.categories()).thenReturn(List.of());
    when(events.venues()).thenReturn(List.of());
    ReflectionTestUtils.setField(cache, "enabled", false);
    cache.categories();
    cache.venues();
    cache.homeDiscovery();
    cache.readPublic(UUID.randomUUID());
    cache.listPublic(null, null, null, null, null, null, false, 20, null, false, true);
    cache.enqueuePublicCacheInvalidation(new PublicEventDataChangedEvent());
    verifyNoInteractions(redis, invalidations);
    ReflectionTestUtils.setField(cache, "enabled", true);
    ReflectionTestUtils.setField(cache, "categoriesTtl", Duration.ZERO);
    cache.categories();
    ReflectionTestUtils.setField(cache, "venuesTtl", Duration.ofSeconds(-1));
    cache.venues();
    verifyNoInteractions(redis);
    ReflectionTestUtils.setField(cache, "categoriesTtl", Duration.ofMinutes(5));
    clearInvocations(events);
    assertThat(cache.categories()).isEmpty();
    assertThat(cache.categories()).isEmpty();
    verify(events).categories();
    UUID missing = UUID.randomUUID();
    when(events.readPublic(missing)).thenThrow(EventProblem.missing());
    assertThatThrownBy(() -> cache.readPublic(missing)).isInstanceOf(EventProblem.class);
    assertThatThrownBy(() -> cache.readPublic(missing)).isInstanceOf(EventProblem.class);
    verify(events, times(2)).readPublic(missing);
    cache.homeDiscovery();
    assertThat(store.keySet().stream().noneMatch(k -> k.endsWith(":home"))).isTrue();
  }
}
