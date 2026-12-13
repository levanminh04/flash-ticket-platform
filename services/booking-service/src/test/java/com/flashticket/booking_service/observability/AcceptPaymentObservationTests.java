package com.flashticket.booking_service.observability;

import static org.assertj.core.api.Assertions.*;

import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AcceptPaymentObservationTests {
  @Test
  void measuresDeliveryAgeStagesAndErrorsWithoutChangingTheirResult() {
    var clock = new MockClock();
    var registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    try {
      var observation = new AcceptPaymentObservation(registry, true);
      observation.messageAge(Instant.ofEpochMilli(clock.wallTime()).minusSeconds(73));
      assertThat(
              observation.measure(
                  "order_lock",
                  () -> {
                    clock.add(Duration.ofMillis(40));
                    return 7;
                  }))
          .isEqualTo(7);
      var failure = new IllegalStateException("database unavailable");
      assertThatThrownBy(
              () ->
                  observation.measure(
                      "inventory_lock",
                      (Runnable)
                          () -> {
                            clock.add(Duration.ofMillis(80));
                            throw failure;
                          }))
          .isSameAs(failure);
      assertThat(
              registry
                  .get("purchase.stage.duration")
                  .tag("stage", "accept_message_age_on_delivery")
                  .timer()
                  .totalTime(TimeUnit.SECONDS))
          .isEqualTo(73);
      assertThat(
              registry
                  .get("purchase.stage.duration")
                  .tag("stage", "accept_order_lock")
                  .tag("outcome", "complete")
                  .timer()
                  .totalTime(TimeUnit.MILLISECONDS))
          .isEqualTo(40);
      assertThat(
              registry
                  .get("purchase.stage.duration")
                  .tag("stage", "accept_inventory_lock")
                  .tag("outcome", "error")
                  .timer()
                  .count())
          .isEqualTo(1);
      assertThat(
              registry.getMeters().stream()
                  .filter(m -> m.getId().getName().equals("purchase.stage.duration"))
                  .toList())
          .allSatisfy(m -> assertThat(m.getId().getTags()).hasSize(3));
    } finally {
      registry.close();
    }
  }

  @Test
  void recordsCommitOnlyAfterCompletionIncludingRollback() {
    var clock = new MockClock();
    var registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    try {
      for (int status :
          new int[] {
            TransactionSynchronization.STATUS_COMMITTED,
            TransactionSynchronization.STATUS_ROLLED_BACK,
            TransactionSynchronization.STATUS_UNKNOWN
          }) {
        TransactionSynchronizationManager.initSynchronization();
        try {
          var observation = new AcceptPaymentObservation(registry, true);
          observation.transaction();
          clock.add(Duration.ofMillis(100));
          var callback = TransactionSynchronizationManager.getSynchronizations().getFirst();
          callback.beforeCommit(false);
          clock.add(Duration.ofMillis(30));
          String outcome =
              status == TransactionSynchronization.STATUS_COMMITTED
                  ? "complete"
                  : status == TransactionSynchronization.STATUS_ROLLED_BACK
                      ? "rollback"
                      : "unknown";
          assertThat(
                  registry
                      .find("purchase.stage.duration")
                      .tag("stage", "accept_commit")
                      .tag("outcome", outcome)
                      .timer())
              .isNull();
          callback.afterCompletion(status);
          assertThat(
                  registry
                      .get("purchase.stage.duration")
                      .tag("stage", "accept_commit")
                      .tag("outcome", outcome)
                      .timer()
                      .totalTime(TimeUnit.MILLISECONDS))
              .isEqualTo(30);
          assertThat(
                  registry
                      .get("purchase.stage.duration")
                      .tag("stage", "accept_transaction_total")
                      .tag("outcome", outcome)
                      .timer()
                      .totalTime(TimeUnit.MILLISECONDS))
              .isEqualTo(130);
        } finally {
          TransactionSynchronizationManager.clearSynchronization();
        }
      }
    } finally {
      registry.close();
    }
  }

  @Test
  void disabledMetricsAndMissingTimestampsDoNotAffectProcessing() {
    var observation = new AcceptPaymentObservation(null, false);
    observation.messageAge(null);
    var enabled = new AcceptPaymentObservation(new SimpleMeterRegistry(), true);
    assertThatCode(() -> enabled.messageAge(Instant.MAX)).doesNotThrowAnyException();
    assertThatCode(() -> enabled.messageAge(Instant.MIN)).doesNotThrowAnyException();
    observation.transaction();
    assertThat(observation.measure("processing", () -> 9)).isEqualTo(9);
    var failure = new IllegalArgumentException("invalid snapshot");
    assertThatThrownBy(
            () ->
                observation.measure(
                    "processing",
                    (Runnable)
                        () -> {
                          throw failure;
                        }))
        .isSameAs(failure);
  }
}
