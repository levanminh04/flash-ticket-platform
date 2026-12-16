package com.flashticket.event_service.application;

import com.flashticket.event_service.api.EventViews;
import com.flashticket.event_service.application.event.PublicEventDataChangedEvent;
import com.flashticket.event_service.cache.CacheInvalidationOutbox;
import com.flashticket.event_service.redis.service.RedisService;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
@Slf4j
public class EventPublicCacheService {
  private final EventService eventService;
  private final RedisService redisService;
  private final JsonMapper jsonMapper;
  private final CacheInvalidationOutbox cacheInvalidationOutbox;
  // Chỉ chia sẻ lần đọc DB đang chạy trong cùng generation; luôn xóa cả khi lỗi.
  private final ConcurrentHashMap<String, CompletableFuture<Object>> inFlightPublicLoads =
      new ConcurrentHashMap<>();
  // Chỉ tái sử dụng DTO khi Redis vừa trả cùng JSON; không phục vụ dữ liệu L1 lúc Redis miss/lỗi.
  // Weight gồm key, JSON và ước lượng DTO; đây không phải giới hạn RSS của JVM.
  private final Cache<String, Map.Entry<String, Object>> decodedPublicPayloads =
      Caffeine.newBuilder()
          .maximumWeight(4 * 1024 * 1024)
          .weigher(
              (String cacheKey, Map.Entry<String, Object> payload) ->
                  (int)
                      Math.min(
                          Integer.MAX_VALUE,
                          256L + 2L * cacheKey.length() + 4L * payload.getKey().length()))
          .expireAfterAccess(Duration.ofSeconds(30))
          .build();

  @Value("${event.public-cache.enabled:true}")
  private boolean enabled;

  @Value("${event.public-cache.key-prefix:flash-ticket:dev:event:public:v1:}")
  private String keyPrefix;

  @Value("${event.public-cache.list-ttl:PT30S}")
  private Duration listTtl;

  @Value("${event.public-cache.detail-ttl:PT30S}")
  private Duration detailTtl;

  @Value("${event.public-cache.home-ttl:PT30S}")
  private Duration homeTtl;

  @Value("${event.public-cache.categories-ttl:PT5M}")
  private Duration categoriesTtl;

  @Value("${event.public-cache.venues-ttl:PT5M}")
  private Duration venuesTtl;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Shares Spring-managed services and JsonMapper without exposing them.")
  public EventPublicCacheService(
      EventService eventService,
      RedisService redisService,
      JsonMapper jsonMapper,
      CacheInvalidationOutbox cacheInvalidationOutbox) {
    this.eventService = eventService;
    this.redisService = redisService;
    this.jsonMapper = jsonMapper;
    this.cacheInvalidationOutbox = cacheInvalidationOutbox;
  }

