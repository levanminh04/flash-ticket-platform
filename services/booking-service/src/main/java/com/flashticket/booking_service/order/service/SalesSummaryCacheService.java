package com.flashticket.booking_service.order.service;

import com.flashticket.booking_service.dto.response.SalesSummaryView;
import com.flashticket.booking_service.redis.service.RedisService;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.Duration;
import java.time.LocalDate;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
@Slf4j
public class SalesSummaryCacheService {
  private final OrderService orderService;
  private final RedisService redisService;
  private final JsonMapper jsonMapper;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Shares Spring-managed RedisService and JsonMapper without exposing them.")
  public SalesSummaryCacheService(
      OrderService orderService, RedisService redisService, JsonMapper jsonMapper) {
    this.orderService = orderService;
    this.redisService = redisService;
    this.jsonMapper = jsonMapper;
  }

  // TTL chỉ là một phần độ cũ dữ liệu, còn phải tính snapshot và độ trễ replica.
  @Value("${booking.sales-summary-cache.ttl:PT30S}")
  private Duration cacheTtl;

  @Value("${booking.sales-summary-cache.key-prefix:flash-ticket:dev:booking:sales-summary:v1:}")
  private String keyPrefix;

  public SalesSummaryView getSalesSummary(
      String organizerSubject, UUID eventId, LocalDate from, LocalDate to) {
    if (cacheTtl.isZero() || cacheTtl.isNegative())
      return orderService.getSalesSummary(organizerSubject, eventId, from, to);

    // Key có organizer: chỉ ghi sau khi service đã kiểm ownership => organizer khác không đọc được.
    String dataKey =
        keyPrefix
            + eventId
            + ":"
            + organizerSubject
            + ":"
            + (from == null ? "-" : from)
            + ":"
            + (to == null ? "-" : to);
    try {
      String cachedJson = redisService.get(dataKey);
      if (cachedJson != null) {
        try {
          SalesSummaryView cachedSummary = jsonMapper.readValue(cachedJson, SalesSummaryView.class);
          if (cachedSummary != null) return cachedSummary;
        } catch (JacksonException exception) {
          log.warn(
              "Sales summary cache operation=decode eventId={} errorType={}",
              eventId,
              exception.getClass().getSimpleName());
        }
        // JSON hỏng thì xóa để lần sau nạp lại từ DB.
        redisService.clear(dataKey);
      }
    } catch (DataAccessException exception) {
      // Redis đọc/xóa lỗi thì dùng DB và bỏ qua bước ghi cache.
      dataKey = null;
      log.warn(
          "Sales summary cache operation=read eventId={} errorType={}",
          eventId,
          exception.getClass().getSimpleName());
    }

    // Service proxy hoàn tất transaction trước ghi cache; ambient transaction vẫn do caller giữ.
    // Lỗi nghiệp vụ đi ra ngoài, không ghi 404/400 vào cache.
    SalesSummaryView salesSummary =
        orderService.getSalesSummary(organizerSubject, eventId, from, to);
    if (dataKey != null) {
      try {
        redisService.set(dataKey, jsonMapper.writeValueAsString(salesSummary), cacheTtl);
      } catch (DataAccessException | JacksonException exception) {
        log.warn(
            "Sales summary cache operation=write eventId={} errorType={}",
            eventId,
            exception.getClass().getSimpleName());
      }
    }
    return salesSummary;
  }
}
