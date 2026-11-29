package com.flashticket.event_service;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.assertj.core.api.Assertions.*;

import com.flashticket.event_service.testing.RcaFaults;
import java.nio.file.*;
import java.sql.Connection;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class RcaFaultsTests {
  @TempDir Path directory;
  private final JsonMapper json = JsonMapper.builder().build();

  private MockEnvironment environment(boolean enabled) {
    var env = new MockEnvironment();
    env.setActiveProfiles("rca-test");
    env.setProperty("FT_FAULTS_ENABLED", Boolean.toString(enabled));
    env.setProperty("FT_FAULT_CONTROL_FILE", directory.resolve("control.json").toString());
    env.setProperty("FT_FAULT_AUDIT_FILE", directory.resolve("audit.jsonl").toString());
    return env;
  }

  private void control(String action, UUID target, String subject, int value, int seconds)
      throws Exception {
    Files.writeString(
        directory.resolve("control.json"),
        json.writeValueAsString(
            Map.of(
                "leaseId",
                UUID.randomUUID().toString(),
                "expiresAt",
                Instant.now().plusSeconds(seconds).toString(),
                "action",
                action,
                "targetId",
                target.toString(),
                "subject",
                subject,
                "value",
                value)));
  }

  @Test
  void disabledAndWrongProfileNeverApplyFaults() throws Exception {
    UUID target = UUID.randomUUID();
    control("http.error", target, "buyer", 0, 30);
    try (var faults =
        new RcaFaults(
            environment(false),
            json,
            new DefaultListableBeanFactory().getBeanProvider(DataSource.class))) {
      faults.http(target, "buyer");
      assertThat(faults.failIssuance(target, "buyer")).isFalse();
    }
    var env = environment(true);
    env.setActiveProfiles("production");
    assertThatThrownBy(
            () ->
                new RcaFaults(
                    env, json, new DefaultListableBeanFactory().getBeanProvider(DataSource.class)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(directory.resolve("audit.jsonl")).doesNotExist();
  }

  @Test
  void httpHookRequiresFixtureAndStopsWhenControlIsRemoved() throws Exception {
    UUID target = UUID.randomUUID();
    control("http.error", target, "buyer", 0, 30);
    try (var faults =
        new RcaFaults(
            environment(true),
            json,
            new DefaultListableBeanFactory().getBeanProvider(DataSource.class))) {
      faults.http(UUID.randomUUID(), "buyer");
      faults.http(target, "other-buyer");
      assertThatThrownBy(() -> faults.http(target, "buyer"))
          .isInstanceOf(ResponseStatusException.class);
      Files.delete(directory.resolve("control.json"));
      faults.http(target, "buyer");
      assertThat(Files.readString(directory.resolve("audit.jsonl")))
          .contains("http.error.executed");
    }
  }

  @Test
  void expiredOversizedAndLongLeasesDoNotAct() throws Exception {
    UUID target = UUID.randomUUID();
    try (var faults =
        new RcaFaults(
            environment(true),
            json,
            new DefaultListableBeanFactory().getBeanProvider(DataSource.class))) {
      control("http.error", target, "buyer", 0, -1);
      faults.http(target, "buyer");
      control("http.error", target, "buyer", 0, 600);
      faults.http(target, "buyer");
      Files.writeString(directory.resolve("control.json"), "x".repeat(17000));
      faults.http(target, "buyer");
      assertThat(directory.resolve("audit.jsonl")).doesNotExist();
    }
  }

  @Test
  void issuanceFailureRequiresExactFixtureAndPrivateAudit() throws Exception {
    UUID target = UUID.randomUUID();
    control("ticket.fail", target, "buyer", 0, 30);
    try (var faults =
        new RcaFaults(
            environment(true),
            json,
            new DefaultListableBeanFactory().getBeanProvider(DataSource.class))) {
      assertThat(faults.failIssuance(target, "other-buyer")).isFalse();
      assertThat(faults.failIssuance(target, "buyer")).isTrue();
      Files.delete(directory.resolve("control.json"));
      assertThat(faults.failIssuance(target, "buyer")).isFalse();
    }
  }

  @Test
  void delayIsBoundedAndNormalPayloadProcessingCanContinue() throws Exception {
    UUID target = UUID.randomUUID();
    control("http.delay", target, "buyer", 60, 30);
    try (var faults =
        new RcaFaults(
            environment(true),
            json,
            new DefaultListableBeanFactory().getBeanProvider(DataSource.class))) {
      long start = System.nanoTime();
      faults.http(target, "buyer");
      assertThat(NANOSECONDS.toMillis(System.nanoTime() - start)).isBetween(40L, 2000L);
      assertThat(Files.readString(directory.resolve("audit.jsonl")))
          .contains("http.delay.finished");
    }
  }

  @Test
  void blockedPoolAcquisitionCannotOutliveRevocation() throws Exception {
    var datasource = Mockito.mock(DataSource.class);
    var connection = Mockito.mock(Connection.class);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    Mockito.when(datasource.getConnection())
        .thenAnswer(
            invocation -> {
              started.countDown();
              release.await(3, TimeUnit.SECONDS);
              return connection;
            });
    var factory = new DefaultListableBeanFactory();
    factory.registerSingleton("dataSource", datasource);
    control("pool.hold", UUID.randomUUID(), "", 1, 30);
    try (var faults =
        new RcaFaults(environment(true), json, factory.getBeanProvider(DataSource.class))) {
      faults.start();
      assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(Files.readString(directory.resolve("audit.jsonl"))).contains("pool.hold.started");
      control("off", UUID.randomUUID(), "", 0, 30);
      faults.poll();
      release.countDown();
      Mockito.verify(connection, Mockito.timeout(2000)).close();
    } finally {
      release.countDown();
    }
  }

  @Test
  void poolHoldPinsPhysicalWriterConnectionsBehindLazyRoutingProxy() throws Exception {
    // Same shape as the service's primary DataSource: lazy proxy over a read/write router.
    var writer = Mockito.mock(DataSource.class);
    var reader = Mockito.mock(DataSource.class);
    var connection = Mockito.mock(Connection.class);
    Mockito.when(connection.getAutoCommit()).thenReturn(true);
    Mockito.when(connection.getTransactionIsolation())
        .thenReturn(Connection.TRANSACTION_READ_COMMITTED);
    Mockito.when(writer.getConnection()).thenReturn(connection);
    Mockito.when(reader.getConnection()).thenReturn(connection);
    var routing =
        new AbstractRoutingDataSource() {
          @Override
          protected Object determineCurrentLookupKey() {
            return "write";
          }
        };
    routing.setDefaultTargetDataSource(writer);
    routing.setTargetDataSources(Map.of("write", writer, "read", reader));
    routing.afterPropertiesSet();
    var primary = new LazyConnectionDataSourceProxy(routing);
    primary.checkDefaultConnectionProperties();
    Mockito.clearInvocations(writer, reader, connection);
    var factory = new DefaultListableBeanFactory();
    factory.registerSingleton("dataSource", primary);
    control("pool.hold", UUID.randomUUID(), "", 2, 30);
    try (var faults =
        new RcaFaults(environment(true), json, factory.getBeanProvider(DataSource.class))) {
      faults.start();
      Mockito.verify(writer, Mockito.timeout(2000).times(2)).getConnection();
      Mockito.verify(reader, Mockito.never()).getConnection();
      control("off", UUID.randomUUID(), "", 0, 30);
      faults.poll();
      Mockito.verify(connection, Mockito.timeout(2000).times(2)).close();
    }
  }
}
