package com.flashticket.booking_service.cache;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "tbl_cache_invalidation_jobs", schema = "booking_schema",
    indexes = @Index(name = "idx_cache_invalidation_jobs_due",
        columnList = "next_attempt_at,created_at,id"))
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class CacheInvalidationJob {
  @Id
  @Column(name = "id", nullable = false)
  private UUID id;

  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "generation_keys", nullable = false, columnDefinition = "jsonb")
  private List<String> generationKeys;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "attempts", nullable = false)
  private int attempts;

  @Column(name = "next_attempt_at", nullable = false)
  private Instant nextAttemptAt;

  @Column(name = "last_error_code")
  private String lastErrorCode;

  @Version
  @Column(name = "row_version", nullable = false)
  private Long rowVersion;

  public static CacheInvalidationJob pending(List<String> generationKeys, Instant now) {
    var job = new CacheInvalidationJob();
    job.setId(UUID.randomUUID());
    job.setGenerationKeys(List.copyOf(new LinkedHashSet<>(generationKeys)));
    job.setCreatedAt(now);
    job.setAttempts(0);
    job.setNextAttemptAt(now);
    // Giữ version null để Spring Data nhận entity có UUID gán sẵn là INSERT.
    return job;
  }
}
