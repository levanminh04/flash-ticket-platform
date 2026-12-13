package com.flashticket.booking_service.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Bounded stage labels only: never attach order, buyer or message IDs to metrics. */
public final class AcceptPaymentObservation {
  private final MeterRegistry registry;
  private final boolean enabled;

  public AcceptPaymentObservation(MeterRegistry registry, boolean enabled) {
    this.registry = registry;
    this.enabled = enabled && registry != null;
  }

  public <T> T measure(String stage, Supplier<T> operation) {
    if (!enabled) return operation.get();
    long started = now();
    String outcome = "complete";
    try {
      return operation.get();
    } catch (RuntimeException | Error failure) {
      outcome = "error";
      throw failure;
    } finally {
      record(stage, outcome, now() - started);
    }
  }

  public void measure(String stage, Runnable operation) {
    measure(
        stage,
        () -> {
          operation.run();
          return null;
        });
  }

  /** Includes upstream outbox delay and transport, not just broker queue time. */
  public void messageAge(Instant occurredAt) {
    if (!enabled || occurredAt == null) return;
    long ageMs;
    try {
      ageMs =
          Math.max(
              0,
              Math.subtractExact(registry.config().clock().wallTime(), occurredAt.toEpochMilli()));
    } catch (ArithmeticException outsideClockRange) {
      // Diagnostic timestamps must not reject a message accepted by business validation.
      return;
    }
    record("message_age_on_delivery", "observed", TimeUnit.MILLISECONDS.toNanos(ageMs));
  }

  /** Commit includes flush and before-commit callbacks; total also covers the service body. */
  public void transaction() {
    if (!enabled || !TransactionSynchronizationManager.isSynchronizationActive()) return;
    long started = now();
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          private long commitStarted;
          private boolean committing;

          @Override
          public int getOrder() {
            return org.springframework.core.Ordered.HIGHEST_PRECEDENCE;
          }

          @Override
          public void beforeCommit(boolean readOnly) {
            committing = true;
            commitStarted = now();
          }

          @Override
          public void afterCompletion(int status) {
            String outcome =
                status == STATUS_COMMITTED
                    ? "complete"
                    : status == STATUS_ROLLED_BACK ? "rollback" : "unknown";
            if (committing) record("commit", outcome, now() - commitStarted);
            record("transaction_total", outcome, now() - started);
          }
        });
  }

  private long now() {
    return registry.config().clock().monotonicTime();
  }

  private void record(String stage, String outcome, long nanos) {
    Timer.builder("purchase.stage.duration")
        .publishPercentiles(0.95, 0.99)
        .maximumExpectedValue(Duration.ofMinutes(10))
        .tag("service", "booking")
        .tag("stage", "accept_" + stage)
        .tag("outcome", outcome)
        .register(registry)
        .record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
  }
}
