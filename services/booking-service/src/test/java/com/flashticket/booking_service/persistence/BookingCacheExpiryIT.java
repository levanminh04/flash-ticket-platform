package com.flashticket.booking_service.persistence;

import static com.flashticket.booking_service.support.BookingFixtures.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.flashticket.booking_service.availability.service.AvailabilityCacheService;
import com.flashticket.booking_service.availability.service.AvailabilityService;
import com.flashticket.booking_service.config.BookingJsonConfig;
import com.flashticket.booking_service.dto.response.Availability;
import com.flashticket.booking_service.dto.response.OrderPage;
import com.flashticket.booking_service.dto.response.SalesStatisticsSummaryView;
import com.flashticket.booking_service.dto.response.SalesSummaryView;
import com.flashticket.booking_service.enums.Currency;
import com.flashticket.booking_service.order.service.BuyerOrdersCacheService;
import com.flashticket.booking_service.order.service.OrderService;
import com.flashticket.booking_service.order.service.SalesStatisticsCacheService;
import com.flashticket.booking_service.order.service.SalesSummaryCacheService;
import com.flashticket.booking_service.redis.service.RedisService;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.FileSystemResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
class BookingCacheExpiryIT {
  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>("redis:7.4.11-alpine").withExposedPorts(6379);