  public EventViews.Page<?> listPublic(
      String q,
      UUID categoryId,
      LocalDate from,
      LocalDate to,
      BigDecimal maxPrice,
      String venue,
      boolean includePast,
      int size,
      String cursor,
      boolean compact,
      boolean includeSeatMap) {
    if (!enabled || listTtl.isZero() || listTtl.isNegative())
      return eventService.listPublic(
          q,
          categoryId,
          from,
          to,
          maxPrice,
          venue,
          includePast,
          size,
          cursor,
          compact,
          includeSeatMap);
    String key =
        dataKey(
            publicListCacheSuffix(
                q,
                categoryId,
                from,
                to,
                maxPrice,
                venue,
                includePast,
                size,
                cursor,
                compact,
                includeSeatMap));
    if (key != null) {
      try {
        String json = redisService.get(key);
        if (json != null) {
          try {
            var decoded = decodedPublicPayloads.getIfPresent(key);
            if (decoded != null
                && json.equals(decoded.getKey())
                && decoded.getValue() instanceof EventViews.Page<?> cached) return cached;
            EventViews.Page<?> cached =
                jsonMapper.readValue(
                    json,
                    jsonMapper
                        .getTypeFactory()
                        .constructParametricType(
                            EventViews.Page.class,
                            compact ? EventViews.PublicSearchItem.class : EventViews.Public.class));
            if (cached != null) {
              decodedPublicPayloads.put(key, Map.entry(json, cached));
              return cached;
            }
          } catch (JacksonException exception) {
            log.warn(
                "Event public cache report=list operation=decode errorType={}",
                exception.getClass().getSimpleName());
          }
          redisService.clear(key);
        }
      } catch (DataAccessException exception) {
        key = null;
        log.warn(
            "Event public cache report=list operation=read errorType={}",
            exception.getClass().getSimpleName());
      }
    }
    String loadKey = key;
    var load = key == null ? null : new CompletableFuture<Object>();
    if (load != null) {
      var pending = inFlightPublicLoads.putIfAbsent(loadKey, load);
      if (pending != null) {
        try {
          return (EventViews.Page<?>) pending.join();
        } catch (CompletionException failure) {
          if (failure.getCause() instanceof RuntimeException sourceFailure) throw sourceFailure;
          if (failure.getCause() instanceof Error sourceFailure) throw sourceFailure;
          throw failure;
        }
      }
    }
    try {
      // Request trước có thể vừa SET rồi bỏ lượt đọc đang chạy sau lần GET đầu tiên.
      if (load != null) {
        try {
          String json = redisService.get(loadKey);
          if (json != null) {
            EventViews.Page<?> cached =
                jsonMapper.readValue(
                    json,
                    jsonMapper
                        .getTypeFactory()
                        .constructParametricType(
                            EventViews.Page.class,
                            compact ? EventViews.PublicSearchItem.class : EventViews.Public.class));
            if (cached != null) {
              load.complete(cached);
              return cached;
            }
          }
        } catch (DataAccessException exception) {
          key = null;
          log.warn(
              "Event public cache report=list operation=read errorType={}",
              exception.getClass().getSimpleName());
        } catch (JacksonException exception) {
          log.warn(
              "Event public cache report=list operation=decode errorType={}",
              exception.getClass().getSimpleName());
        }
      }
      // Service proxy kết thúc transaction DB trước khi SET; lỗi DB/nghiệp vụ giữ nguyên.
      EventViews.Page<?> response =
          eventService.listPublic(
              q,
              categoryId,
              from,
              to,
              maxPrice,
              venue,
              includePast,
              size,
              cursor,
              compact,
              includeSeatMap);
      if (key != null && response != null) {
        try {
          redisService.set(key, jsonMapper.writeValueAsString(response), listTtl);
        } catch (DataAccessException | JacksonException exception) {
          log.warn(
              "Event public cache report=list operation=write errorType={}",
              exception.getClass().getSimpleName());
        }
      }
      if (load != null) load.complete(response);
      return response;
    } catch (RuntimeException | Error failure) {
      if (load != null) load.completeExceptionally(failure);
      throw failure;
    } finally {
      if (load != null) inFlightPublicLoads.remove(loadKey, load);
    }
  }

  public EventViews.Public readPublic(UUID id) {
    if (!enabled || detailTtl.isZero() || detailTtl.isNegative())
      return eventService.readPublic(id);
    String key = dataKey("detail:" + id);
    if (key != null) {
      try {
        String json = redisService.get(key);
        if (json != null) {
          try {
            EventViews.Public cached = jsonMapper.readValue(json, EventViews.Public.class);
            if (cached != null) return cached;
          } catch (JacksonException exception) {
            log.warn(
                "Event public cache report=detail operation=decode errorType={}",
                exception.getClass().getSimpleName());
          }
          redisService.clear(key);
        }
      } catch (DataAccessException exception) {
        key = null;
        log.warn(
            "Event public cache report=detail operation=read errorType={}",
            exception.getClass().getSimpleName());
      }
    }
    EventViews.Public response = eventService.readPublic(id);
    if (key != null && response != null) {
      try {
        redisService.set(key, jsonMapper.writeValueAsString(response), detailTtl);
      } catch (DataAccessException | JacksonException exception) {
        log.warn(
            "Event public cache report=detail operation=write errorType={}",
            exception.getClass().getSimpleName());
      }
    }
    return response;
  }

