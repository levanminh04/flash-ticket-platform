package com.flashticket.ticket_service.application;

import com.flashticket.ticket_service.application.event.BuyerTicketsChangedEvent;
import com.flashticket.ticket_service.redis.service.RedisService;
import com.flashticket.ticket_service.web.TicketOperations;
import com.flashticket.ticket_service.web.TicketViews;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(prefix = "ticket.features", name = "business-enabled", havingValue = "true")
public class TicketListCacheService {
  private final TicketOperations operations;
  private final RedisService redisService;
  private final JsonMapper jsonMapper;

  @Value("${ticket.buyer-tickets-cache.ttl:PT10S}")
  private Duration cacheTtl;

  @Value("${ticket.buyer-tickets-cache.key-prefix:flash-ticket:dev:ticket:buyer-tickets:v1:}")
  private String keyPrefix;

  public TicketViews.TicketList listTickets(UUID orderId, String buyerSubject) {
    // Giữ guard cũ; không dùng cache bên trong transaction có thể chứa dữ liệu chưa commit.
    if (buyerSubject == null
        || buyerSubject.isBlank()
        || cacheTtl.isZero()
        || cacheTtl.isNegative()
        || TransactionSynchronizationManager.isActualTransactionActive()) {
      return operations.listTickets(orderId, buyerSubject);
    }
    String buyerKey =
        keyPrefix
            + Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(buyerSubject.getBytes(StandardCharsets.UTF_8));
    String generationKey = buyerKey + ":generation";
    String dataKey = null;
    try {
      String generation = redisService.get(generationKey);
      if (generation == null) {
        // SET NX có thể thua request khác; phải đọc token thực sự đang được dùng.
        redisService.setIfAbsent(generationKey, UUID.randomUUID().toString());
        generation = redisService.get(generationKey);
      }
      if (generation != null) {
        dataKey = buyerKey + ":data:" + generation + ":order:" + orderId;
        String cachedJson = redisService.get(dataKey);
        if (cachedJson != null) {
          try {
            var cachedTickets = jsonMapper.readValue(cachedJson, TicketViews.TicketList.class);
            if (cachedTickets != null) return cachedTickets;
          } catch (JacksonException exception) {
            log.warn(
                "Buyer tickets cache operation=decode errorType={}",
                exception.getClass().getSimpleName());
          }
          redisService.clear(dataKey);
        }
      }
    } catch (DataAccessException exception) {
      // Redis đọc/xóa lỗi thì bỏ lần ghi để không chờ timeout thêm; lỗi DB vẫn đi ra ngoài.
      dataKey = null;
      log.warn(
          "Buyer tickets cache operation=read errorType={}", exception.getClass().getSimpleName());
    }
    // Gọi service proxy để owner/counts và transaction RR kết thúc trước khi ghi Redis.
    var tickets = operations.listTickets(orderId, buyerSubject);
    if (dataKey != null && tickets != null) {
      try {
        // Reader cũ chỉ ghi generation lấy trước DB, không nạp lại namespace mới sau invalidate.
        redisService.set(dataKey, jsonMapper.writeValueAsString(tickets), cacheTtl);
      } catch (DataAccessException | JacksonException exception) {
        log.warn(
            "Buyer tickets cache operation=write errorType={}",
            exception.getClass().getSimpleName());
      }
    }
    return tickets;
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = false)
  public void invalidateBuyerTicketsCache(BuyerTicketsChangedEvent event) {
    if (cacheTtl.isZero() || cacheTtl.isNegative()) return;
    String buyerKey =
        keyPrefix
            + Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(event.getBuyerSubject().getBytes(StandardCharsets.UTF_8));
    try {
      redisService.set(buyerKey + ":generation", UUID.randomUUID().toString());
    } catch (DataAccessException exception) {
      // DB đã commit; không báo như nghiệp vụ thất bại chỉ vì Redis không đổi được generation.
      log.warn(
          "Buyer tickets cache operation=invalidate errorType={}",
          exception.getClass().getSimpleName());
    }
  }
}
