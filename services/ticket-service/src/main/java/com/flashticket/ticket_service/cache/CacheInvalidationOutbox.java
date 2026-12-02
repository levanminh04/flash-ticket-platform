package com.flashticket.ticket_service.cache;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "ticket.features", name = "business-enabled", havingValue = "true")
public class CacheInvalidationOutbox {
  private final CacheInvalidationJobRepository repository;

  @Value("${cache.invalidation-outbox.claim-lease:PT30S}")
  private Duration claimLease;

  @PostConstruct
  public void validateConfiguration() {
    if (!claimLease.isPositive()) {
      throw new IllegalArgumentException("cache.invalidation-outbox.claim-lease must be positive");
    }
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void enqueue(List<String> generationKeys) {
    if (generationKeys.isEmpty()) return;
    // Job và mutation dùng cùng TX; lỗi INSERT/flush/commit phải rollback cả hai.
    repository.save(CacheInvalidationJob.pending(generationKeys, Instant.now()));
  }

  @Transactional
  public CacheInvalidationJob claimNextJob() {
    var dueJobs = repository.findDueForUpdate(Instant.now(), PageRequest.of(0, 1));
    if (dueJobs.isEmpty()) return null;
    var lockedJob = dueJobs.getFirst();
    var now = Instant.now();
    // Worker khác có thể đã gia hạn lease trong lúc query chờ khóa.
    if (lockedJob.getNextAttemptAt().isAfter(now)) return null;
    lockedJob.setAttempts(Math.incrementExact(lockedJob.getAttempts()));
    lockedJob.setNextAttemptAt(now.plus(claimLease));
    return repository.save(lockedJob);
  }

  @Transactional
  public void completeJob(UUID id, int claimedAttempt) {
    var lockedJob = repository.findLockedById(id).orElse(null);
    // Không cho attempt hết lease xóa nghĩa vụ đang thuộc attempt mới.
    if (lockedJob == null || lockedJob.getAttempts() != claimedAttempt) return;
    repository.delete(lockedJob);
  }

  @Transactional
  public void rescheduleJob(UUID id, int claimedAttempt, String errorCode) {
    var lockedJob = repository.findLockedById(id).orElse(null);
    if (lockedJob == null || lockedJob.getAttempts() != claimedAttempt) return;
    long retrySeconds = Math.min(300L, 1L << Math.min(claimedAttempt - 1, 9));
    lockedJob.setNextAttemptAt(Instant.now().plusSeconds(retrySeconds));
    lockedJob.setLastErrorCode(errorCode);
    repository.save(lockedJob);
  }
}