  public EventViews.HomeDiscovery homeDiscovery() {
    if (!enabled || homeTtl.isZero() || homeTtl.isNegative()) return eventService.homeDiscovery();
    String key = dataKey("home");
    if (key != null) {
      try {
        String json = redisService.get(key);
        if (json != null) {
          try {
            var decoded = decodedPublicPayloads.getIfPresent(key);
            if (decoded != null
                && json.equals(decoded.getKey())
                && decoded.getValue() instanceof EventViews.HomeDiscovery cached) return cached;
            // HomeCard bỏ field null khi serialize; chỉ reader cache này cho phép field bị lược.
            EventViews.HomeDiscovery cached =
                jsonMapper
                    .readerFor(EventViews.HomeDiscovery.class)
                    .without(
                        tools.jackson.databind.DeserializationFeature
                            .FAIL_ON_MISSING_CREATOR_PROPERTIES)
                    .readValue(json);
            if (cached != null) {
              decodedPublicPayloads.put(key, Map.entry(json, cached));
              return cached;
            }
          } catch (JacksonException exception) {
            log.warn(
                "Event public cache report=home operation=decode errorType={}",
                exception.getClass().getSimpleName());
          }
          redisService.clear(key);
        }
      } catch (DataAccessException exception) {
        key = null;
        log.warn(
            "Event public cache report=home operation=read errorType={}",
            exception.getClass().getSimpleName());
      }
    }
    String loadKey = key;
    var load = key == null ? null : new CompletableFuture<Object>();
    if (load != null) {
      var pending = inFlightPublicLoads.putIfAbsent(loadKey, load);
      if (pending != null) {
        try {
          return (EventViews.HomeDiscovery) pending.join();
        } catch (CompletionException failure) {
          if (failure.getCause() instanceof RuntimeException sourceFailure) throw sourceFailure;
          if (failure.getCause() instanceof Error sourceFailure) throw sourceFailure;
          throw failure;
        }
      }
    }
    try {
      if (load != null) {
        try {
          String json = redisService.get(loadKey);
          if (json != null) {
            EventViews.HomeDiscovery cached =
                jsonMapper
                    .readerFor(EventViews.HomeDiscovery.class)
                    .without(
                        tools.jackson.databind.DeserializationFeature
                            .FAIL_ON_MISSING_CREATOR_PROPERTIES)
                    .readValue(json);
            if (cached != null) {
              load.complete(cached);
              return cached;
            }
          }
        } catch (DataAccessException exception) {
          key = null;
          log.warn(
              "Event public cache report=home operation=read errorType={}",
              exception.getClass().getSimpleName());
        } catch (JacksonException exception) {
          log.warn(
              "Event public cache report=home operation=decode errorType={}",
              exception.getClass().getSimpleName());
        }
      }
      EventViews.HomeDiscovery response = eventService.homeDiscovery();
      if (key != null && response != null) {
        try {
          redisService.set(key, jsonMapper.writeValueAsString(response), homeTtl);
        } catch (DataAccessException | JacksonException exception) {
          log.warn(
              "Event public cache report=home operation=write errorType={}",
              exception.getClass().getSimpleName());
        }
      }
      if (load != null) load.complete(response);
      return response;
    } catch (RuntimeException | Error failure) {
      if (load != null) load.completeExceptionally(failure);
      throw failure;
    } finally {
      if (load != null) inFlightPublicLoads.remove(loadKey, load);
    }
  }

