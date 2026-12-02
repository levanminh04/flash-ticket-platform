package com.flashticket.payment_service.cache;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CacheInvalidationJobRepository extends JpaRepository<CacheInvalidationJob, UUID> {
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      """
      select j from CacheInvalidationJob j
      where j.nextAttemptAt <= :now
      order by j.nextAttemptAt, j.createdAt, j.id
      """)
  List<CacheInvalidationJob> findDueForUpdate(@Param("now") Instant now, Pageable page);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select j from CacheInvalidationJob j where j.id = :id")
  Optional<CacheInvalidationJob> findLockedById(@Param("id") UUID id);
}
