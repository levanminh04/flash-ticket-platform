package com.flashticket.booking_service.availability.service;

import com.flashticket.booking_service.availability.repository.EventSalesSnapshotRepository;
import com.flashticket.booking_service.dto.snapshot.CachedSalesConfiguration;
import com.flashticket.booking_service.dto.snapshot.PurchaseEventDetails;
import com.flashticket.booking_service.dto.snapshot.SalesConfiguration;
import com.flashticket.booking_service.exception.BusinessException;
import com.flashticket.booking_service.exception.ErrorCode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class SalesConfigurationCacheService {
  private final EventSalesSnapshotRepository eventSalesSnapshotRepository;
  private final JsonMapper jsonMapper;

  @Value("${booking.sales-config-cache.max-entries}")
  private long maxEntries;

  @Value("${booking.sales-config-cache.ttl}")
  private Duration ttl;

  private Cache<String, CachedSalesConfiguration> configurations;
  private Cache<String, PurchaseEventDetails> purchaseDetails;

  @PostConstruct
  public void initializeCache() {
    configurations = Caffeine.newBuilder().maximumSize(maxEntries).expireAfterAccess(ttl).build();
    purchaseDetails = Caffeine.newBuilder().maximumSize(maxEntries).expireAfterAccess(ttl).build();
  }

  @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = BusinessException.class)
  public CachedSalesConfiguration getConfiguration(UUID eventId, long sourceConfigVersion) {
    // Caller đã khóa metadata trong cùng transaction; version và payload không đổi giữa hai lần
    // đọc.
    String key = eventId + ":" + sourceConfigVersion;
    return configurations.get(key, ignored -> loadConfiguration(eventId, sourceConfigVersion));
  }

  // Caller phân xử lỗi cấu hình sau khi khóa order; replay snapshot cũ không cần cấu hình này.
  @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = BusinessException.class)
  public PurchaseEventDetails getPurchaseDetails(UUID eventId, long sourceConfigVersion) {
    // Caller vẫn giữ READ lock metadata; cache chỉ lưu thông tin theo version bất biến.
    String key = eventId + ":" + sourceConfigVersion;
    return purchaseDetails.get(key, ignored -> loadPurchaseDetails(eventId, sourceConfigVersion));
  }

  private PurchaseEventDetails loadPurchaseDetails(UUID eventId, long sourceConfigVersion) {
    var cached = configurations.getIfPresent(eventId + ":" + sourceConfigVersion);
    if (cached != null) {
      var configuration = cached.getConfiguration();
      return new PurchaseEventDetails(
          configuration.eventId(),
          configuration.sourceConfigVersion(),
          configuration.mode(),
          configuration.eventTitle(),
          configuration.eventStartsAt(),
          configuration.eventEndsAt(),
          configuration.venueName());
    }
    var json =
        eventSalesSnapshotRepository
            .findPurchaseDetailsJsonByEventIdAndSourceConfigVersion(eventId, sourceConfigVersion)
            .orElseThrow(() -> new BusinessException(ErrorCode.CONFIG_NOT_READY));
    try {
      return jsonMapper.readValue(json, PurchaseEventDetails.class);
    } catch (JacksonException ex) {
      throw new BusinessException(ErrorCode.CONFIG_NOT_READY);
    }
  }

  private CachedSalesConfiguration loadConfiguration(UUID eventId, long sourceConfigVersion) {
    var storedConfiguration =
        eventSalesSnapshotRepository
            .findConfigurationByEventIdAndSourceConfigVersion(eventId, sourceConfigVersion)
            .orElseThrow(() -> new BusinessException(ErrorCode.CONFIG_NOT_READY));
    // Repository trả Object để Spring Data không viết lại query thành constructor DTO.
    var configuration = jsonMapper.convertValue(storedConfiguration, SalesConfiguration.class);
    return CachedSalesConfiguration.fromConfiguration(configuration);
  }
}
