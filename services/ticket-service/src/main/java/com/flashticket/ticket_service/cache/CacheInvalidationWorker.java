package com.flashticket.ticket_service.cache;

import com.flashticket.ticket_service.redis.service.RedisService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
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

  @Value("${cache.invalidation-outbox.claim-lease:PT30S}")
  private Duration claimLease;

  @Value("${spring.data.redis.timeout:PT0.2S}")
  private Duration redisCommandTimeout;

  @Value("${cache.invalidation-outbox.idle-backoff-max:PT1S}")
  private Duration idleBackoffMax = Duration.ofSeconds(1);

  @Value("${cache.invalidation-outbox.error-cooldown:PT1S}")
  private Duration errorCooldown = Duration.ofSeconds(1);

  private long nextPollAtNanos;
  private int emptyPollStep;

  @PostConstruct
  public void validateConfiguration() {
    if (idleBackoffMax.compareTo(Duration.ofMillis(100)) < 0
        || errorCooldown.compareTo(Duration.ofSeconds(1)) < 0)
      throw new IllegalArgumentException("Invalid invalidation backoff configuration");
    if (batchSize <= 0) {
      throw new IllegalArgumentException("cache.invalidation-outbox.batch-size must be positive");
    }
    if (!claimLease.isPositive()
        || !redisCommandTimeout.isPositive()
        || redisCommandTimeout.compareTo(claimLease.dividedBy(2)) >= 0) {
      throw new IllegalArgumentException(
          "Redis command timeout must be positive and below half the claim lease");
    }
  }

  @Scheduled(fixedDelayString = "${cache.invalidation-outbox.poll-interval:PT0.2S}")
  @Transactional(propagation = Propagation.NEVER)
  public void dispatchInvalidations() {
    if (!workerEnabled
        || Thread.currentThread().isInterrupted()
        || !inFlight.compareAndSet(false, true)) return;
    // Đọc state sau CAS để scheduler không đua với executor.
    if (emptyPollStep != 0 && System.nanoTime() - nextPollAtNanos < 0) {
      inFlight.set(false);
      return;
    }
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
      emptyPollStep = -1;
      nextPollAtNanos = System.nanoTime() + errorCooldown.toNanos();
      inFlight.set(false);
      log.warn("Cache invalidation dispatch errorType={}", exception.getClass().getSimpleName());
    }
  }

  private void processDueInvalidations() {
    if (Thread.currentThread().isInterrupted()) return;
    long startedAt = System.nanoTime();
    // Trừ timeout thay vì cộng elapsed để tránh tràn phép cộng thời gian.
    long latestCommandStart = claimLease.dividedBy(2).minus(redisCommandTimeout).toNanos();
    List<CacheInvalidationJob> claimedJobs;
    try {
      // Proxy commit lease của cả nhóm trước Redis; không giữ connection khi SET.
      claimedJobs = outbox.claimJobs(Math.min(batchSize, 100));
    } catch (RuntimeException exception) {
      emptyPollStep = -1;
      nextPollAtNanos = System.nanoTime() + errorCooldown.toNanos();
      log.warn(
          "Cache invalidation operation=claim errorType={}", exception.getClass().getSimpleName());
      return;
    }
    if (claimedJobs.isEmpty()) {
      emptyPollStep = Math.min(4, Math.max(0, emptyPollStep) + 1);
      long delayMillis =
          switch (emptyPollStep) {
            case 1 -> 100L;
            case 2 -> 250L;
            case 3 -> 500L;
            default -> 1000L;
          };
      nextPollAtNanos =
          System.nanoTime()
              + Math.min(Duration.ofMillis(delayMillis).toNanos(), idleBackoffMax.toNanos());
      return;
    }
    emptyPollStep = 0;
    var completedAttempts = new LinkedHashMap<UUID, Integer>();
    var failedJobs = new LinkedHashMap<UUID, String>();
    var outcomeByGenerationKey = new LinkedHashMap<String, String>();
    boolean budgetExhausted = false;
    for (var claimedJob : claimedJobs) {
      if (Thread.currentThread().isInterrupted()) return;
      String errorCode = null;
      for (String generationKey : claimedJob.getGenerationKeys()) {
        if (Thread.currentThread().isInterrupted()) return;
        // Chỉ dùng outcome của đúng wave đã claim, không ghi Redis lặp cùng key.
        if (outcomeByGenerationKey.containsKey(generationKey)) {
          var previousError = outcomeByGenerationKey.get(generationKey);
          if (previousError != null) errorCode = previousError;
          continue;
        }
        if (System.nanoTime() - startedAt >= latestCommandStart) {
          budgetExhausted = true;
          break;
        }
        try {
          // Retry luôn đổi token; không hồi sinh namespace có payload cũ.
          redisService.set(generationKey, UUID.randomUUID().toString());
          outcomeByGenerationKey.put(generationKey, null);
        } catch (DataAccessException exception) {
          errorCode = "REDIS_UNAVAILABLE";
          outcomeByGenerationKey.put(generationKey, errorCode);
          log.warn(
              "Cache invalidation jobId={} attempt={} errorCode={} errorType={}",
              claimedJob.getId(),
              claimedJob.getAttempts(),
              errorCode,
              exception.getClass().getSimpleName());
        } catch (RuntimeException exception) {
          errorCode = "CACHE_INVALIDATION_FAILED";
          outcomeByGenerationKey.put(generationKey, errorCode);
          log.warn(
              "Cache invalidation jobId={} attempt={} errorCode={} errorType={}",
              claimedJob.getId(),
              claimedJob.getAttempts(),
              errorCode,
              exception.getClass().getSimpleName());
        }
      }
      // Job dở dang giữ lease để retry đủ targets, không được complete.
      if (budgetExhausted) break;
      if (errorCode == null) completedAttempts.put(claimedJob.getId(), claimedJob.getAttempts());
      else failedJobs.put(claimedJob.getId(), errorCode);
    }
    if (Thread.currentThread().isInterrupted()) return;
    try {
      if (!completedAttempts.isEmpty()) outbox.completeJobs(completedAttempts);
    } catch (RuntimeException exception) {
      emptyPollStep = -1;
      nextPollAtNanos = System.nanoTime() + errorCooldown.toNanos();
      // Finalize lỗi rollback cả nhóm; để lease phục hồi, không gán lỗi cho Redis.
      log.warn(
          "Cache invalidation operation=complete errorType={}",
          exception.getClass().getSimpleName());
      return;
    }
    for (var claimedJob : claimedJobs) {
      if (Thread.currentThread().isInterrupted()) return;
      var errorCode = failedJobs.get(claimedJob.getId());
      if (errorCode == null) continue;
      try {
        outbox.rescheduleJob(claimedJob.getId(), claimedJob.getAttempts(), errorCode);
      } catch (RuntimeException exception) {
        emptyPollStep = -1;
        nextPollAtNanos = System.nanoTime() + errorCooldown.toNanos();
        log.warn(
            "Cache invalidation operation=reschedule jobId={} attempt={} errorType={}",
            claimedJob.getId(),
            claimedJob.getAttempts(),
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