  public List<EventViews.Lookup> categories() {
    if (!enabled || categoriesTtl.isZero() || categoriesTtl.isNegative())
      return eventService.categories();
    String key = dataKey("categories");
    if (key != null) {
      try {
        String json = redisService.get(key);
        if (json != null) {
          try {
            List<EventViews.Lookup> cached =
                jsonMapper.readValue(
                    json,
                    jsonMapper
                        .getTypeFactory()
                        .constructCollectionType(List.class, EventViews.Lookup.class));
            if (cached != null) return cached;
          } catch (JacksonException exception) {
            log.warn(
                "Event public cache report=categories operation=decode errorType={}",
                exception.getClass().getSimpleName());
          }
          redisService.clear(key);
        }
      } catch (DataAccessException exception) {
        key = null;
        log.warn(
            "Event public cache report=categories operation=read errorType={}",
            exception.getClass().getSimpleName());
      }
    }
    List<EventViews.Lookup> response = eventService.categories();
    if (key != null && response != null) {
      try {
        redisService.set(key, jsonMapper.writeValueAsString(response), categoriesTtl);
      } catch (DataAccessException | JacksonException exception) {
        log.warn(
            "Event public cache report=categories operation=write errorType={}",
            exception.getClass().getSimpleName());
      }
    }
    return response;
  }

  public List<EventViews.Venue> venues() {
    if (!enabled || venuesTtl.isZero() || venuesTtl.isNegative()) return eventService.venues();
    String key = dataKey("venues");
    if (key != null) {
      try {
        String json = redisService.get(key);
        if (json != null) {
          try {
            List<EventViews.Venue> cached =
                jsonMapper.readValue(
                    json,
                    jsonMapper
                        .getTypeFactory()
                        .constructCollectionType(List.class, EventViews.Venue.class));
            if (cached != null) return cached;
          } catch (JacksonException exception) {
            log.warn(
                "Event public cache report=venues operation=decode errorType={}",
                exception.getClass().getSimpleName());
          }
          redisService.clear(key);
        }
      } catch (DataAccessException exception) {
        key = null;
        log.warn(
            "Event public cache report=venues operation=read errorType={}",
            exception.getClass().getSimpleName());
      }
    }
    List<EventViews.Venue> response = eventService.venues();
    if (key != null && response != null) {
      try {
        redisService.set(key, jsonMapper.writeValueAsString(response), venuesTtl);
      } catch (DataAccessException | JacksonException exception) {
        log.warn(
            "Event public cache report=venues operation=write errorType={}",
            exception.getClass().getSimpleName());
      }
    }
    return response;
  }

  private String publicListCacheSuffix(
      String q,
      UUID categoryId,
      LocalDate from,
      LocalDate to,
      BigDecimal maxPrice,
      String venue,
      boolean includePast,
      int size,
      String cursor,
      boolean compact,
      boolean includeSeatMap) {
    try {
      byte[] tuple =
          jsonMapper.writeValueAsBytes(
              Arrays.asList(
                  q,
                  categoryId == null ? null : categoryId.toString(),
                  from == null ? null : from.toString(),
                  to == null ? null : to.toString(),
                  maxPrice == null ? null : maxPrice.toPlainString(),
                  venue,
                  includePast,
                  size,
                  cursor,
                  compact,
                  includeSeatMap));
      // Giới hạn admission cache, không đổi validation/HTTP contract của request lớn.
      if (tuple.length > 2048) return null;
      return "list:" + Base64.getUrlEncoder().withoutPadding().encodeToString(tuple);
    } catch (JacksonException exception) {
      log.warn(
          "Event public cache report=list operation=key errorType={}",
          exception.getClass().getSimpleName());
      return null;
    }
  }

  private String dataKey(String suffix) {
    if (suffix == null) return null;
    try {
      String generationKey = keyPrefix + "generation";
      String generation = redisService.get(generationKey);
      if (generation == null) {
        redisService.setIfAbsent(generationKey, UUID.randomUUID().toString());
        generation = redisService.get(generationKey);
      }
      // Giữ token trước DB: reader cũ chỉ được SET namespace cũ sau invalidate.
      return generation == null ? null : keyPrefix + "data:" + generation + ":" + suffix;
    } catch (DataAccessException exception) {
      log.warn(
          "Event public cache operation=generation errorType={}",
          exception.getClass().getSimpleName());
      return null;
    }
  }

  @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = false)
  public void enqueuePublicCacheInvalidation(PublicEventDataChangedEvent event) {
    if (!enabled) return;
    cacheInvalidationOutbox.enqueue(List.of(keyPrefix + "generation"));
  }
}
