package com.flashticket.booking_service.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.flashticket.booking_service.config.BookingDataSourceConfig;
import com.flashticket.booking_service.config.BookingJsonConfig;
import com.flashticket.booking_service.dto.response.SalesStatisticsChartView;
import com.flashticket.booking_service.entity.Order;
import com.flashticket.booking_service.enums.Currency;
import com.flashticket.booking_service.enums.SalesGrouping;
import com.flashticket.booking_service.mapper.MappingValueConverter;
import com.flashticket.booking_service.mapper.OrderMapperImpl;
import com.flashticket.booking_service.mapper.OutboxMessageMapperImpl;
import com.flashticket.booking_service.order.service.OrderViewAssembler;
import com.flashticket.booking_service.order.service.SalesStatisticsCacheService;
import com.flashticket.booking_service.order.service.impl.OrderServiceImpl;
import com.flashticket.booking_service.redis.service.RedisService;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.persistence.EntityManagerFactory;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.awaitility.Awaitility;
import org.hibernate.cfg.JdbcSettings;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.json.JsonMapper;

class BookingChartReplicaRoutingIT {
  @Test
  void streamsCommittedMarkerToPhysicalStandby() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    // Mạng nội bộ chỉ chứa hai container test, không publish cổng ra host.
    try (var network =
            Network.builder().createNetworkCmdModifier(cmd -> cmd.withInternal(true)).build();
        var primary = primary(network, replicationPassword, false);
        var standby = standby(network, replicationPassword, false)) {
      startReplication(primary, standby);

      // Bảng và marker đều được tạo sau khi standby đã stream, không nằm trong bản backup.
      String marker = UUID.randomUUID().toString();
      String hasMarkerTable = "select to_regclass('public.booking_b4_marker') is not null";
      assertThat(psql(standby, hasMarkerTable)).isEqualTo("f");
      psql(
          primary,
          """
          begin;
          create table public.booking_b4_marker (id uuid primary key);
          insert into public.booking_b4_marker values ('%s');
          commit;
          """
              .formatted(marker));
      String readMarker = "select id from public.booking_b4_marker";
      assertThat(psql(primary, readMarker)).isEqualTo(marker);
      Awaitility.await()
          .atMost(Duration.ofSeconds(15))
          .untilAsserted(
              () -> {
                assertThat(psql(standby, hasMarkerTable)).isEqualTo("t");
                assertThat(psql(standby, readMarker)).isEqualTo(marker);
              });
    }
  }

  @Test
  void waitsForSyncReplicationWhenStandbyDisconnects() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    try (var network =
            Network.builder().createNetworkCmdModifier(cmd -> cmd.withInternal(true)).build();
        var primary = primary(network, replicationPassword, false);
        var standby = standby(network, replicationPassword, false)) {
      startReplication(primary, standby);
      psql(primary, "create table public.booking_b4_sync_marker (id uuid primary key)");
      // Rút ngắn phát hiện mất mạng trong fixture, không đổi timeout production.
      psql(primary, "alter system set wal_sender_timeout = '3s'");
      psql(primary, "alter system set synchronous_standby_names = 'ANY 1 (*)'");
      assertThat(psql(primary, "select pg_reload_conf()")).isEqualTo("t");
      var configureStandby =
          standby.execInContainer(
              "bash",
              "-eu",
              "-c",
              "printf '\\nwal_receiver_timeout = 3s\\n' >> \"$PGDATA/postgresql.auto.conf\"");
      assertThat(configureStandby.getExitCode()).isZero();
      assertThat(psql(standby, "select pg_reload_conf()")).isEqualTo("t");
      String quorumCount =
          "select count(*) from pg_stat_replication where state = 'streaming' and sync_state = 'quorum'";
      Awaitility.await()
          .atMost(Duration.ofSeconds(15))
          .untilAsserted(
              () -> {
                assertThat(psql(primary, quorumCount)).isEqualTo("1");
                assertThat(psql(standby, "show wal_receiver_timeout")).isEqualTo("3s");
                assertThat(
                        psql(
                            standby,
                            "select to_regclass('public.booking_b4_sync_marker') is not null"))
                    .isEqualTo("t");
              });

      String marker = UUID.randomUUID().toString();
      var commit =
          new FutureTask<>(
              () ->
                  primary.execInContainer(
                      "timeout",
                      "-k",
                      "5s",
                      "60s",
                      "psql",
                      "-X",
                      "-w",
                      "-qAt",
                      "-v",
                      "ON_ERROR_STOP=1",
                      "-U",
                      "postgres",
                      "-d",
                      "booking_db",
                      "-c",
                      """
              begin;
              set local synchronous_commit = on;
              set local application_name = 'booking_b4_sync_commit';
              insert into public.booking_b4_sync_marker values ('%s');
              """
                          .formatted(marker),
                      "-c",
                      "commit",
                      "-c",
                      "select 'commit-acknowledged'"));
      var docker = primary.getDockerClient();
      String networkId = network.getId();
      String standbyId = standby.getContainerId();
      Thread commitThread = null;
      try {
        docker
            .disconnectFromNetworkCmd()
            .withNetworkId(networkId)
            .withContainerId(standbyId)
            .exec();
        try {
          Awaitility.await()
              .atMost(Duration.ofSeconds(15))
              .untilAsserted(
                  () ->
                      assertThat(psql(primary, "select count(*) from pg_stat_replication"))
                          .isEqualTo("0"));
          assertThat(psql(standby, "select pg_is_in_recovery()")).isEqualTo("t");
          commitThread = Thread.ofVirtual().start(commit);
          Awaitility.await()
              .atMost(Duration.ofSeconds(15))
              .untilAsserted(
                  () ->
                      assertThat(
                              psql(
                                  primary,
                                  """
                  select count(*) from pg_stat_activity
                  where application_name = 'booking_b4_sync_commit' and state = 'active'
                    and lower(query) = 'commit' and wait_event_type = 'IPC' and wait_event = 'SyncRep'
                  """))
                          .isEqualTo("1"));
          assertThat(commit.isDone()).as("COMMIT chưa nhận ACK từ standby").isFalse();
        } finally {
          docker.connectToNetworkCmd().withNetworkId(networkId).withContainerId(standbyId).exec();
        }

        var result = commit.get(25, TimeUnit.SECONDS);
        assertThat(result.getExitCode()).withFailMessage(result.getStderr()).isZero();
        assertThat(result.getStdout().strip()).isEqualTo("commit-acknowledged");
        // ACK flush và dữ liệu đọc được sau replay là hai kiểm tra khác nhau.
        Awaitility.await()
            .atMost(Duration.ofSeconds(15))
            .untilAsserted(
                () -> {
                  assertThat(psql(primary, quorumCount)).isEqualTo("1");
                  assertThat(psql(standby, "select id from public.booking_b4_sync_marker"))
                      .isEqualTo(marker);
                });
      } finally {
        if (commitThread != null) {
          assertThat(commitThread.join(Duration.ofSeconds(70)))
              .as("Tiến trình COMMIT fixture phải kết thúc trước khi đóng container")
              .isTrue();
        }
      }
    }
  }

  @Test
  void returnsCachedAdminChartWithoutBorrowingDatabaseConnections() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    var originalTimeZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try (var network = Network.newNetwork();
        var primary = primary(network, replicationPassword, true);
        var standby = standby(network, replicationPassword, true)) {
      startReplication(primary, standby);
      initializeBookingSchema(primary, standby);
      bookingContext(primary, standby)
          .withPropertyValues(
              "booking.sales-statistics-cache.ttl=PT30S",
              "booking.sales-statistics-cache.key-prefix=b4-cache-test:")
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var writerPool = context.getBean("writeDs", HikariDataSource.class);
                var readerPool = context.getBean("readDs", HikariDataSource.class);
                var meters = context.getBean(SimpleMeterRegistry.class);
                var tracker = new MicrometerMetricsTrackerFactory(meters);
                writerPool.setMetricsTrackerFactory(tracker);
                readerPool.setMetricsTrackerFactory(tracker);
                // Warmup phục vụ counter; không dùng raw pool làm bằng chứng routing nghiệp vụ.
                try (var ignored = writerPool.getConnection();
                    var ignoredReader = readerPool.getConnection()) {}

                String flushed = psql(primary, "select pg_current_wal_flush_lsn()");
                Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .untilAsserted(
                        () ->
                            assertThat(
                                    psql(
                                        standby,
                                        "select pg_last_wal_replay_lsn() >= '%s'::pg_lsn"
                                            .formatted(flushed)))
                                .isEqualTo("t"));
                // Warmup vừa mượn kết nối ở cả hai pool; đo delta riêng cho cache hit.
                var writerAcquires =
                    meters
                        .get("hikaricp.connections.acquire")
                        .tag("pool", writerPool.getPoolName())
                        .timer();
                var readerAcquires =
                    meters
                        .get("hikaricp.connections.acquire")
                        .tag("pool", readerPool.getPoolName())
                        .timer();
                assertThat(writerAcquires.count()).isPositive();
                assertThat(readerAcquires.count()).isPositive();

                var date = LocalDate.of(2026, 1, 1);
                var cachedChart =
                    new SalesStatisticsChartView(
                        date,
                        date,
                        null,
                        "Asia/Ho_Chi_Minh",
                        Instant.parse("2026-01-02T00:00:00Z"),
                        Currency.VND,
                        SalesGrouping.DAY,
                        List.of(
                            new SalesStatisticsChartView.PeriodSales(date, date, 7, 11, "420000")));
                var redis = context.getBean(RedisService.class);
                String key = "b4-cache-test:chart:v2:system:2026-01-01:2026-01-01:DAY";
                when(redis.get(key))
                    .thenReturn(context.getBean(JsonMapper.class).writeValueAsString(cachedChart));
                var chart = context.getBean(SalesStatisticsCacheService.class);
                long writerBefore = writerAcquires.count();
                long readerBefore = readerAcquires.count();
                var actual = chart.getSalesStatisticsChart(null, date, date, SalesGrouping.DAY);
                assertThat(actual).usingRecursiveComparison().isEqualTo(cachedChart);
                assertThat(writerAcquires.count()).isEqualTo(writerBefore);
                assertThat(readerAcquires.count()).isEqualTo(readerBefore);
                verify(redis).get(key);
                verifyNoMoreInteractions(redis);
              });
    } finally {
      TimeZone.setDefault(originalTimeZone);
    }
  }

  @Test
  void usesOneRepeatableReadSnapshotForBothAggregates() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    var originalTimeZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try (var network = Network.newNetwork();
        var primary = primary(network, replicationPassword, true);
        var standby = standby(network, replicationPassword, true)) {
      startReplication(primary, standby);
      initializeBookingSchema(primary, standby);
      var entityManagerFactory = new AtomicReference<EntityManagerFactory>();
      var observations = new ArrayList<List<String>>();
      StatementInspector inspectAggregate =
          sql -> {
            var factory = entityManagerFactory.get();
            if (factory == null
                || !sql.contains("group by")
                || !sql.contains("booking_schema.tbl_event_sales_snapshots")
                || !(sql.contains(" from booking_schema.tbl_orders ")
                    || sql.contains(" from booking_schema.tbl_order_items "))) {
              return sql;
            }
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            var holder =
                (EntityManagerHolder) TransactionSynchronizationManager.getResource(factory);
            assertThat(holder).as("EntityManager gắn với transaction báo cáo").isNotNull();
            var session = holder.getEntityManager().unwrap(SessionImplementor.class);
            var logicalConnection = session.getJdbcCoordinator().getLogicalConnection();
            // Đọc metadata trên connection JPA đã dùng, không mượn connection riêng để quan sát.
            assertThat(logicalConnection.isPhysicallyConnected()).isTrue();
            try (var statement = logicalConnection.getPhysicalConnection().createStatement();
                var row =
                    statement.executeQuery(
                        """
                    select pg_is_in_recovery()::text, pg_backend_pid()::text,
                           current_setting('transaction_isolation'),
                           current_setting('transaction_read_only'), pg_current_snapshot()::text,
                           transaction_timestamp()::text
                    """)) {
              assertThat(row.next()).isTrue();
              observations.add(
                  List.of(
                      row.getString(1),
                      row.getString(2),
                      row.getString(3),
                      row.getString(4),
                      row.getString(5),
                      row.getString(6)));
            } catch (SQLException error) {
              throw new AssertionError("Không đọc được snapshot từ connection JPA", error);
            }
            return sql;
          };
      bookingContext(primary, standby)
          .withBean(
              HibernatePropertiesCustomizer.class,
              () ->
                  properties -> properties.put(JdbcSettings.STATEMENT_INSPECTOR, inspectAggregate))
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var chart = context.getBean(SalesStatisticsCacheService.class);
                String flushed = psql(primary, "select pg_current_wal_flush_lsn()");
                Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .untilAsserted(
                        () ->
                            assertThat(
                                    psql(
                                        standby,
                                        "select pg_last_wal_replay_lsn() >= '%s'::pg_lsn"
                                            .formatted(flushed)))
                                .isEqualTo("t"));
                var initialWriter = chartQueryCounts(primary);
                var initialReader = chartQueryCounts(standby);
                entityManagerFactory.set(context.getBean(EntityManagerFactory.class));
                var date = LocalDate.of(2026, 1, 1);
                assertThat(
                        chart
                            .getSalesStatisticsChart(null, date, date, SalesGrouping.DAY)
                            .getItems())
                    .hasSize(1);

                assertThat(observations).hasSize(2);
                var first = observations.getFirst();
                assertThat(first.get(0)).isEqualTo("true");
                assertThat(Integer.parseInt(first.get(1))).isPositive();
                assertThat(first.get(2)).isEqualTo("repeatable read");
                assertThat(first.get(3)).isEqualTo("on");
                assertThat(first.get(4)).isNotBlank();
                assertThat(observations.getLast()).isEqualTo(first);
                assertThat(chartQueryCounts(primary)).isEqualTo(initialWriter);
                assertThat(chartQueryCounts(standby))
                    .containsExactly(initialReader.get(0) + 1, initialReader.get(1) + 1);
              });
    } finally {
      TimeZone.setDefault(originalTimeZone);
    }
  }

  @Test
  void propagatesReaderFailureWithoutWriterRetry() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    var originalTimeZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try (var network = Network.newNetwork();
        var primary = primary(network, replicationPassword, true);
        var standby = standby(network, replicationPassword, true)) {
      startReplication(primary, standby);
      initializeBookingSchema(primary, standby);
      psql(
          primary,
          "create role booking_b4_denied nologin; grant usage on schema booking_schema to booking_b4_denied");
      var entityManagerFactory = new AtomicReference<EntityManagerFactory>();
      var injectFailure = new java.util.concurrent.atomic.AtomicBoolean(true);
      StatementInspector denyFirstOrderAggregate =
          sql -> {
            var factory = entityManagerFactory.get();
            if (factory == null
                || !sql.contains("group by")
                || !sql.contains("booking_schema.tbl_event_sales_snapshots")
                || !sql.contains(" from booking_schema.tbl_orders ")
                || !injectFailure.compareAndSet(true, false)) {
              return sql;
            }
            var holder =
                (EntityManagerHolder) TransactionSynchronizationManager.getResource(factory);
            assertThat(holder).isNotNull();
            var connection =
                holder
                    .getEntityManager()
                    .unwrap(SessionImplementor.class)
                    .getJdbcCoordinator()
                    .getLogicalConnection();
            assertThat(connection.isPhysicallyConnected()).isTrue();
            try (var statement = connection.getPhysicalConnection().createStatement()) {
              try (var row = statement.executeQuery("select pg_is_in_recovery()")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getBoolean(1)).as("Lần đọc gặp lỗi đã chọn standby").isTrue();
              }
              // Chỉ giới hạn quyền trong transaction fixture; giữ nguyên query nghiệp vụ.
              statement.execute("set local role booking_b4_denied");
            } catch (SQLException error) {
              throw new AssertionError("Không thiết lập được lỗi quyền đọc trên fixture", error);
            }
            return sql;
          };
      bookingContext(primary, standby)
          .withPropertyValues(
              "booking.sales-statistics-cache.ttl=PT30S",
              "booking.sales-statistics-cache.key-prefix=b4-failure-test:")
          .withBean(
              HibernatePropertiesCustomizer.class,
              () ->
                  properties ->
                      properties.put(JdbcSettings.STATEMENT_INSPECTOR, denyFirstOrderAggregate))
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var writerPool = context.getBean("writeDs", HikariDataSource.class);
                var readerPool = context.getBean("readDs", HikariDataSource.class);
                var meters = context.getBean(SimpleMeterRegistry.class);
                var tracker = new MicrometerMetricsTrackerFactory(meters);
                writerPool.setMetricsTrackerFactory(tracker);
                readerPool.setMetricsTrackerFactory(tracker);
                // Warmup phục vụ counter; không dùng raw pool làm bằng chứng routing nghiệp vụ.
                try (var ignored = writerPool.getConnection();
                    var ignoredReader = readerPool.getConnection()) {}
                var chart = context.getBean(SalesStatisticsCacheService.class);
                var redis = context.getBean(RedisService.class);
                var date = LocalDate.of(2026, 1, 1);
                String key = "b4-failure-test:chart:v2:system:2026-01-01:2026-01-01:DAY";
                String flushed = psql(primary, "select pg_current_wal_flush_lsn()");
                Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .untilAsserted(
                        () ->
                            assertThat(
                                    psql(
                                        standby,
                                        "select pg_last_wal_replay_lsn() >= '%s'::pg_lsn"
                                            .formatted(flushed)))
                                .isEqualTo("t"));
                var initialWriter = chartQueryCounts(primary);
                entityManagerFactory.set(context.getBean(EntityManagerFactory.class));
                var writerAcquires =
                    meters
                        .get("hikaricp.connections.acquire")
                        .tag("pool", writerPool.getPoolName())
                        .timer();
                var readerAcquires =
                    meters
                        .get("hikaricp.connections.acquire")
                        .tag("pool", readerPool.getPoolName())
                        .timer();
                long writerBefore = writerAcquires.count();
                long readerBefore = readerAcquires.count();
                assertThat(writerBefore).isPositive();
                assertThat(readerBefore).isPositive();

                assertThatThrownBy(
                        () -> chart.getSalesStatisticsChart(null, date, date, SalesGrouping.DAY))
                    .hasRootCauseInstanceOf(SQLException.class)
                    .rootCause()
                    .satisfies(
                        error ->
                            assertThat(((SQLException) error).getSQLState()).isEqualTo("42501"));
                assertThat(injectFailure).isFalse();
                assertThat(writerAcquires.count()).isEqualTo(writerBefore);
                assertThat(readerAcquires.count()).isEqualTo(readerBefore + 1);
                assertThat(chartQueryCounts(primary)).isEqualTo(initialWriter);
                verify(redis).get(key);
                verifyNoMoreInteractions(redis);

                // Request sau lỗi vẫn đọc replica; không có health fallback writer.
                assertThat(
                        chart
                            .getSalesStatisticsChart(null, date, date, SalesGrouping.DAY)
                            .getItems())
                    .hasSize(1);
                assertThat(readerAcquires.count()).isEqualTo(readerBefore + 2);
                assertThat(chartQueryCounts(primary)).isEqualTo(initialWriter);
                verify(redis, org.mockito.Mockito.times(2)).get(key);
                verify(redis).set(eq(key), anyString(), eq(Duration.ofSeconds(30)));
                verifyNoMoreInteractions(redis);
              });
    } finally {
      TimeZone.setDefault(originalTimeZone);
    }
  }

  @Test
  void propagatesStandbyRecoveryConflictWithoutRetry() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    var originalTimeZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try (var network = Network.newNetwork();
        var primary = primary(network, replicationPassword, true);
        var standby = standby(network, replicationPassword, true)) {
      startReplication(primary, standby);
      initializeBookingSchema(primary, standby);
      var configureStandby =
          standby.execInContainer(
              "bash",
              "-eu",
              "-c",
              "printf '\\nmax_standby_streaming_delay = 0\\n' >> \"$PGDATA/postgresql.auto.conf\"");
      assertThat(configureStandby.getExitCode()).isZero();
      assertThat(psql(standby, "select pg_reload_conf()")).isEqualTo("t");
      Awaitility.await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () -> assertThat(psql(standby, "show max_standby_streaming_delay")).isEqualTo("0"));
      var entityManagerFactory = new AtomicReference<EntityManagerFactory>();
      var standbyPid = new AtomicReference<Integer>();
      StatementInspector holdFirstOrderAggregate =
          sql -> {
            var factory = entityManagerFactory.get();
            if (factory == null
                || standbyPid.get() != null
                || !sql.contains("group by")
                || !sql.contains("booking_schema.tbl_event_sales_snapshots")
                || !sql.contains(" from booking_schema.tbl_orders ")) {
              return sql;
            }
            var holder =
                (EntityManagerHolder) TransactionSynchronizationManager.getResource(factory);
            assertThat(holder).isNotNull();
            var connection =
                holder
                    .getEntityManager()
                    .unwrap(SessionImplementor.class)
                    .getJdbcCoordinator()
                    .getLogicalConnection();
            assertThat(connection.isPhysicallyConnected()).isTrue();
            try (var statement = connection.getPhysicalConnection().createStatement();
                var row = statement.executeQuery("select pg_is_in_recovery(), pg_backend_pid()")) {
              assertThat(row.next()).isTrue();
              assertThat(row.getBoolean(1)).as("Lần đọc gặp xung đột đã chọn standby").isTrue();
              standbyPid.set(row.getInt(2));
            } catch (SQLException error) {
              throw new AssertionError("Không lấy được backend của báo cáo trên fixture", error);
            }
            // Giữ câu aggregate ở trạng thái active với OFFSET 0; không đổi dữ liệu trả về.
            return sql + " offset (select 0 from pg_sleep(20))";
          };
      bookingContext(primary, standby)
          .withPropertyValues(
              "booking.sales-statistics-cache.ttl=PT30S",
              "booking.sales-statistics-cache.key-prefix=b4-conflict-test:")
          .withBean(
              HibernatePropertiesCustomizer.class,
              () ->
                  properties ->
                      properties.put(JdbcSettings.STATEMENT_INSPECTOR, holdFirstOrderAggregate))
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var writerPool = context.getBean("writeDs", HikariDataSource.class);
                var readerPool = context.getBean("readDs", HikariDataSource.class);
                var meters = context.getBean(SimpleMeterRegistry.class);
                var tracker = new MicrometerMetricsTrackerFactory(meters);
                writerPool.setMetricsTrackerFactory(tracker);
                readerPool.setMetricsTrackerFactory(tracker);
                // Warmup phục vụ counter; không dùng raw pool làm bằng chứng routing nghiệp vụ.
                try (var ignored = writerPool.getConnection();
                    var ignoredReader = readerPool.getConnection()) {}
                var chart = context.getBean(SalesStatisticsCacheService.class);
                var redis = context.getBean(RedisService.class);
                var date = LocalDate.of(2026, 1, 1);
                String key = "b4-conflict-test:chart:v2:system:2026-01-01:2026-01-01:DAY";
                String conflictCount =
                    "select confl_lock from pg_stat_database_conflicts where datname = current_database()";
                long conflictsBefore = Long.parseLong(psql(standby, conflictCount));
                String flushed = psql(primary, "select pg_current_wal_flush_lsn()");
                Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .untilAsserted(
                        () ->
                            assertThat(
                                    psql(
                                        standby,
                                        "select pg_last_wal_replay_lsn() >= '%s'::pg_lsn"
                                            .formatted(flushed)))
                                .isEqualTo("t"));
                var initialWriter = chartQueryCounts(primary);
                entityManagerFactory.set(context.getBean(EntityManagerFactory.class));
                var writerAcquires =
                    meters
                        .get("hikaricp.connections.acquire")
                        .tag("pool", writerPool.getPoolName())
                        .timer();
                var readerAcquires =
                    meters
                        .get("hikaricp.connections.acquire")
                        .tag("pool", readerPool.getPoolName())
                        .timer();
                long writerBefore = writerAcquires.count();
                long readerBefore = readerAcquires.count();
                assertThat(writerBefore).isPositive();
                assertThat(readerBefore).isPositive();

                var request =
                    new FutureTask<>(
                        () ->
                            catchThrowable(
                                () ->
                                    chart.getSalesStatisticsChart(
                                        null, date, date, SalesGrouping.DAY)));
                var requestThread = Thread.ofVirtual().start(request);
                Throwable failure;
                try {
                  Awaitility.await()
                      .atMost(Duration.ofSeconds(10))
                      .untilAsserted(
                          () -> {
                            assertThat(standbyPid.get()).isNotNull();
                            assertThat(
                                    psql(
                                        standby,
                                        """
                    select exists (
                      select 1 from pg_stat_activity a join pg_locks l on l.pid = a.pid
                      where a.pid = %d and a.state = 'active' and a.wait_event = 'PgSleep'
                        and l.relation = 'booking_schema.tbl_orders'::regclass
                        and l.mode = 'AccessShareLock' and l.granted)
                    """
                                            .formatted(standbyPid.get())))
                                .isEqualTo("t");
                          });
                  psql(
                      primary,
                      """
                  begin;
                  set local lock_timeout = '2s';
                  lock table booking_schema.tbl_orders in access exclusive mode;
                  commit;
                  """);
                  failure = request.get(15, TimeUnit.SECONDS);
                } finally {
                  request.cancel(true);
                  assertThat(requestThread.join(Duration.ofSeconds(35)))
                      .as("Request fixture phải kết thúc trước khi đóng context")
                      .isTrue();
                }
                assertThat(failure)
                    .hasRootCauseInstanceOf(SQLException.class)
                    .rootCause()
                    .satisfies(
                        error -> {
                          assertThat(((SQLException) error).getSQLState()).isEqualTo("40001");
                          assertThat(error.getMessage()).contains("conflict with recovery");
                        });
                assertThat(writerAcquires.count()).isEqualTo(writerBefore);
                assertThat(readerAcquires.count()).isEqualTo(readerBefore + 1);
                assertThat(chartQueryCounts(primary)).isEqualTo(initialWriter);
                verify(redis).get(key);
                verifyNoMoreInteractions(redis);

                // Đóng connection rảnh của fixture để backend flush thống kê còn giữ riêng.
                readerPool.getHikariPoolMXBean().softEvictConnections();
                Awaitility.await()
                    .atMost(Duration.ofSeconds(10))
                    .untilAsserted(
                        () ->
                            assertThat(Long.parseLong(psql(standby, conflictCount)))
                                .isEqualTo(conflictsBefore + 1));

                // Request kế tiếp vẫn dùng replica sau recovery conflict.
                assertThat(
                        chart
                            .getSalesStatisticsChart(null, date, date, SalesGrouping.DAY)
                            .getItems())
                    .hasSize(1);
                assertThat(readerAcquires.count()).isEqualTo(readerBefore + 2);
                assertThat(chartQueryCounts(primary)).isEqualTo(initialWriter);
                verify(redis, org.mockito.Mockito.times(2)).get(key);
                verify(redis).set(eq(key), anyString(), eq(Duration.ofSeconds(30)));
                verifyNoMoreInteractions(redis);
              });
    } finally {
      TimeZone.setDefault(originalTimeZone);
    }
  }

  @Test
  void eventReportsPreserveOwnershipAndDistinctDefaultDateRanges() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    var originalTimeZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try (var network = Network.newNetwork();
        var primary = primary(network, replicationPassword, true);
        var standby = standby(network, replicationPassword, true)) {
      startReplication(primary, standby);
      initializeBookingSchema(primary, standby);
      String sales =
          com.flashticket.booking_service.support.BookingFixtures.jsonMapper()
              .writeValueAsString(com.flashticket.booking_service.support.BookingFixtures.sales());
      psql(
          primary,
          """
          insert into booking_schema.tbl_event_sales_snapshots
          (event_id,organizer_subject,sales_mode,event_status,sale_starts_at,sale_ends_at,
           purchase_limit,configuration_snapshot,source_config_version,received_at)
          values ('00000000-0000-0000-0000-000000000001','organizer','QUANTITY','PUBLISHED',
                  '2001-01-01',now()+interval '1 day',5,'%s'::jsonb,1,now())
          """
              .formatted(sales.replace("'", "''")));
      bookingContext(primary, standby)
          .withUserConfiguration(
              com.flashticket.booking_service.order.service.SalesSummaryCacheService.class)
          .withPropertyValues("booking.sales-summary-cache.ttl=PT0S")
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                String flushed = psql(primary, "select pg_current_wal_flush_lsn()");
                Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .untilAsserted(
                        () ->
                            assertThat(
                                    psql(
                                        standby,
                                        "select pg_last_wal_replay_lsn() >= '%s'::pg_lsn"
                                            .formatted(flushed)))
                                .isEqualTo("t"));
                var reports = context.getBean(SalesStatisticsCacheService.class);
                var legacy =
                    context.getBean(
                        com.flashticket.booking_service.order.service.SalesSummaryCacheService
                            .class);
                var event = UUID.fromString("00000000-0000-0000-0000-000000000001");
                var modern = reports.getEventSalesStatistics("organizer", event, null, null);
                assertThat(modern.getFrom()).isEqualTo(modern.getTo().withDayOfMonth(1));
                assertThat(legacy.getSalesSummary("organizer", event, null, null).getFrom())
                    .isEqualTo(LocalDate.of(2001, 1, 1));
                assertThatThrownBy(() -> legacy.getSalesSummary("other", event, null, null))
                    .isInstanceOf(
                        com.flashticket.booking_service.exception.BusinessException.class);
                assertThatThrownBy(
                        () ->
                            reports.getEventSalesStatistics(
                                "organizer", UUID.randomUUID(), null, null))
                    .isInstanceOf(
                        com.flashticket.booking_service.exception.BusinessException.class);
              });
    } finally {
      TimeZone.setDefault(originalTimeZone);
    }
  }

  @Test
  void keepsNestedRequiredReadsInsideTheOuterWriteTransaction() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    var previousZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try (var network = Network.newNetwork();
        var primary = primary(network, replicationPassword, true);
        var standby = standby(network, replicationPassword, true)) {
      startReplication(primary, standby);
      initializeBookingSchema(primary, standby);
      var factory = new AtomicReference<EntityManagerFactory>();
      var observations = new ArrayList<List<String>>();
      bookingContext(primary, standby)
          .withBean(
              HibernatePropertiesCustomizer.class,
              () ->
                  properties ->
                      properties.put(
                          JdbcSettings.STATEMENT_INSPECTOR, routingWitness(factory, observations)))
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBeansOfType(EntityManagerFactory.class)).hasSize(1);
                assertThat(context.getBeansOfType(PlatformTransactionManager.class)).hasSize(1);
                var orders =
                    context.getBean(
                        com.flashticket.booking_service.order.service.OrderService.class);
                factory.set(context.getBean(EntityManagerFactory.class));
                new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .executeWithoutResult(
                        status -> {
                          orders.getSalesStatisticsSummary(
                              null, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 1));
                          orders.getSalesStatisticsChart(
                              null,
                              LocalDate.of(2026, 1, 1),
                              LocalDate.of(2026, 1, 1),
                              SalesGrouping.DAY);
                        });
                assertThat(observations).isNotEmpty();
                String backend = observations.getFirst().get(1);
                for (var observed : observations) {
                  assertThat(observed.getFirst()).isEqualTo("false");
                  assertThat(observed.get(1)).isEqualTo(backend);
                  assertThat(observed.get(3)).isEqualTo("off");
                }
                factory.set(null);
                assertThat(
                        new JdbcTemplate(context.getBean(DataSource.class))
                            .queryForObject("select pg_is_in_recovery()", Boolean.class))
                    .isFalse();
              });
    } finally {
      TimeZone.setDefault(previousZone);
    }
  }

  @Test
  void routesApprovedReadScopesToPhysicalStandby() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    var previousZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try (var network = Network.newNetwork();
        var primary = primary(network, replicationPassword, true);
        var standby = standby(network, replicationPassword, true)) {
      startReplication(primary, standby);
      initializeBookingSchema(primary, standby);
      var factory = new AtomicReference<EntityManagerFactory>();
      var observations = new ArrayList<List<String>>();
      bookingContext(primary, standby)
          .withBean(
              HibernatePropertiesCustomizer.class,
              () ->
                  properties ->
                      properties.put(
                          JdbcSettings.STATEMENT_INSPECTOR, routingWitness(factory, observations)))
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var sales =
                    context.getBean(
                        com.flashticket.booking_service.availability.service.AvailabilityService
                            .class);
                var orders =
                    context.getBean(
                        com.flashticket.booking_service.order.service.OrderService.class);
                var now = Instant.now();
                var configuration = com.flashticket.booking_service.support.BookingFixtures.sales();
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "saleStartsAt", now.minusSeconds(3600));
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "saleEndsAt", now.plusSeconds(3600));
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "eventStartsAt", now.plusSeconds(7200));
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "eventEndsAt", now.plusSeconds(10800));
                var event = configuration.eventId();
                sales.synchronizeSalesConfiguration(
                    new com.flashticket.booking_service.dto.message.Envelope<>(
                        UUID.randomUUID(),
                        "event.sales-configured.v1",
                        1,
                        event,
                        "1",
                        now,
                        UUID.randomUUID(),
                        null,
                        null,
                        configuration));
                var order =
                    orders.createOrder(
                        "reader-buyer",
                        UUID.randomUUID(),
                        new com.flashticket.booking_service.dto.request.CreateOrderRequest(
                            event,
                            "buyer@example.test",
                            new com.flashticket.booking_service.dto.request.OrderSelection
                                .QuantitySelection(
                                List.of(
                                    new com.flashticket.booking_service.dto.request.OrderSelection
                                        .QuantityItem(
                                        com.flashticket.booking_service.support.BookingFixtures
                                            .TICKET,
                                        1)))));
                String flushed = psql(primary, "select pg_current_wal_flush_lsn()");
                Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .untilAsserted(
                        () ->
                            assertThat(
                                    psql(
                                        standby,
                                        "select pg_last_wal_replay_lsn() >= '"
                                            + flushed
                                            + "'::pg_lsn"))
                                .isEqualTo("t"));
                var reports = context.getBean(SalesStatisticsCacheService.class);
                var legacy =
                    context.getBean(
                        com.flashticket.booking_service.order.service.SalesSummaryCacheService
                            .class);
                var buyer =
                    context.getBean(
                        com.flashticket.booking_service.order.service.BuyerOrdersCacheService
                            .class);
                var availability =
                    context.getBean(
                        com.flashticket.booking_service.availability.service
                            .AvailabilityCacheService.class);
                var day = LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
                factory.set(context.getBean(EntityManagerFactory.class));
                for (int scope = 1; scope <= 12; scope++) {
                  observations.clear();
                  Object response =
                      switch (scope) {
                        case 1 -> reports.getSalesStatisticsSummary(null, day, day);
                        case 2 ->
                            reports.getSalesStatisticsChart(null, day, day, SalesGrouping.DAY);
                        case 3 ->
                            reports.getEventSalesStatistics(
                                null,
                                day,
                                day,
                                0,
                                10,
                                "soldRevenue",
                                org.springframework.data.domain.Sort.Direction.DESC);
                        case 4 -> reports.getSalesStatisticsSummary("organizer", day, day);
                        case 5 ->
                            reports.getSalesStatisticsChart(
                                "organizer", day, day, SalesGrouping.DAY);
                        case 6 ->
                            reports.getEventSalesStatistics(
                                "organizer",
                                day,
                                day,
                                0,
                                10,
                                "soldRevenue",
                                org.springframework.data.domain.Sort.Direction.DESC);
                        case 7 -> reports.getEventSalesStatistics("organizer", event, day, day);
                        case 8 -> legacy.getSalesSummary("organizer", event, day, day);
                        case 9 -> orders.getSalesEventOrganizerSubject(event, "organizer", false);
                        case 10 -> orders.getOrder("reader-buyer", order.getOrderId());
                        case 11 -> buyer.getOrders("reader-buyer", null, 0, 10);
                        default -> availability.getAvailability(event);
                      };
                  assertThat(response).as("A" + scope).isNotNull();
                  assertThat(observations).as("A" + scope + " physical SQL witness").isNotEmpty();
                  for (var observed : observations)
                    assertThat(observed.getFirst()).as("A" + scope).isEqualTo("true");
                }
                factory.set(null);
              });
    } finally {
      TimeZone.setDefault(previousZone);
    }
  }

  @Test
  void readsStandbyWhileReplayIsPausedAndMayRefillStaleCache() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    var previousZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try (var network = Network.newNetwork();
        var primary = primary(network, replicationPassword, true);
        var standby = standby(network, replicationPassword, true)) {
      startReplication(primary, standby);
      initializeBookingSchema(primary, standby);
      var factory = new AtomicReference<EntityManagerFactory>();
      var observations = new ArrayList<List<String>>();
      bookingContext(primary, standby)
          .withPropertyValues(
              "booking.buyer-orders-cache.ttl=PT10S",
              "booking.buyer-orders-cache.key-prefix=lag:buyer:")
          .withBean(
              HibernatePropertiesCustomizer.class,
              () ->
                  properties ->
                      properties.put(
                          JdbcSettings.STATEMENT_INSPECTOR, routingWitness(factory, observations)))
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var sales =
                    context.getBean(
                        com.flashticket.booking_service.availability.service.AvailabilityService
                            .class);
                var orders =
                    context.getBean(
                        com.flashticket.booking_service.order.service.OrderService.class);
                var now = Instant.now();
                var configuration = com.flashticket.booking_service.support.BookingFixtures.sales();
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "saleStartsAt", now.minusSeconds(3600));
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "saleEndsAt", now.plusSeconds(3600));
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "eventStartsAt", now.plusSeconds(7200));
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "eventEndsAt", now.plusSeconds(10800));
                var event = configuration.eventId();
                sales.synchronizeSalesConfiguration(
                    new com.flashticket.booking_service.dto.message.Envelope<>(
                        UUID.randomUUID(),
                        "event.sales-configured.v1",
                        1,
                        event,
                        "1",
                        now,
                        UUID.randomUUID(),
                        null,
                        null,
                        configuration));
                String flushed = psql(primary, "select pg_current_wal_flush_lsn()");
                Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .untilAsserted(
                        () ->
                            assertThat(
                                    psql(
                                        standby,
                                        "select pg_last_wal_replay_lsn() >= '"
                                            + flushed
                                            + "'::pg_lsn"))
                                .isEqualTo("t"));
                var cache =
                    context.getBean(
                        com.flashticket.booking_service.order.service.BuyerOrdersCacheService
                            .class);
                var redis = context.getBean(RedisService.class);
                String generationKey = "lag:buyer:YnV5ZXI:generation";
                when(redis.get(generationKey)).thenReturn("G2");
                psql(standby, "select pg_wal_replay_pause()");
                try {
                  var created =
                      orders.createOrder(
                          "buyer",
                          UUID.randomUUID(),
                          new com.flashticket.booking_service.dto.request.CreateOrderRequest(
                              event,
                              "buyer@example.test",
                              new com.flashticket.booking_service.dto.request.OrderSelection
                                  .QuantitySelection(
                                  List.of(
                                      new com.flashticket.booking_service.dto.request.OrderSelection
                                          .QuantityItem(
                                          com.flashticket.booking_service.support.BookingFixtures
                                              .TICKET,
                                          1)))));
                  factory.set(context.getBean(EntityManagerFactory.class));
                  assertThatThrownBy(() -> orders.getOrder("buyer", created.getOrderId()))
                      .isInstanceOf(
                          com.flashticket.booking_service.exception.BusinessException.class);
                  var stale = cache.getOrders("buyer", null, 0, 10);
                  assertThat(stale.getItems()).isEmpty();
                  String payloadKey = "lag:buyer:YnV5ZXI:data:G2:state:ALL:page:0:size:10";
                  verify(redis).set(eq(payloadKey), anyString(), eq(Duration.ofSeconds(10)));
                  assertThat(observations).isNotEmpty();
                  for (var observed : observations)
                    assertThat(observed.getFirst()).isEqualTo("true");
                  factory.set(null);
                  psql(standby, "select pg_wal_replay_resume()");
                  String committed = psql(primary, "select pg_current_wal_flush_lsn()");
                  Awaitility.await()
                      .atMost(Duration.ofSeconds(15))
                      .untilAsserted(
                          () ->
                              assertThat(
                                      psql(
                                          standby,
                                          "select pg_last_wal_replay_lsn() >= '"
                                              + committed
                                              + "'::pg_lsn"))
                                  .isEqualTo("t"));
                  // Boundary mock trả cache miss; expiry thật đã có BookingCacheExpiryIT.
                  assertThat(cache.getOrders("buyer", null, 0, 10).getItems())
                      .extracting(
                          com.flashticket.booking_service.dto.response.OrderView::getOrderId)
                      .containsExactly(created.getOrderId());
                } finally {
                  factory.set(null);
                  psql(standby, "select pg_wal_replay_resume()");
                }
              });
    } finally {
      TimeZone.setDefault(previousZone);
    }
  }

  @Test
  void keepsOrderMutationsAndTheirResponsesOnPrimary() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    var previousZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try (var network = Network.newNetwork();
        var primary = primary(network, replicationPassword, true);
        var standby = standby(network, replicationPassword, true)) {
      startReplication(primary, standby);
      initializeBookingSchema(primary, standby);
      var factory = new AtomicReference<EntityManagerFactory>();
      var observations = new ArrayList<List<String>>();
      bookingContext(primary, standby)
          .withBean(
              HibernatePropertiesCustomizer.class,
              () ->
                  properties ->
                      properties.put(
                          JdbcSettings.STATEMENT_INSPECTOR, routingWitness(factory, observations)))
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var sales =
                    context.getBean(
                        com.flashticket.booking_service.availability.service.AvailabilityService
                            .class);
                var orders =
                    context.getBean(
                        com.flashticket.booking_service.order.service.OrderService.class);
                var promotions =
                    context.getBean(
                        com.flashticket.booking_service.promotion.service.PromotionService.class);
                var now = Instant.now();
                for (String mode : List.of("QUANTITY", "STANDING", "SEATED")) {
                  UUID event = UUID.randomUUID();
                  UUID ticket = UUID.randomUUID();
                  UUID sector = UUID.randomUUID();
                  UUID seat = UUID.randomUUID();
                  var configuration =
                      com.flashticket.booking_service.support.BookingFixtures.sales();
                  configuration =
                      com.flashticket.booking_service.support.BookingFixtures.with(
                          configuration, "eventId", event);
                  configuration =
                      com.flashticket.booking_service.support.BookingFixtures.with(
                          configuration, "saleStartsAt", now.minusSeconds(3600));
                  configuration =
                      com.flashticket.booking_service.support.BookingFixtures.with(
                          configuration, "saleEndsAt", now.plusSeconds(3600));
                  configuration =
                      com.flashticket.booking_service.support.BookingFixtures.with(
                          configuration, "eventStartsAt", now.plusSeconds(7200));
                  configuration =
                      com.flashticket.booking_service.support.BookingFixtures.with(
                          configuration, "eventEndsAt", now.plusSeconds(10800));
                  configuration =
                      com.flashticket.booking_service.support.BookingFixtures.with(
                          configuration,
                          "mode",
                          mode.equals("QUANTITY")
                              ? com.flashticket.booking_service.enums.SalesMode.QUANTITY
                              : com.flashticket.booking_service.enums.SalesMode.SEAT_MAP);
                  configuration =
                      com.flashticket.booking_service.support.BookingFixtures.with(
                          configuration,
                          "ticketTypes",
                          List.of(
                              new com.flashticket.booking_service.dto.snapshot.SalesConfiguration
                                  .TicketTypeConfig(
                                  ticket,
                                  "Standard",
                                  "100",
                                  Currency.VND,
                                  mode.equals("QUANTITY") ? null : sector,
                                  mode.equals("SEATED") ? null : "20",
                                  null)));
                  if (!mode.equals("QUANTITY")) {
                    configuration =
                        com.flashticket.booking_service.support.BookingFixtures.with(
                            configuration,
                            "sectors",
                            List.of(
                                new com.flashticket.booking_service.dto.snapshot.SalesConfiguration
                                    .SectorConfig(
                                    sector,
                                    mode.equals("STANDING")
                                        ? com.flashticket.booking_service.enums.SectorType.STANDING
                                        : com.flashticket.booking_service.enums.SectorType.SEATED,
                                    mode.equals("STANDING") ? "20" : "1")));
                  }
                  if (mode.equals("SEATED")) {
                    configuration =
                        com.flashticket.booking_service.support.BookingFixtures.with(
                            configuration,
                            "seats",
                            List.of(
                                new com.flashticket.booking_service.dto.snapshot.SalesConfiguration
                                    .SeatConfig(seat, sector, ticket, "A1", "A", "1", false)));
                  }
                  configuration =
                      com.flashticket.booking_service.support.BookingFixtures.with(
                          configuration,
                          "promotions",
                          List.of(
                              new com.flashticket.booking_service.dto.snapshot.PromotionConfig(
                                  UUID.randomUUID(),
                                  "SAVE",
                                  now.minusSeconds(60),
                                  now.plusSeconds(3600),
                                  "10",
                                  1,
                                  new com.flashticket.booking_service.dto.snapshot.PromotionConfig
                                      .PercentDiscount("PERCENT", 10))));
                  sales.synchronizeSalesConfiguration(
                      new com.flashticket.booking_service.dto.message.Envelope<>(
                          UUID.randomUUID(),
                          "event.sales-configured.v1",
                          1,
                          event,
                          "1",
                          now,
                          UUID.randomUUID(),
                          null,
                          null,
                          configuration));
                  com.flashticket.booking_service.dto.request.OrderSelection selection =
                      switch (mode) {
                        case "QUANTITY" ->
                            new com.flashticket.booking_service.dto.request.OrderSelection
                                .QuantitySelection(
                                List.of(
                                    new com.flashticket.booking_service.dto.request.OrderSelection
                                        .QuantityItem(ticket, 1)));
                        case "STANDING" ->
                            new com.flashticket.booking_service.dto.request.OrderSelection
                                .StandingSelection(
                                sector,
                                List.of(
                                    new com.flashticket.booking_service.dto.request.OrderSelection
                                        .QuantityItem(ticket, 1)));
                        default ->
                            new com.flashticket.booking_service.dto.request.OrderSelection
                                .SeatedSelection(sector, List.of(seat));
                      };
                  var request =
                      new com.flashticket.booking_service.dto.request.CreateOrderRequest(
                          event, "buyer@example.test", selection);
                  String buyer = "writer-" + mode;
                  UUID key = UUID.randomUUID();
                  observations.clear();
                  factory.set(context.getBean(EntityManagerFactory.class));
                  var created = orders.createOrder(buyer, key, request);
                  var replayed = orders.createOrder(buyer, key, request);
                  assertThat(replayed.getOrderId()).isEqualTo(created.getOrderId());
                  var cancelled = orders.cancelOrder(buyer, created.getOrderId());
                  assertThat(cancelled.getState())
                      .isEqualTo(com.flashticket.booking_service.enums.OrderState.CANCELLED);
                  var second = orders.createOrder(buyer, UUID.randomUUID(), request);
                  var discounted =
                      promotions.applyPromotionToOrder(
                          buyer,
                          second.getOrderId(),
                          new com.flashticket.booking_service.dto.request.ApplyPromotionRequest(
                              "SAVE"));
                  assertThat(discounted.getTotal()).isEqualTo("90");
                  var frozen = orders.preparePurchaseSnapshot(buyer, second.getOrderId());
                  assertThat(frozen.total()).isEqualTo("90");
                  assertThat(observations).as(mode + " mutations/response SQL").isNotEmpty();
                  for (var observed : observations)
                    assertThat(observed.getFirst()).as(mode).isEqualTo("false");
                  factory.set(null);
                }
              });
    } finally {
      TimeZone.setDefault(previousZone);
    }
  }

  @Test
  void keepsConsumerAndPerOrderMutationsOnPrimary() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    var previousZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try (var network = Network.newNetwork();
        var primary = primary(network, replicationPassword, true);
        var standby = standby(network, replicationPassword, true)) {
      startReplication(primary, standby);
      initializeBookingSchema(primary, standby);
      var factory = new AtomicReference<EntityManagerFactory>();
      var observations = new ArrayList<List<String>>();
      bookingContext(primary, standby)
          .withBean(
              HibernatePropertiesCustomizer.class,
              () ->
                  properties ->
                      properties.put(
                          JdbcSettings.STATEMENT_INSPECTOR, routingWitness(factory, observations)))
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var sales =
                    context.getBean(
                        com.flashticket.booking_service.availability.service.AvailabilityService
                            .class);
                var orders =
                    context.getBean(
                        com.flashticket.booking_service.order.service.OrderService.class);
                var now = Instant.now();
                var configuration = com.flashticket.booking_service.support.BookingFixtures.sales();
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "saleStartsAt", now.minusSeconds(3600));
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "saleEndsAt", now.plusSeconds(3600));
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "eventStartsAt", now.plusSeconds(7200));
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "eventEndsAt", now.plusSeconds(10800));
                var event = configuration.eventId();
                factory.set(context.getBean(EntityManagerFactory.class));
                sales.synchronizeSalesConfiguration(
                    new com.flashticket.booking_service.dto.message.Envelope<>(
                        UUID.randomUUID(),
                        "event.sales-configured.v1",
                        1,
                        event,
                        "1",
                        now,
                        UUID.randomUUID(),
                        null,
                        null,
                        configuration));
                assertThat(observations).isNotEmpty();
                for (var observed : observations)
                  assertThat(observed.getFirst()).isEqualTo("false");
                for (String outcome : List.of("completed", "failed", "expiry", "event-cancel")) {
                  observations.clear();
                  ReflectionTestUtils.setField(
                      (Object)
                          org.springframework.test.util.AopTestUtils.getUltimateTargetObject(
                              orders),
                      "reservationHoldDuration",
                      outcome.equals("expiry") ? Duration.ofSeconds(1) : Duration.ofMinutes(15));
                  var created =
                      orders.createOrder(
                          outcome,
                          UUID.randomUUID(),
                          new com.flashticket.booking_service.dto.request.CreateOrderRequest(
                              event,
                              "buyer@example.test",
                              new com.flashticket.booking_service.dto.request.OrderSelection
                                  .QuantitySelection(
                                  List.of(
                                      new com.flashticket.booking_service.dto.request.OrderSelection
                                          .QuantityItem(
                                          com.flashticket.booking_service.support.BookingFixtures
                                              .TICKET,
                                          1)))));
                  if (outcome.equals("expiry")) {
                    Awaitility.await()
                        .atMost(Duration.ofSeconds(5))
                        .untilAsserted(
                            () -> assertThat(Instant.now()).isAfter(created.getExpiresAt()));
                    orders.expireOrder(created.getOrderId());
                  } else if (outcome.equals("event-cancel")) {
                    var cancellation =
                        new com.flashticket.booking_service.dto.message.EventCancellation(
                            event,
                            UUID.randomUUID(),
                            "1",
                            now,
                            "admin",
                            com.flashticket.booking_service.support.BookingFixtures.with(
                                configuration,
                                "eventStatus",
                                com.flashticket.booking_service.dto.snapshot.SalesConfiguration
                                    .EventStatus.CANCELLED),
                            new com.flashticket.booking_service.dto.message.EventCancellation
                                .AccessConfiguration(
                                event,
                                "organizer",
                                com.flashticket.booking_service.dto.snapshot.SalesConfiguration
                                    .EventStatus.CANCELLED,
                                configuration.eventStartsAt(),
                                configuration.eventEndsAt(),
                                "1"));
                    sales.processEventCancellation(
                        new com.flashticket.booking_service.dto.message.Envelope<>(
                            UUID.randomUUID(),
                            "event.cancelled.v1",
                            1,
                            event,
                            "1",
                            now,
                            UUID.randomUUID(),
                            null,
                            null,
                            cancellation));
                    orders.cancelOrderForEventCancellation(created.getOrderId());
                  } else {
                    var frozen = orders.preparePurchaseSnapshot(outcome, created.getOrderId());
                    UUID charge = UUID.randomUUID();
                    var accept =
                        new com.flashticket.booking_service.dto.message.Envelope<>(
                            UUID.randomUUID(),
                            "booking.accept-payment.v1",
                            1,
                            created.getOrderId(),
                            frozen.sourceOrderVersion(),
                            now,
                            UUID.randomUUID(),
                            null,
                            null,
                            new com.flashticket.booking_service.dto.message.AcceptPayment(
                                created.getOrderId(),
                                charge,
                                UUID.randomUUID(),
                                frozen.total(),
                                frozen.currency(),
                                frozen.sourceOrderVersion()));
                    assertThat(orders.acceptPayment(accept).outcome())
                        .isEqualTo(
                            com.flashticket.booking_service.dto.message.PaymentDecision.Outcome
                                .ACCEPTED);
                    orders.acceptPayment(accept);
                    boolean completed = outcome.equals("completed");
                    var result =
                        new com.flashticket.booking_service.dto.message.Envelope<>(
                            UUID.randomUUID(),
                            completed ? "ticket.issued.v1" : "booking.issuance-failed.v1",
                            1,
                            created.getOrderId(),
                            frozen.sourceOrderVersion(),
                            now,
                            UUID.randomUUID(),
                            null,
                            null,
                            new com.flashticket.booking_service.dto.message.BookingIssuanceResult(
                                created.getOrderId(),
                                charge,
                                UUID.randomUUID(),
                                completed
                                    ? com.flashticket.booking_service.dto.message
                                        .BookingIssuanceResult.State.COMPLETED
                                    : com.flashticket.booking_service.dto.message
                                        .BookingIssuanceResult.State.FAILED,
                                completed ? 1 : 0,
                                completed ? null : "ERROR"));
                    orders.processBookingIssuanceResult(result);
                    orders.processBookingIssuanceResult(result);
                  }
                  assertThat(observations).as(outcome).isNotEmpty();
                  for (var observed : observations)
                    assertThat(observed.getFirst()).as(outcome).isEqualTo("false");
                }
                factory.set(null);
              });
    } finally {
      TimeZone.setDefault(previousZone);
    }
  }

  @Test
  void keepsOutboxPublicationOnPrimary() throws Exception {
    String replicationPassword = UUID.randomUUID().toString();
    var previousZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try (var network = Network.newNetwork();
        var primary = primary(network, replicationPassword, true);
        var standby = standby(network, replicationPassword, true)) {
      startReplication(primary, standby);
      initializeBookingSchema(primary, standby);
      var factory = new AtomicReference<EntityManagerFactory>();
      var observations = new ArrayList<List<String>>();
      bookingContext(primary, standby)
          .withBean(
              HibernatePropertiesCustomizer.class,
              () ->
                  properties ->
                      properties.put(
                          JdbcSettings.STATEMENT_INSPECTOR, routingWitness(factory, observations)))
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var rabbit =
                    context.getBean(org.springframework.amqp.rabbit.core.RabbitTemplate.class);
                when(rabbit.getMessageConverter())
                    .thenReturn(
                        new org.springframework.amqp.support.converter.JacksonJsonMessageConverter(
                            context.getBean(JsonMapper.class)));
                org.mockito.Mockito.doAnswer(
                        invocation -> {
                          assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                              .isFalse();
                          org.springframework.amqp.rabbit.connection.CorrelationData correlation =
                              invocation.getArgument(3);
                          correlation
                              .getFuture()
                              .complete(
                                  new org.springframework.amqp.rabbit.connection.CorrelationData
                                      .Confirm(true, null));
                          return null;
                        })
                    .when(rabbit)
                    .send(
                        anyString(),
                        anyString(),
                        org.mockito.ArgumentMatchers.any(
                            org.springframework.amqp.core.Message.class),
                        org.mockito.ArgumentMatchers.any(
                            org.springframework.amqp.rabbit.connection.CorrelationData.class));
                var mapper =
                    context.getBean(
                        com.flashticket.booking_service.mapper.OutboxMessageMapper.class);
                var repository =
                    context.getBean(
                        com.flashticket.booking_service.messaging.repository.OutboxMessageRepository
                            .class);
                UUID id = UUID.randomUUID();
                var row =
                    mapper.toEntity(
                        new com.flashticket.booking_service.dto.message.Envelope<>(
                            id,
                            "booking.order-completed.v1",
                            1,
                            com.flashticket.booking_service.support.BookingFixtures.ORDER,
                            "1",
                            Instant.now().minusSeconds(60),
                            UUID.randomUUID(),
                            null,
                            null,
                            new com.flashticket.booking_service.dto.message.OrderCompleted(
                                com.flashticket.booking_service.support.BookingFixtures.ORDER,
                                UUID.randomUUID(),
                                UUID.randomUUID(),
                                1)));
                new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .executeWithoutResult(status -> repository.save(row));
                factory.set(context.getBean(EntityManagerFactory.class));
                var publisher =
                    context.getBean(
                        com.flashticket.booking_service.messaging.BookingOutboxWorker.class);
                publisher.publishDueBookingMessages();
                publisher.publishDueBookingMessages();
                assertThat(observations).isNotEmpty();
                for (var observed : observations)
                  assertThat(observed.getFirst()).isEqualTo("false");
                var service =
                    context.getBean(
                        com.flashticket.booking_service.messaging.service.MessagingService.class);
                var stored =
                    new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                        .execute(status -> repository.findLockedByMessageId(id).orElseThrow());
                assertThat(stored.getPublishedAt()).isNotNull();
                // Retry cũng phải lấy physical writer, không chỉ claim/mark.
                new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .executeWithoutResult(
                        status -> {
                          var locked = repository.findLockedByMessageId(id).orElseThrow();
                          locked.setPublishedAt(null);
                          repository.save(locked);
                        });
                service.rescheduleBookingMessage(id, stored.getAttempts(), "DEPENDENCY_TIMEOUT");
                new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .executeWithoutResult(
                        status ->
                            assertThat(
                                    repository
                                        .findLockedByMessageId(id)
                                        .orElseThrow()
                                        .getLastErrorCode())
                                .isEqualTo("DEPENDENCY_TIMEOUT"));
                for (var observed : observations)
                  assertThat(observed.getFirst()).isEqualTo("false");
                factory.set(null);
                verify(rabbit)
                    .send(
                        eq("business.ex"),
                        eq("booking.order-completed.v1"),
                        org.mockito.ArgumentMatchers.any(
                            org.springframework.amqp.core.Message.class),
                        org.mockito.ArgumentMatchers.any(
                            org.springframework.amqp.rabbit.connection.CorrelationData.class));
              });
    } finally {
      TimeZone.setDefault(previousZone);
    }
  }

  private static StatementInspector routingWitness(
      AtomicReference<EntityManagerFactory> factory, List<List<String>> observations) {
    return sql -> {
      if (factory.get() == null) return sql;
      assertThat(TransactionSynchronizationManager.isActualTransactionActive())
          .as("Business SQL phải thuộc transaction được quan sát")
          .isTrue();
      var holder =
          (EntityManagerHolder) TransactionSynchronizationManager.getResource(factory.get());
      assertThat(holder).as("EntityManager gắn với transaction nghiệp vụ").isNotNull();
      var connection =
          holder
              .getEntityManager()
              .unwrap(SessionImplementor.class)
              .getJdbcCoordinator()
              .getLogicalConnection()
              .getPhysicalConnection();
      // Cùng connection của Hibernate, không hỏi raw pool khác để suy luận nguồn query.
      try (var statement = connection.createStatement();
          var row =
              statement.executeQuery(
                  "select pg_is_in_recovery()::text, pg_backend_pid()::text, "
                      + "current_setting('transaction_isolation'), current_setting('transaction_read_only'), "
                      + "pg_current_snapshot()::text")) {
        assertThat(row.next()).isTrue();
        observations.add(
            List.of(
                row.getString(1),
                row.getString(2),
                row.getString(3),
                row.getString(4),
                row.getString(5),
                sql));
      } catch (SQLException failure) {
        throw new AssertionError("Không quan sát được physical connection nghiệp vụ", failure);
      }
      return sql;
    };
  }

  @Test
  void scansFreshWorkerCandidatesOnPrimaryWhileReplayIsPaused() throws Exception {
    var attributes =
        new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource();
    for (var repository :
        List.of(
            com.flashticket.booking_service.order.repository.OrderRepository.class,
            com.flashticket.booking_service.messaging.repository.OutboxMessageRepository.class)) {
      for (var method : repository.getDeclaredMethods()) {
        if (!List.of(
                "findExpiredOrderCandidates",
                "findExpiredOrderCandidatesAfter",
                "findEventCancellationCandidates",
                "findEventCancellationCandidatesAfter",
                "findDueBookingMessageIds")
            .contains(method.getName())) continue;
        var attribute = attributes.getTransactionAttribute(method, repository);
        assertThat(attribute).as(method.getName() + " phải tự mở TX primary").isNotNull();
        assertThat(attribute.isReadOnly()).isFalse();
        assertThat(attribute.getPropagationBehavior())
            .isEqualTo(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRED);
      }
    }
    String replicationPassword = UUID.randomUUID().toString();
    var previousZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try (var network = Network.newNetwork();
        var primary = primary(network, replicationPassword, true);
        var standby = standby(network, replicationPassword, true)) {
      startReplication(primary, standby);
      initializeBookingSchema(primary, standby);
      var factory = new AtomicReference<EntityManagerFactory>();
      var observations = new ArrayList<List<String>>();
      bookingContext(primary, standby)
          .withBean(
              HibernatePropertiesCustomizer.class,
              () ->
                  properties ->
                      properties.put(
                          JdbcSettings.STATEMENT_INSPECTOR, routingWitness(factory, observations)))
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var sales =
                    context.getBean(
                        com.flashticket.booking_service.availability.service.AvailabilityService
                            .class);
                var orders =
                    context.getBean(
                        com.flashticket.booking_service.order.service.OrderService.class);
                var repository =
                    context.getBean(
                        com.flashticket.booking_service.order.repository.OrderRepository.class);
                var outbox =
                    context.getBean(
                        com.flashticket.booking_service.messaging.repository.OutboxMessageRepository
                            .class);
                var now = Instant.now();
                var configuration = com.flashticket.booking_service.support.BookingFixtures.sales();
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "saleStartsAt", now.minusSeconds(3600));
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "saleEndsAt", now.plusSeconds(3600));
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "eventStartsAt", now.plusSeconds(7200));
                configuration =
                    com.flashticket.booking_service.support.BookingFixtures.with(
                        configuration, "eventEndsAt", now.plusSeconds(10800));
                var event = configuration.eventId();
                sales.synchronizeSalesConfiguration(
                    new com.flashticket.booking_service.dto.message.Envelope<>(
                        UUID.randomUUID(),
                        "event.sales-configured.v1",
                        1,
                        event,
                        "1",
                        now,
                        UUID.randomUUID(),
                        null,
                        null,
                        configuration));
                String baseline = psql(primary, "select pg_current_wal_flush_lsn()");
                Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .untilAsserted(
                        () ->
                            assertThat(
                                    psql(
                                        standby,
                                        "select pg_last_wal_replay_lsn() >= '"
                                            + baseline
                                            + "'::pg_lsn"))
                                .isEqualTo("t"));
                psql(standby, "select pg_wal_replay_pause()");
                try {
                  ReflectionTestUtils.setField(
                      (Object)
                          org.springframework.test.util.AopTestUtils.getUltimateTargetObject(
                              orders),
                      "reservationHoldDuration",
                      Duration.ofSeconds(1));
                  var order =
                      orders.createOrder(
                          "scan-buyer",
                          UUID.randomUUID(),
                          new com.flashticket.booking_service.dto.request.CreateOrderRequest(
                              event,
                              "buyer@example.test",
                              new com.flashticket.booking_service.dto.request.OrderSelection
                                  .QuantitySelection(
                                  List.of(
                                      new com.flashticket.booking_service.dto.request.OrderSelection
                                          .QuantityItem(
                                          com.flashticket.booking_service.support.BookingFixtures
                                              .TICKET,
                                          1)))));
                  Awaitility.await()
                      .atMost(Duration.ofSeconds(5))
                      .untilAsserted(() -> assertThat(Instant.now()).isAfter(order.getExpiresAt()));
                  psql(
                      primary,
                      "update booking_schema.tbl_event_sales_snapshots set event_status='CANCELLED' where event_id='"
                          + event
                          + "'");
                  UUID messageId = UUID.randomUUID();
                  var mapper =
                      context.getBean(
                          com.flashticket.booking_service.mapper.OutboxMessageMapper.class);
                  var message =
                      mapper.toEntity(
                          new com.flashticket.booking_service.dto.message.Envelope<>(
                              messageId,
                              "booking.payment-decision.v1",
                              1,
                              order.getOrderId(),
                              "1",
                              now.minusSeconds(60),
                              UUID.randomUUID(),
                              null,
                              null,
                              new com.flashticket.booking_service.dto.message.PaymentDecision(
                                  order.getOrderId(),
                                  UUID.randomUUID(),
                                  now,
                                  com.flashticket.booking_service.dto.message.PaymentDecision
                                      .Outcome.LATE,
                                  null)));
                  new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                      .executeWithoutResult(status -> outbox.save(message));
                  factory.set(context.getBean(EntityManagerFactory.class));
                  var page = org.springframework.data.domain.PageRequest.of(0, 10);
                  assertThat(
                          repository.findExpiredOrderCandidates(
                              com.flashticket.booking_service.enums.OrderState.PENDING_PAYMENT,
                              Instant.now(),
                              page))
                      .extracting(
                          com.flashticket.booking_service.dto.projection.ExpiredOrderCandidate
                              ::getOrderId)
                      .contains(order.getOrderId());
                  assertThat(
                          repository.findExpiredOrderCandidatesAfter(
                              com.flashticket.booking_service.enums.OrderState.PENDING_PAYMENT,
                              Instant.now(),
                              now.minusSeconds(3600),
                              new UUID(0, 0),
                              page))
                      .isNotEmpty();
                  assertThat(repository.findEventCancellationCandidates(page)).isNotEmpty();
                  assertThat(
                          repository.findEventCancellationCandidatesAfter(
                              new UUID(0, 0), new UUID(0, 0), page))
                      .isNotEmpty();
                  assertThat(
                          outbox.findDueBookingMessageIds(
                              List.of("booking.payment-decision.v1"), Instant.now(), page))
                      .contains(messageId);
                  assertThat(observations).hasSizeGreaterThanOrEqualTo(5);
                  for (var observed : observations)
                    assertThat(observed.getFirst()).isEqualTo("false");
                  factory.set(null);
                  assertThat(repository.currentDatabaseTime()).isNotNull();
                  assertThat(
                          new JdbcTemplate(context.getBean(DataSource.class))
                              .queryForObject("select pg_is_in_recovery()", Boolean.class))
                      .isFalse();
                } finally {
                  factory.set(null);
                  psql(standby, "select pg_wal_replay_resume()");
                }
              });
    } finally {
      TimeZone.setDefault(previousZone);
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  @EntityScan(basePackageClasses = Order.class)
  @EnableJpaRepositories(basePackages = "com.flashticket.booking_service")
  static class BookingJpaFixture {}

  private static void initializeBookingSchema(
      GenericContainer<?> primary, GenericContainer<?> standby)
      throws IOException, InterruptedException {
    psql(
        primary,
        """
        create role booking_owner nologin;
        create schema booking_schema authorization booking_owner;
        create extension pg_stat_statements;
        """);
    Path repository = Path.of(System.getProperty("basedir", ".")).resolve("../..").normalize();
    primary.copyFileToContainer(
        MountableFile.forHostPath(
            repository
                .resolve("docs/architecture/data/postgres/20-booking.sql")
                .toAbsolutePath()
                .toString()),
        "/tmp/20-booking.sql");
    primary.copyFileToContainer(
        MountableFile.forHostPath(
            repository.resolve("services/99-table-prefix.sql").toAbsolutePath().toString()),
        "/tmp/99-table-prefix.sql");
    var result =
        primary.execInContainer(
            "psql",
            "-X",
            "-w",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            "postgres",
            "-d",
            "booking_db",
            "-f",
            "/tmp/20-booking.sql",
            "-f",
            "/tmp/99-table-prefix.sql");
    assertThat(result.getExitCode()).withFailMessage(result.getStderr()).isZero();
    Awaitility.await()
        .atMost(Duration.ofSeconds(15))
        .untilAsserted(
            () ->
                assertThat(
                        psql(
                            standby, "select to_regclass('booking_schema.tbl_orders') is not null"))
                    .isEqualTo("t"));
  }

  private static ApplicationContextRunner bookingContext(
      GenericContainer<?> primary, GenericContainer<?> standby) {
    String password = primary.getEnvMap().get("POSTGRES_PASSWORD");
    return new ApplicationContextRunner()
        .withInitializer(
            context ->
                context
                    .getBeanFactory()
                    .setConversionService(ApplicationConversionService.getSharedInstance()))
        .withConfiguration(
            AutoConfigurations.of(
                DataSourceAutoConfiguration.class,
                HibernateJpaAutoConfiguration.class,
                TransactionAutoConfiguration.class,
                JacksonAutoConfiguration.class,
                ValidationAutoConfiguration.class))
        .withUserConfiguration(
            BookingJpaFixture.class,
            BookingDataSourceConfig.class,
            BookingJsonConfig.class,
            OrderServiceImpl.class,
            OrderViewAssembler.class,
            OrderMapperImpl.class,
            OutboxMessageMapperImpl.class,
            MappingValueConverter.class,
            SalesStatisticsCacheService.class,
            com.flashticket.booking_service.order.service.SalesSummaryCacheService.class,
            com.flashticket.booking_service.order.service.BuyerOrdersCacheService.class,
            com.flashticket.booking_service.availability.service.impl.AvailabilityServiceImpl.class,
            com.flashticket.booking_service.availability.service.AvailabilityCacheService.class,
            com.flashticket.booking_service.promotion.service.impl.PromotionServiceImpl.class,
            com.flashticket.booking_service.messaging.service.impl.MessagingServiceImpl.class,
            com.flashticket.booking_service.messaging.BookingOutboxWorker.class)
        .withBean(SimpleMeterRegistry.class)
        .withBean(
            org.springframework.amqp.rabbit.core.RabbitTemplate.class,
            () -> mock(org.springframework.amqp.rabbit.core.RabbitTemplate.class))
        .withBean(
            com.flashticket.booking_service.cache.CacheInvalidationOutbox.class,
            () -> mock(com.flashticket.booking_service.cache.CacheInvalidationOutbox.class))
        .withBean(RedisService.class, () -> mock(RedisService.class))
        .withPropertyValues(
            "app.db.write.jdbc-url=jdbc:postgresql://127.0.0.1:%d/booking_db?sslmode=disable&targetServerType=primary"
                .formatted(primary.getMappedPort(5432)),
            "app.db.write.username=postgres",
            "app.db.write.password=" + password,
            "app.db.write.connection-init-sql=SET ROLE booking_owner",
            "app.db.write.maximum-pool-size=5",
            "app.db.write.minimum-idle=0",
            "app.db.read.jdbc-url=jdbc:postgresql://127.0.0.1:%d/booking_db?sslmode=disable&targetServerType=secondary"
                .formatted(standby.getMappedPort(5432)),
            "app.db.read.username=postgres",
            "app.db.read.password=" + password,
            "app.db.read.connection-init-sql=SET ROLE booking_owner",
            "app.db.read.read-only=true",
            "app.db.read.minimum-idle=0",
            "app.db.read.maximum-pool-size=2",
            "app.db.read.connection-timeout=5000",
            "spring.jpa.hibernate.ddl-auto=none",
            "spring.jpa.properties.hibernate.default_schema=booking_schema",
            "spring.jpa.properties.hibernate.type.json_format_mapper=jackson3",
            "booking.reservation.hold-duration=PT15M",
            "booking.reservation.lock-timeout=5s",
            "booking.sales-statistics-cache.ttl=PT0S",
            "booking.sales-summary-cache.ttl=PT0S",
            "booking.availability-cache.ttl=PT0S",
            "booking.buyer-orders-cache.ttl=PT0S");
  }

  private static List<Long> chartQueryCounts(GenericContainer<?> postgres)
      throws IOException, InterruptedException {
    // Chỉ đếm aggregate gốc trên từng server, không dùng counter quyết định của app.
    String counts =
        psql(
            postgres,
            """
        select coalesce(sum(calls) filter (where query ilike '%sum(%.total)%' and query ilike '% from booking_schema.tbl_orders %'), 0)
               || ',' ||
               coalesce(sum(calls) filter (where query ilike '%sum(%.quantity)%' and query ilike '% from booking_schema.tbl_order_items %'), 0)
        from public.pg_stat_statements
        where dbid = (select oid from pg_database where datname = current_database())
          and toplevel and lower(query) like 'select %'
          and query ilike '%group by%' and query ilike '%tbl_event_sales_snapshots%'
          and query not ilike '%pg_stat_statements%'
        """);
    return Arrays.stream(counts.split(",")).map(Long::parseLong).toList();
  }

  private static GenericContainer<?> primary(
      Network network, String replicationPassword, boolean exposeJdbc) {
    var primary =
        new GenericContainer<>("postgres:16.15")
            .withNetwork(network)
            .withNetworkAliases("booking-b4-primary")
            .withEnv("POSTGRES_DB", "booking_db")
            .withEnv("POSTGRES_PASSWORD", UUID.randomUUID().toString())
            .withEnv("POSTGRES_INITDB_ARGS", "--auth-local=trust --auth-host=scram-sha-256")
            .withEnv("BOOKING_TEST_REPLICATION_PASSWORD", replicationPassword)
            .withCommand("postgres", "-c", "wal_level=replica", "-c", "wal_keep_size=64MB")
            .waitingFor(
                Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2));
    if (exposeJdbc) {
      primary
          .withCommand(
              "postgres",
              "-c",
              "wal_level=replica",
              "-c",
              "wal_keep_size=64MB",
              "-c",
              "shared_preload_libraries=pg_stat_statements")
          .withExposedPorts(5432)
          .withCreateContainerCmdModifier(
              cmd ->
                  cmd.getHostConfig()
                      .withPortBindings(
                          new PortBinding(
                              Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(5432))));
    }
    return primary;
  }

  private static GenericContainer<?> standby(
      Network network, String replicationPassword, boolean exposeJdbc) {
    var standby =
        new GenericContainer<>("postgres:16.15")
            .withNetwork(network)
            .withEnv("PGDATA", "/var/lib/postgresql/data/standby")
            .withEnv("BOOKING_TEST_REPLICATION_PASSWORD", replicationPassword)
            .withCommand(
                "bash",
                "-euc",
                """
                    install -d -m 700 -o postgres -g postgres "$PGDATA"
                    passfile=/var/lib/postgresql/data/standby.pgpass
                    umask 077
                    printf 'booking-b4-primary:5432:*:booking_b4_replicator:%s\\n' \
                      "$BOOKING_TEST_REPLICATION_PASSWORD" > "$passfile"
                    chown postgres:postgres "$passfile"
                    unset BOOKING_TEST_REPLICATION_PASSWORD
                    gosu postgres pg_basebackup \
                      --dbname="host=booking-b4-primary port=5432 user=booking_b4_replicator passfile=$passfile connect_timeout=5" \
                      --pgdata="$PGDATA" -X stream -R --no-password
                    if [ "$1" = true ]; then
                      set -- -c shared_preload_libraries=pg_stat_statements
                    else
                      set --
                    fi
                    exec docker-entrypoint.sh postgres -c hot_standby=on "$@"
                    """,
                "standby-bootstrap",
                Boolean.toString(exposeJdbc))
            .waitingFor(
                Wait.forLogMessage(
                    ".*database system is ready to accept read-only connections.*\\n", 1));
    if (exposeJdbc) {
      standby
          .withExposedPorts(5432)
          .withCreateContainerCmdModifier(
              cmd ->
                  cmd.getHostConfig()
                      .withPortBindings(
                          new PortBinding(
                              Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(5432))));
    }
    return standby;
  }

  private static void startReplication(GenericContainer<?> primary, GenericContainer<?> standby)
      throws IOException, InterruptedException {
    primary.start();
    assertThat(psql(primary, "select pg_is_in_recovery()")).isEqualTo("f");
    var replicationSetup =
        primary.execInContainer(
            "bash",
            "-euc",
            """
              psql -X -w -q -v ON_ERROR_STOP=1 -U postgres -d booking_db <<'SQL'
              \\getenv replication_password BOOKING_TEST_REPLICATION_PASSWORD
              CREATE ROLE booking_b4_replicator WITH LOGIN REPLICATION PASSWORD :'replication_password';
              SQL
              printf '\\nhost replication booking_b4_replicator samenet scram-sha-256\\n' >> "$PGDATA/pg_hba.conf"
              psql -X -w -q -v ON_ERROR_STOP=1 -U postgres -d booking_db -c 'SELECT pg_reload_conf()'
              """);
    assertThat(replicationSetup.getExitCode()).as("Cấu hình replication của fixture").isZero();
    standby.start();
    assertThat(psql(standby, "select pg_is_in_recovery()")).isEqualTo("t");
    Awaitility.await()
        .atMost(Duration.ofSeconds(15))
        .untilAsserted(
            () ->
                assertThat(
                        psql(
                            standby,
                            "select status from pg_stat_wal_receiver where sender_host = 'booking-b4-primary'"))
                    .isEqualTo("streaming"));
  }

  private static String psql(GenericContainer<?> postgres, String sql)
      throws IOException, InterruptedException {
    var result =
        postgres.execInContainer(
            "psql",
            "-X",
            "-w",
            "-qAt",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            "postgres",
            "-d",
            "booking_db",
            "-c",
            sql);
    assertThat(result.getExitCode()).withFailMessage(result.getStderr()).isZero();
    return result.getStdout().strip();
  }
}
