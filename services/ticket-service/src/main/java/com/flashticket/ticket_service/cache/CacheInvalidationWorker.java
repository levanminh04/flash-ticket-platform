package com.flashticket.ticket_service.cache;

import com.flashticket.ticket_service.redis.service.RedisService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(prefix = "ticket.features", name = "business-enabled", havingValue = "true")
public class CacheInvalidationWorker {
  private final CacheInvalidationOutbox outbox;
  private final RedisService redisService;
  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(
          Thread.ofPlatform().name("ticket-cache-invalidation-", 0).factory());
  private final AtomicBoolean inFlight = new AtomicBoolean();

  @Value("${cache.invalidation-outbox.worker-enabled:true}")
  private boolean workerEnabled;

  @Value("${cache.invalidation-outbox.batch-size:20}")
  private int batchSize;

  @PostConstruct
  public void validateConfiguration() {
    if (batchSize <= 0) {
      throw new IllegalArgumentException("cache.invalidation-outbox.batch-size must be positive");
    }
  }

  @Scheduled(fixedDelayString = "${cache.invalidation-outbox.poll-interval:PT0.2S}")
  @Transactional(propagation = Propagation.NEVER)
  public void dispatchInvalidations() {
    if (!workerEnabled || !inFlight.compareAndSet(false, true)) return;
    try {
      // CAS bao cả task queued/running; không đưa I/O về scheduler khi executor bận.
      executor.submit(
          () -> {
            try {
              processDueInvalidations();
            } finally {
              inFlight.set(false);
            }
          });
    } catch (RejectedExecutionException exception) {
      inFlight.set(false);
      log.warn("Cache invalidation dispatch errorType={}", exception.getClass().getSimpleName());
    }
  }

  private void processDueInvalidations() {
    for (int processed = 0; processed < batchSize; processed++) {
      if (Thread.currentThread().isInterrupted()) return;
      UUID jobId = null;
      int claimedAttempt = 0;
      try {
        // Gọi proxy: claim commit/cleanup xong mới bắt đầu Redis trên thread không TX.
        var claimedJob = outbox.claimNextJob();
        if (claimedJob == null) return;
        jobId = claimedJob.getId();
        claimedAttempt = claimedJob.getAttempts();
        String errorCode = null;
        for (String generationKey : claimedJob.getGenerationKeys()) {
          if (Thread.currentThread().isInterrupted()) return;
          try {
            // Retry luôn sinh token mới, không hồi sinh namespace đã có payload cũ.
            redisService.set(generationKey, UUID.randomUUID().toString());
          } catch (DataAccessException exception) {
            errorCode = "REDIS_UNAVAILABLE";
            log.warn(
                "Cache invalidation jobId={} attempt={} errorCode={} errorType={}",
                jobId,
                claimedAttempt,
                errorCode,
                exception.getClass().getSimpleName());
          } catch (RuntimeException exception) {
            errorCode = "CACHE_INVALIDATION_FAILED";
            log.warn(
                "Cache invalidation jobId={} attempt={} errorCode={} errorType={}",
                jobId,
                claimedAttempt,
                errorCode,
                exception.getClass().getSimpleName());
          }
        }
        if (Thread.currentThread().isInterrupted()) return;
        if (errorCode == null) {
          outbox.completeJob(jobId, claimedAttempt);
        } else {
          // Một target lỗi vẫn thử target còn lại; giữ cả job để retry toàn bộ.
          outbox.rescheduleJob(jobId, claimedAttempt, errorCode);
        }
      } catch (RuntimeException exception) {
        // DB claim/finalize lỗi: không báo success, không retry trong TX lỗi; lease phục hồi.
        log.warn(
            "Cache invalidation jobId={} attempt={} errorCode=CACHE_INVALIDATION_FAILED errorType={}",
            jobId,
            claimedAttempt,
            exception.getClass().getSimpleName());
        return;
      }
    }
  }

  @PreDestroy
  public void close() {
    executor.shutdownNow();
  }
}