  @Test
  void expiresAvailabilityWithoutRefreshingCacheHits() throws Exception {
    var connectionFactory =
        new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
    connectionFactory.afterPropertiesSet();
    connectionFactory.start();
    try {
      var template = new StringRedisTemplate(connectionFactory);
      var redis = new RedisService(template);
      var orders = mock(OrderService.class);
      var availability = mock(AvailabilityService.class);
      var expected = new Availability(EVENT, "1", NOW, List.of(), List.of(), List.of());
      when(availability.getAvailability(EVENT)).thenReturn(expected);
      cacheContext(redis, orders, availability)
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var mapper = context.getBean(JsonMapper.class);
                var service = context.getBean(AvailabilityCacheService.class);
                String oldBase = "flash-ticket:dev:booking:availability:v2:" + EVENT;
                template.opsForValue().set(oldBase + ":generation", "old");
                template
                    .opsForValue()
                    .set(
                        oldBase + ":data:old",
                        mapper.writeValueAsString(expected),
                        Duration.ofMinutes(15));
                assertThat(service.getAvailability(EVENT)).isSameAs(expected);
                verify(availability).getAvailability(EVENT);
                String base = "flash-ticket:dev:booking:availability:v3:" + EVENT;
                String key = base + ":data:" + template.opsForValue().get(base + ":generation");
                assertThat(template.getExpire(key, TimeUnit.MILLISECONDS)).isBetween(1L, 2000L);
                // Đợi TTL giảm rồi đọc hit: GET không được đặt lại về hai giây.
                Awaitility.await()
                    .atMost(Duration.ofSeconds(2))
                    .untilAsserted(
                        () ->
                            assertThat(template.getExpire(key, TimeUnit.MILLISECONDS))
                                .isBetween(1L, 1400L));
                long beforeHit = template.getExpire(key, TimeUnit.MILLISECONDS);
                assertThat(service.getAvailability(EVENT))
                    .usingRecursiveComparison()
                    .isEqualTo(expected);
                assertThat(template.getExpire(key, TimeUnit.MILLISECONDS)).isBetween(1L, beforeHit);
                verify(availability).getAvailability(EVENT);
                Awaitility.await()
                    .atMost(Duration.ofSeconds(3))
                    .untilAsserted(() -> assertThat(template.hasKey(key)).isFalse());
                assertThat(service.getAvailability(EVENT)).isSameAs(expected);
                verify(availability, times(2)).getAvailability(EVENT);
                assertThat(template.hasKey(oldBase + ":data:old")).isTrue();
              });
    } finally {
      connectionFactory.destroy();
    }
  }

  @Test
  void expiresBuyerOrdersAndSalesPayloadsAtTheirFixedTtls() throws Exception {
    var connectionFactory =
        new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
    connectionFactory.afterPropertiesSet();
    connectionFactory.start();
    try {
      var template = new StringRedisTemplate(connectionFactory);
      var orders = mock(OrderService.class);
      var availability = mock(AvailabilityService.class);
      var day = LocalDate.of(2026, 11, 1);
      var empty = new OrderPage(List.of(), 0, 10, 0, 0);
      var summary =
          new SalesStatisticsSummaryView(
              day,
              day,
              null,
              "Asia/Ho_Chi_Minh",
              NOW,
              Currency.VND,
              0,
              0,
              "0",
              "0",
              "0",
              List.of());
      var legacy =
          new SalesSummaryView(
              EVENT,
              "Concert",
              day,
              day,
              "Asia/Ho_Chi_Minh",
              NOW,
              Currency.VND,
              0,
              0,
              "0",
              "0",
              "0",
              List.of(),
              List.of());
      when(orders.getOrders("buyer", null, 0, 10)).thenReturn(empty);
      when(orders.getSalesStatisticsSummary(null, day, day)).thenReturn(summary);
      when(orders.getSalesSummary("owner", EVENT, day, day)).thenReturn(legacy);
      cacheContext(new RedisService(template), orders, availability)
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var mapper = context.getBean(JsonMapper.class);
                var buyerCache = context.getBean(BuyerOrdersCacheService.class);
                var reports = context.getBean(SalesStatisticsCacheService.class);
                var legacyReports = context.getBean(SalesSummaryCacheService.class);
                String oldBase = "flash-ticket:dev:booking:buyer-orders:v2:YnV5ZXI";
                template.opsForValue().set(oldBase + ":generation", "old");
                template
                    .opsForValue()
                    .set(
                        oldBase + ":data:old:state:ALL:page:0:size:10",
                        mapper.writeValueAsString(empty),
                        Duration.ofHours(24));
                assertThat(buyerCache.getOrders("buyer", null, 0, 10)).isSameAs(empty);
                assertThat(reports.getSalesStatisticsSummary(null, day, day)).isSameAs(summary);
                assertThat(legacyReports.getSalesSummary("owner", EVENT, day, day))
                    .isSameAs(legacy);
                String base = "flash-ticket:dev:booking:buyer-orders:v3:YnV5ZXI";
                String buyerKey =
                    base
                        + ":data:"
                        + template.opsForValue().get(base + ":generation")
                        + ":state:ALL:page:0:size:10";
                String reportKey =
                    "flash-ticket:dev:booking:sales-statistics:v1:summary:system:2026-11-01:2026-11-01";
                String legacyKey =
                    "flash-ticket:dev:booking:sales-summary:v1:"
                        + EVENT
                        + ":owner:2026-11-01:2026-11-01";
                assertThat(template.getExpire(buyerKey, TimeUnit.MILLISECONDS))
                    .isBetween(1L, 10000L);
                assertThat(template.getExpire(reportKey, TimeUnit.MILLISECONDS))
                    .isBetween(1L, 30000L);
                assertThat(template.getExpire(legacyKey, TimeUnit.MILLISECONDS))
                    .isBetween(1L, 30000L);
                Awaitility.await()
                    .atMost(Duration.ofSeconds(3))
                    .untilAsserted(
                        () ->
                            assertThat(template.getExpire(buyerKey, TimeUnit.MILLISECONDS))
                                .isBetween(1L, 9000L));
                long buyerBefore = template.getExpire(buyerKey, TimeUnit.MILLISECONDS);
                long reportBefore = template.getExpire(reportKey, TimeUnit.MILLISECONDS);
                long legacyBefore = template.getExpire(legacyKey, TimeUnit.MILLISECONDS);
                buyerCache.getOrders("buyer", null, 0, 10);
                reports.getSalesStatisticsSummary(null, day, day);
                legacyReports.getSalesSummary("owner", EVENT, day, day);
                assertThat(template.getExpire(buyerKey, TimeUnit.MILLISECONDS))
                    .isBetween(1L, buyerBefore);
                assertThat(template.getExpire(reportKey, TimeUnit.MILLISECONDS))
                    .isBetween(1L, reportBefore);
                assertThat(template.getExpire(legacyKey, TimeUnit.MILLISECONDS))
                    .isBetween(1L, legacyBefore);
                verify(orders).getOrders("buyer", null, 0, 10);
                verify(orders).getSalesStatisticsSummary(null, day, day);
                verify(orders).getSalesSummary("owner", EVENT, day, day);
                Awaitility.await()
                    .atMost(Duration.ofSeconds(35))
                    .untilAsserted(
                        () -> {
                          assertThat(template.hasKey(buyerKey)).isFalse();
                          assertThat(template.hasKey(reportKey)).isFalse();
                          assertThat(template.hasKey(legacyKey)).isFalse();
                        });
                buyerCache.getOrders("buyer", null, 0, 10);
                reports.getSalesStatisticsSummary(null, day, day);
                legacyReports.getSalesSummary("owner", EVENT, day, day);
                verify(orders, times(2)).getOrders("buyer", null, 0, 10);
                verify(orders, times(2)).getSalesStatisticsSummary(null, day, day);
                verify(orders, times(2)).getSalesSummary("owner", EVENT, day, day);
                assertThat(template.hasKey(base + ":generation")).isTrue();
                assertThat(template.hasKey(oldBase + ":data:old:state:ALL:page:0:size:10"))
                    .isTrue();
              });
    } finally {
      connectionFactory.destroy();
    }
  }

  private static ApplicationContextRunner cacheContext(
      RedisService redisService,
      OrderService orderService,
      AvailabilityService availabilityService) {
    return new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
        .withUserConfiguration(
            BookingJsonConfig.class,
            AvailabilityCacheService.class,
            BuyerOrdersCacheService.class,
            SalesStatisticsCacheService.class,
            SalesSummaryCacheService.class)
        .withBean(
            com.flashticket.booking_service.cache.CacheInvalidationOutbox.class,
            () -> mock(com.flashticket.booking_service.cache.CacheInvalidationOutbox.class))
        .withBean(RedisService.class, () -> redisService)
        .withBean(OrderService.class, () -> orderService)
        .withBean(AvailabilityService.class, () -> availabilityService)
        .withInitializer(
            context -> {
              context
                  .getBeanFactory()
                  .setConversionService(ApplicationConversionService.getSharedInstance());
              try {
                var path =
                    Path.of(System.getProperty("basedir", "."))
                        .resolve("src/main/resources/application.yaml");
                for (var source :
                    new YamlPropertySourceLoader().load("booking", new FileSystemResource(path))) {
                  context.getEnvironment().getPropertySources().addLast(source);
                }
              } catch (java.io.IOException failure) {
                throw new IllegalStateException(failure);
              }
            });
  }
}
