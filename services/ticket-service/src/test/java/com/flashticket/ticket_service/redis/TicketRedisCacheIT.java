package com.flashticket.ticket_service.redis;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.flashticket.ticket_service.application.TicketListCacheService;
import com.flashticket.ticket_service.redis.service.RedisService;
import com.flashticket.ticket_service.web.TicketOperations;
import com.flashticket.ticket_service.web.TicketViews.TicketList;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

/** Explicit opt-in; endpoint test riêng, chỉ xóa key biết tên của lần chạy hiện tại. */
class TicketRedisCacheIT {
  private LettuceConnectionFactory connectionFactory;
  private StringRedisTemplate template;
  private RedisService redis;
  private TicketListCacheService cache;
  private TicketOperations operations;
  private final List<String> ownedKeys = new ArrayList<>();
  private String prefix;

  @BeforeEach
  void setUp() {
    String host = System.getenv("TICKET_TEST_REDIS_HOST");
    String port = System.getenv("TICKET_TEST_REDIS_PORT");
    String password = System.getenv("TICKET_TEST_REDIS_PASSWORD");
    String unavailablePort = System.getenv("TICKET_TEST_REDIS_UNAVAILABLE_PORT");
    if (!"127.0.0.1".equals(host)
        || !"true".equals(System.getenv("TICKET_TEST_REDIS_OWNED"))
        || password == null
        || port == null
        || !port.matches("[1-9][0-9]{0,4}")
        || Integer.parseInt(port) > 65535
        || unavailablePort == null
        || !unavailablePort.matches("[1-9][0-9]{0,4}")
        || Integer.parseInt(unavailablePort) > 65535
        || unavailablePort.equals(port)) {
      throw new IllegalStateException("Dedicated Redis test env required");
    }
    var configuration = new RedisStandaloneConfiguration(host, Integer.parseInt(port));
    configuration.setPassword(password);
    // Fixture khỏe kiểm chức năng, không dùng ngân sách200ms để đo scheduling Docker/JVM.
    // Timeout production và client outage vẫn200ms, được kiểm ở các ca riêng.
    var client =
        LettuceClientConfiguration.builder()
            .commandTimeout(Duration.ofSeconds(2))
            .shutdownTimeout(Duration.ZERO)
            .clientOptions(
                ClientOptions.builder()
                    .socketOptions(
                        SocketOptions.builder().connectTimeout(Duration.ofSeconds(2)).build())
                    .build())
            .build();
    connectionFactory = new LettuceConnectionFactory(configuration, client);
    connectionFactory.afterPropertiesSet();
    template = new StringRedisTemplate(connectionFactory);
    // Mỗi client phải PING được trước assertion; không retry để che lỗi fixture kéo dài.
    try (var connection = connectionFactory.getConnection()) {
      assertThat(connection.ping()).isEqualTo("PONG");
    }
    redis = new RedisService(template);
    operations = mock(TicketOperations.class);
    cache =
        new TicketListCacheService(
            operations,
            redis,
            new JsonMapper(),
            mock(com.flashticket.ticket_service.cache.CacheInvalidationOutbox.class));
    prefix = "ticket-test:" + UUID.randomUUID() + ":";
    ReflectionTestUtils.setField(cache, "keyPrefix", prefix);
    ReflectionTestUtils.setField(cache, "cacheTtl", Duration.ofSeconds(10));
  }

  @AfterEach
  void tearDown() {
    try {
      if (template != null && !ownedKeys.isEmpty()) template.delete(ownedKeys);
    } finally {
      if (connectionFactory != null) connectionFactory.destroy();
    }
  }

  @Test
  void stringOperationsRoundTripAndSetNxKeepsWinner() throws Exception {
    String generation = prefix + "generation";
    String payload = prefix + "payload";
    ownedKeys.addAll(List.of(generation, payload));
    assertThat(redis.setIfAbsent(generation, "winner")).isTrue();
    assertThat(redis.setIfAbsent(generation, "loser")).isFalse();
    assertThat(redis.get(generation)).isEqualTo("winner");
    assertThat(template.getExpire(generation)).isEqualTo(-1);
    redis.set(generation, "changed");
    assertThat(redis.get(generation)).isEqualTo("changed");
    redis.set(payload, "value", Duration.ofSeconds(10));
    assertThat(redis.get(payload)).isEqualTo("value");
    assertThat(template.getExpire(payload)).isBetween(1L, 10L);
    redis.clear(payload);
    assertThat(redis.get(payload)).isNull();
  }

