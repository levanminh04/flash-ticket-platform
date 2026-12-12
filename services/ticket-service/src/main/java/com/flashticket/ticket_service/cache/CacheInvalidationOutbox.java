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
  private final tools.jackson.databind.json.JsonMapper jsonMapper;

  private record PendingInvalidation(java.util.LinkedHashSet<String> generationKeys,
      Instant createdAt, CacheInvalidationJobRepository repository)
      implements org.springframework.transaction.support.TransactionSynchronization {
    @Override
    public void beforeCommit(boolean readOnly) {
      // Job commit cùng mutation; lỗi ghi job phải rollback nghiệp vụ.
      repository.save(CacheInvalidationJob.pending(List.copyOf(generationKeys), createdAt));
    }
  }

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
    // Synchronizations thuộc TX hiện tại; REQUIRES_NEW không dùng chung job của TX ngoài.
    for (var synchronization : org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()) {
      if (synchronization instanceof PendingInvalidation pending) {
        pending.generationKeys().addAll(generationKeys);
        return;
      }
    }

    org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
        new PendingInvalidation(new java.util.LinkedHashSet<>(generationKeys), Instant.now(), repository));
  }

  @Transactional
  public List<CacheInvalidationJob> claimJobs(int limit) {
    if (limit <= 0) throw new IllegalArgumentException("Claim limit must be positive");
    var now = Instant.now();
    return repository.claimDueJobs(Math.min(limit, 100), now, now.plus(claimLease));
  }

  @Transactional
  public void completeJobs(Map<UUID, Integer> claimedAttempts) {
    if (claimedAttempts.isEmpty()) return;
    var claims = claimedAttempts.entrySet().stream()
        .map(entry -> Map.of("id", entry.getKey().toString(), "attempts", entry.getValue()))
        .toList();
    // Worker cũ chỉ xóa row còn đúng attempt đã xử lý đủ Redis targets.
    repository.deleteClaimedJobs(jsonMapper.writeValueAsString(claims));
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
