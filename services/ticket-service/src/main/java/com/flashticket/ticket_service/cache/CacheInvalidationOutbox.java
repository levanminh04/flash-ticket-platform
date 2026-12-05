package com.flashticket.ticket_service.cache;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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
  public List<CacheInvalidationJob> claimJobs(int limit) {
    if (limit <= 0) throw new IllegalArgumentException("Claim limit must be positive");
    var now = Instant.now();
    var dueJobs = repository.findDueForUpdate(now, Math.min(limit, 20));
    // Lease và attempt của cả nhóm commit trước mọi Redis I/O.
    for (var lockedJob : dueJobs) {
      lockedJob.setAttempts(Math.incrementExact(lockedJob.getAttempts()));
      lockedJob.setNextAttemptAt(now.plus(claimLease));
    }
    return repository.saveAll(dueJobs);
  }

  @Transactional
  public void completeJobs(Map<UUID, Integer> claimedAttempts) {
    if (claimedAttempts.isEmpty()) return;
    var lockedJobs = repository.findLockedByIdInOrderByIdAsc(List.copyOf(claimedAttempts.keySet()));
    // Chỉ xóa job còn thuộc attempt đã claim; worker cũ không xóa nghĩa vụ của lượt mới.
    repository.deleteAll(
        lockedJobs.stream()
            .filter(
                job -> Integer.valueOf(job.getAttempts()).equals(claimedAttempts.get(job.getId())))
            .toList());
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