  @Test
  void payloadExpiresWithoutRefreshingCacheHits() throws Exception {
    UUID order = UUID.randomUUID();
    String buyerKey =
        prefix
            + Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString("buyer".getBytes(StandardCharsets.UTF_8));
    String generationKey = buyerKey + ":generation";
    String dataKey = buyerKey + ":data:g1:order:" + order;
    ownedKeys.addAll(List.of(generationKey, dataKey));
    redis.set(generationKey, "g1");
    when(operations.listTickets(order, "buyer")).thenReturn(new TicketList("COMPLETED", List.of()));
    cache.listTickets(order, "buyer");
    long firstTtl = Objects.requireNonNull(template.getExpire(dataKey, TimeUnit.MILLISECONDS));
    // Chờ theo TTL thực, có deadline; cache hit không được kéo dài hạn payload.
    long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
    while (Objects.requireNonNull(template.getExpire(dataKey, TimeUnit.MILLISECONDS))
        > firstTtl - 150) {
      if (System.nanoTime() > deadline) fail("Payload TTL did not decrease");
      cache.listTickets(order, "buyer");
      Thread.sleep(20);
    }
    assertThat(template.getExpire(dataKey, TimeUnit.MILLISECONDS)).isLessThan(firstTtl);
    verify(operations).listTickets(order, "buyer");
    while (Boolean.TRUE.equals(template.hasKey(dataKey))) {
      if (System.nanoTime() > deadline) fail("Payload did not expire");
      Thread.sleep(50);
    }
    cache.listTickets(order, "buyer");
    verify(operations, times(2)).listTickets(order, "buyer");
  }

  @Test
  void malformedPayloadIsReloadedFromDatabase() throws Exception {
    UUID order = UUID.randomUUID();
    String buyerKey = prefix + "YnV5ZXI";
    String generationKey = buyerKey + ":generation";
    String dataKey = buyerKey + ":data:g1:order:" + order;
    ownedKeys.addAll(List.of(generationKey, dataKey));
    redis.set(generationKey, "g1");
    redis.set(dataKey, "{broken", Duration.ofSeconds(10));
    var result = new TicketList("FAILED", List.of());
    when(operations.listTickets(order, "buyer")).thenReturn(result);
    assertThat(cache.listTickets(order, "buyer")).isEqualTo(result);
    assertThat(redis.get(generationKey)).isEqualTo("g1");
    assertThat(new JsonMapper().readValue(redis.get(dataKey), TicketList.class)).isEqualTo(result);
  }

  @Test
  void unavailableRedisFallsBackToDatabase() throws Exception {
    var standalone =
        new RedisStandaloneConfiguration(
            "127.0.0.1", Integer.parseInt(System.getenv("TICKET_TEST_REDIS_UNAVAILABLE_PORT")));
    var client =
        LettuceClientConfiguration.builder()
            .commandTimeout(Duration.ofMillis(200))
            .shutdownTimeout(Duration.ZERO)
            .clientOptions(
                ClientOptions.builder()
                    .socketOptions(
                        SocketOptions.builder().connectTimeout(Duration.ofMillis(200)).build())
                    .build())
            .build();
    var unavailable = new LettuceConnectionFactory(standalone, client);
    unavailable.afterPropertiesSet();
    try {
      var unavailableCache =
          new TicketListCacheService(
              operations,
              new RedisService(new StringRedisTemplate(unavailable)),
              new JsonMapper(),
              mock(com.flashticket.ticket_service.cache.CacheInvalidationOutbox.class));
      ReflectionTestUtils.setField(unavailableCache, "keyPrefix", prefix);
      ReflectionTestUtils.setField(unavailableCache, "cacheTtl", Duration.ofSeconds(10));
      UUID order = UUID.randomUUID();
      var result = new TicketList("COMPLETED", List.of());
      when(operations.listTickets(order, "buyer")).thenReturn(result);
      long started = System.nanoTime();
      assertThat(unavailableCache.listTickets(order, "buyer")).isSameAs(result);
      verify(operations).listTickets(order, "buyer");
      System.out.printf(
          "Redis unavailable fallback elapsedMs=%d%n",
          Duration.ofNanos(System.nanoTime() - started).toMillis());
    } finally {
      unavailable.destroy();
    }
  }

  @Test
  void warmCacheAvoidsDatabaseCallsForRepeatedReads() throws Exception {
    UUID order = UUID.randomUUID();
    String generationKey = prefix + "YnV5ZXI:generation";
    String dataKey = prefix + "YnV5ZXI:data:g1:order:" + order;
    ownedKeys.addAll(List.of(generationKey, dataKey));
    redis.set(generationKey, "g1");
    when(operations.listTickets(order, "buyer")).thenReturn(new TicketList("COMPLETED", List.of()));
    ReflectionTestUtils.setField(cache, "cacheTtl", Duration.ZERO);
    int requests = 100;
    long started = System.nanoTime();
    for (int request = 0; request < requests; request++) cache.listTickets(order, "buyer");
    long baselineNanos = System.nanoTime() - started;
    verify(operations, times(requests)).listTickets(order, "buyer");
    clearInvocations(operations);
    ReflectionTestUtils.setField(cache, "cacheTtl", Duration.ofSeconds(10));
    cache.listTickets(order, "buyer");
    clearInvocations(operations);
    started = System.nanoTime();
    for (int request = 0; request < requests; request++) cache.listTickets(order, "buyer");
    long warmNanos = System.nanoTime() - started;
    verifyNoInteractions(operations);
    System.out.printf(
        "Service-level sample only: N=%d baselineCalls=%d warmCalls=0 baselineNs=%d warmNs=%d%n",
        requests, requests, baselineNanos, warmNanos);
  }
}
