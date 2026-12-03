package com.flashticket.user_service.service;

import com.flashticket.user_service.domain.UserModels.PublicOrganizer;
import com.flashticket.user_service.persistence.UserStore;
import com.flashticket.user_service.redis.service.RedisService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
@Slf4j
public class PublicOrganizerCacheService {
  private final UserStore store;
  private final RedisService redisService;
  private final JsonMapper jsonMapper;

  @Value("${user.public-organizer-cache.ttl}")
  private Duration cacheTtl;

  @Value("${user.public-organizer-cache.key-prefix}")
  private String keyPrefix;

  public PublicOrganizer getPublicOrganizer(String organizerSubject) {
    if (cacheTtl.isZero() || cacheTtl.isNegative()) return store.publicOrganizer(organizerSubject);

    String cachedJson;
    try {
      cachedJson = redisService.get(organizerKey(organizerSubject));
    } catch (DataAccessException ex) {
      // Redis đọc lỗi thì đi DB và không thử ghi cache thêm trong request này.
      log.warn("operation=organizer-cache-get errorType={}", ex.getClass().getSimpleName());
      return store.publicOrganizer(organizerSubject);
    }
    PublicOrganizer cachedOrganizer = decodeOrganizer(cachedJson);
    if (cachedOrganizer != null) return cachedOrganizer;

    PublicOrganizer loadedOrganizer = store.publicOrganizer(organizerSubject);
    try {
      cacheOrganizer(loadedOrganizer);
    } catch (DataAccessException ex) {
      log.warn("operation=organizer-cache-set errorType={}", ex.getClass().getSimpleName());
    }
    return loadedOrganizer;
  }

  public List<PublicOrganizer> getPublicOrganizers(List<String> subjects) {
    List<String> cleanSubjects = UserStore.sanitizeIds(subjects);
    if (cleanSubjects.isEmpty()) return List.of();
    if (cacheTtl.isZero() || cacheTtl.isNegative()) return store.publicOrganizers(cleanSubjects);

    List<String> keys = new ArrayList<>();
    for (String subject : cleanSubjects) keys.add(organizerKey(subject));
    List<String> cachedJsonValues;
    try {
      cachedJsonValues = redisService.multiGet(keys);
    } catch (DataAccessException ex) {
      log.warn("operation=organizer-cache-mget errorType={}", ex.getClass().getSimpleName());
      return store.publicOrganizers(cleanSubjects);
    }

    Map<String, PublicOrganizer> organizersBySubject = new HashMap<>();
    List<String> missingSubjects = new ArrayList<>();
    for (int index = 0; index < cleanSubjects.size(); index++) {
      String subject = cleanSubjects.get(index);
      String cachedJson = cachedJsonValues == null ? null : cachedJsonValues.get(index);
      PublicOrganizer cachedOrganizer = decodeOrganizer(cachedJson);
      if (cachedOrganizer == null) missingSubjects.add(subject);
      else organizersBySubject.put(subject, cachedOrganizer);
    }

    if (!missingSubjects.isEmpty()) {
      // Chỉ nạp phần thiếu bằng một batch DB, không query riêng từng organizer.
      List<PublicOrganizer> loadedOrganizers = store.publicOrganizers(missingSubjects);
      for (PublicOrganizer organizer : loadedOrganizers) {
        organizersBySubject.put(organizer.organizerSubject(), organizer);
      }
      try {
        for (PublicOrganizer organizer : loadedOrganizers) cacheOrganizer(organizer);
      } catch (DataAccessException ex) {
        // Dừng cả đợt ghi khi Redis lỗi để không cộng dồn timeout của các entry còn lại.
        log.warn("operation=organizer-cache-batch-set errorType={}", ex.getClass().getSimpleName());
      }
    }

    List<PublicOrganizer> result = new ArrayList<>();
    for (String subject : cleanSubjects) {
      PublicOrganizer organizer = organizersBySubject.get(subject);
      if (organizer != null) result.add(organizer);
    }
    return List.copyOf(result);
  }

  public List<PublicOrganizer> getFeaturedOrganizers(int limit) {
    if (cacheTtl.isZero() || cacheTtl.isNegative()) return store.featuredOrganizers(limit);

    String key = keyPrefix + "featured:" + limit;
    String cachedJson;
    try {
      cachedJson = redisService.get(key);
    } catch (DataAccessException ex) {
      log.warn("operation=featured-cache-get errorType={}", ex.getClass().getSimpleName());
      return store.featuredOrganizers(limit);
    }
    if (cachedJson != null) {
      try {
        List<PublicOrganizer> cachedOrganizers =
            jsonMapper.readValue(
                cachedJson,
                jsonMapper
                    .getTypeFactory()
                    .constructCollectionType(List.class, PublicOrganizer.class));
        if (cachedOrganizers != null) return List.copyOf(cachedOrganizers);
      } catch (JacksonException ex) {
        log.warn("operation=featured-cache-decode errorType={}", ex.getClass().getSimpleName());
      }
    }

    List<PublicOrganizer> loadedOrganizers = store.featuredOrganizers(limit);
    try {
      redisService.set(key, jsonMapper.writeValueAsString(loadedOrganizers), cacheTtl);
    } catch (JacksonException | DataAccessException ex) {
      log.warn("operation=featured-cache-set errorType={}", ex.getClass().getSimpleName());
    }
    return loadedOrganizers;
  }

  public void invalidateOrganizer(String organizerSubject) {
    if (cacheTtl.isZero() || cacheTtl.isNegative()) return;

    List<String> keys = new ArrayList<>();
    keys.add(organizerKey(organizerSubject));
    for (int limit = 1; limit <= 20; limit++) keys.add(keyPrefix + "featured:" + limit);
    try {
      redisService.clear(keys);
    } catch (DataAccessException ex) {
      // Ghi DB đã thành công; Redis lỗi không được biến kết quả đó thành lỗi giả.
      log.warn("operation=organizer-cache-invalidate errorType={}", ex.getClass().getSimpleName());
    }
  }

  private String organizerKey(String organizerSubject) {
    return keyPrefix
        + "organizer:"
        + Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(organizerSubject.getBytes(StandardCharsets.UTF_8));
  }

  private PublicOrganizer decodeOrganizer(String json) {
    if (json == null) return null;
    try {
      return jsonMapper.readValue(json, PublicOrganizer.class);
    } catch (JacksonException ex) {
      log.warn("operation=organizer-cache-decode errorType={}", ex.getClass().getSimpleName());
      return null;
    }
  }

  private void cacheOrganizer(PublicOrganizer organizer) {
    try {
      redisService.set(
          organizerKey(organizer.organizerSubject()),
          jsonMapper.writeValueAsString(organizer),
          cacheTtl);
    } catch (JacksonException ex) {
      // Chỉ bỏ DTO không serialize được; lỗi Redis để caller dừng đợt ghi cache.
      log.warn("operation=organizer-cache-encode errorType={}", ex.getClass().getSimpleName());
    }
  }
}
