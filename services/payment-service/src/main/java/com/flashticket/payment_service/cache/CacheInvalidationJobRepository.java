package com.flashticket.payment_service.cache;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CacheInvalidationJobRepository extends JpaRepository<CacheInvalidationJob, UUID> {
  @Query(
      value =
          """
      select j.* from payment_schema.tbl_cache_invalidation_jobs j
      where j.next_attempt_at <= :now
      order by j.next_attempt_at, j.created_at, j.id
      limit :limit
      for update of j skip locked
      """,
      nativeQuery = true)
  List<CacheInvalidationJob> findDueForUpdate(@Param("now") Instant now, @Param("limit") int limit);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select j from CacheInvalidationJob j where j.id = :id")
  Optional<CacheInvalidationJob> findLockedById(@Param("id") UUID id);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select j from CacheInvalidationJob j where j.id in :ids order by j.id")
  List<CacheInvalidationJob> findLockedByIdInOrderByIdAsc(@Param("ids") List<UUID> ids);
  @org.springframework.data.jpa.repository.Modifying
  @Query(value = """
      delete from payment_schema.tbl_cache_invalidation_jobs j
      using jsonb_to_recordset(cast(:claimsJson as jsonb)) as c(id uuid, attempts integer)
      where j.id = c.id and j.attempts = c.attempts
      """, nativeQuery = true)
  int deleteClaimedJobs(@Param("claimsJson") String claimsJson);
  @Query(value = """
      WITH due AS MATERIALIZED (
        SELECT id FROM payment_schema.tbl_cache_invalidation_jobs
        WHERE next_attempt_at<=:now ORDER BY next_attempt_at,created_at,id
        LIMIT :limit FOR UPDATE SKIP LOCKED
      ), claimed AS (
        UPDATE payment_schema.tbl_cache_invalidation_jobs j
        SET attempts=j.attempts+1,next_attempt_at=:leaseUntil,row_version=j.row_version+1
        WHERE j.id=ANY(ARRAY(SELECT id FROM due)) RETURNING j.*
      ) SELECT * FROM claimed
      """, nativeQuery = true)
  List<CacheInvalidationJob> claimDueJobs(@Param("limit") int limit,
      @Param("now") Instant now, @Param("leaseUntil") Instant leaseUntil);
}
