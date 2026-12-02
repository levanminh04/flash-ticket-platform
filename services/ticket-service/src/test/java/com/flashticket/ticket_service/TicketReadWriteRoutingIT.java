package com.flashticket.ticket_service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.flashticket.ticket_service.access.repository.EventAccessSnapshotRepository;
import com.flashticket.ticket_service.application.TicketService;
import com.flashticket.ticket_service.entity.EventAccessSnapshot;
import com.flashticket.ticket_service.enums.EventState;
import com.flashticket.ticket_service.issuance.repository.IssuanceRepository;
import com.flashticket.ticket_service.web.TicketProblem;
import com.flashticket.ticket_service.worker.TicketDeliveryWorker;
import com.flashticket.ticket_service.worker.TicketEmailComposer;
import com.flashticket.ticket_service.worker.TicketOutboxPublisher;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.hibernate.Session;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(
    classes = TicketServiceApplication.class,
    properties = "spring.config.location=classpath:service-config/application.yaml")
@AutoConfigureMockMvc
class TicketReadWriteRoutingIT {
  @Autowired DataSource dataSource;

  @Autowired
  com.flashticket.ticket_service.application.TicketListCacheService ticketListCacheService;

  @MockitoBean com.flashticket.ticket_service.redis.service.RedisService redisService;
  @Autowired EntityManagerFactory emf;
  @Autowired MockMvc mvc;
  @Autowired ConfigurableApplicationContext context;
  @Autowired EventAccessSnapshotRepository accessRepository;
  @Autowired IssuanceRepository issuanceRepository;

  @MockitoSpyBean(name = "transactionManager")
  JpaTransactionManager manager;

  @MockitoSpyBean(name = "ticketService")
  TicketService service;

  @MockitoBean JwtDecoder decoder;
  @MockitoBean JavaMailSender mail;
  @MockitoBean RabbitTemplate rabbit;
  // Không để scheduler gọi transaction-manager spy trong lúc test đang cấu hình stubbing.
  // Các ca invalidation vẫn gọi dispatcher/worker thật một cách tường minh.
  @MockitoBean org.springframework.scheduling.TaskScheduler taskScheduler;

  @TempDir Path temp;
  private TicketPostgresIT fixture;
  private final List<Map<String, Object>> observations = new ArrayList<>();
  private boolean replayPaused;
  private boolean readerStopped;

  private static Map<String, Object> fixtureProperties() throws Exception {
    String reader = System.getenv("TICKET_TEST_READER_DB_URL");
    String writer = System.getenv("TICKET_TEST_DB_URL");
    if (writer == null
        || !writer.matches("jdbc:postgresql://127\\.0\\.0\\.1:25432/ticket_test_[a-f0-9]+")
        || !Objects.equals(reader, writer.replace(":25432/", ":25433/"))) {
      throw new IllegalStateException("Dedicated physical Ticket pair required");
    }
    String fixtureId = Objects.requireNonNull(System.getenv("FIXTURE_ID"));
    String fixtureReader = Objects.requireNonNull(System.getenv("FIXTURE_READER"));
    if (!fixtureId.matches("[a-f0-9]{12}")
        || !fixtureReader.equals("ticket-replica-" + fixtureId + "-reader")
        || !(writer.endsWith("/ticket_test_" + fixtureId)
            || ("true".equals(System.getenv("FIXTURE_SHARED_PRIMARY"))
                && "true".equals(System.getenv("GITHUB_ACTIONS"))
                && writer.endsWith("/ticket_test_c1")))) {
      throw new IllegalStateException("Owned physical Ticket fixture required");
    }
    var inspect =
        new ProcessBuilder(
                "docker", "inspect", "--format", "{{json .Config.Labels}}", fixtureReader)
            .redirectErrorStream(true)
            .start();
    if (!inspect.waitFor(10, TimeUnit.SECONDS)
        || inspect.exitValue() != 0
        || !TicketPostgresIT.JSON
            .readTree(
                new String(
                    inspect.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8))
            .path("flash-ticket.ticket-replica-fixture")
            .asText()
            .equals(fixtureId)) {
      throw new IllegalStateException("Physical Ticket fixture ownership mismatch");
    }
    TicketPostgresIT.database();
    TicketPostgresIT.jdbc.execute("GRANT USAGE ON SCHEMA ticket_schema TO ticket_owner");
    TicketPostgresIT.jdbc.execute(
        "GRANT ALL ON ALL TABLES IN SCHEMA ticket_schema TO ticket_owner");
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("spring.config.location", "classpath:service-config/application.yaml");
    properties.put("app.db.write.jdbc-url", writer);
    properties.put("app.db.read.jdbc-url", reader);
    for (String side : List.of("write", "read")) {
      properties.put(
          "app.db." + side + ".username", Objects.requireNonNull(System.getenv("PG_USER")));
      properties.put(
          "app.db." + side + ".password", Objects.requireNonNull(System.getenv("PG_PASSWORD")));
      properties.put("app.db." + side + ".data-source-properties.sslmode", "disable");
    }
    properties.put("ticket.features.business-enabled", true);
    properties.put("ticket.buyer-tickets-cache.ttl", "PT0S");
    properties.put("REDIS_HOST", "127.0.0.1");
    properties.put("REDIS_PORT", "1");
    properties.put("REDIS_PASSWORD", "fixture-only");
    properties.put("ticket.features.listeners-enabled", false);
    properties.put("ticket.features.workers-enabled", false);
    properties.put(
        "ticket.qr.key-ring-location",
        Objects.requireNonNull(System.getenv("TICKET_TEST_QR_KEY_RING_LOCATION")));
    properties.put("ticket.qr.active-key-version", "v1");
    properties.put("ticket.messaging.completed-result-message-type", "ticket.issued.v1");
    properties.put("ticket.messaging.completed-result-routing-key", "ticket.issued.v1");
    properties.put("ticket.messaging.failed-result-routing-key", "ticket.issuance-failed.v1");
    properties.put(
        "spring.security.oauth2.resourceserver.jwt.issuer-uri", "https://issuer.fixture/realm");
    properties.put(
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri", "https://issuer.fixture/certs");
    properties.put("spring.rabbitmq.host", "127.0.0.1");
    properties.put("spring.rabbitmq.port", 1);
    properties.put("spring.rabbitmq.password", "fixture-only");
    properties.put("spring.mail.host", "smtp.invalid");
    properties.put("spring.mail.port", 1);
    properties.put("spring.mail.username", "fixture@example.test");
    properties.put("spring.mail.password", "fixture-only");
    properties.put("management.health.mail.enabled", false);
    properties.put("eureka.client.enabled", false);
    properties.put("logging.level.root", "WARN");
    return properties;
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) throws Exception {
    fixtureProperties().forEach((key, value) -> registry.add(key, () -> value));
    registry.add("cache.invalidation-outbox.worker-enabled", () -> false);
  }

  private void drainCacheInvalidations() {
    var worker =
        context.getBean(com.flashticket.ticket_service.cache.CacheInvalidationWorker.class);
    Object target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(worker);
    var executor =
        (java.util.concurrent.ExecutorService)
            org.springframework.test.util.ReflectionTestUtils.getField(target, "executor");
    var writer =
        new org.springframework.jdbc.core.JdbcTemplate(
            context.getBean("writeDs", javax.sql.DataSource.class));
    org.awaitility.Awaitility.await()
        .atMost(java.time.Duration.ofSeconds(10))
        .untilAsserted(
            () -> {
              org.springframework.test.util.ReflectionTestUtils.setField(
                  target, "workerEnabled", true);
              try {
                worker.dispatchInvalidations();
                // Barrier cùng executor: kiểm DB sau khi batch thật đã kết thúc, không dựa vào
                // sleep.
                executor.submit(() -> {}).get(10, java.util.concurrent.TimeUnit.SECONDS);
              } finally {
                org.springframework.test.util.ReflectionTestUtils.setField(
                    target, "workerEnabled", false);
              }
              assertThat(
                      writer.queryForObject(
                          "select count(*) from ticket_schema.tbl_cache_invalidation_jobs",
                          Long.class))
                  .isZero();
            });
  }

  @BeforeEach
  void seedAndObserveTransactions() throws Exception {
    org.springframework.test.util.ReflectionTestUtils.setField(
        ticketListCacheService, "cacheTtl", Duration.ZERO);
    drainCacheInvalidations();
    reset(redisService);
    fixture = new TicketPostgresIT();
    fixture.temp = temp;
    fixture.setup();
    fixture.service = service;
    service.issue(fixture.issue());
    awaitReplay();
    observations.clear();
    clearInvocations(service, rabbit, mail);
    doAnswer(this::observeCompletion).when(manager).commit(any(TransactionStatus.class));
    doAnswer(this::observeCompletion).when(manager).rollback(any(TransactionStatus.class));
  }

  @AfterEach
  void restoreFixtureState() throws Exception {
    doCallRealMethod().when(manager).commit(any(TransactionStatus.class));
    doCallRealMethod().when(manager).rollback(any(TransactionStatus.class));
    try {
      if (readerStopped) setReaderRunning(true);
      if (replayPaused) setReplayPaused(false);
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(
          ticketListCacheService, "cacheTtl", Duration.ZERO);
      reset(redisService);
      TransactionSynchronizationManager.clear();
    }
  }

  @AfterAll
  static void closeFixturePool() {
    TicketPostgresIT.closePool();
  }

  private Object observeCompletion(InvocationOnMock invocation) throws Throwable {
    TransactionStatus status = invocation.getArgument(0);
    if (status.isNewTransaction() && TransactionSynchronizationManager.hasResource(dataSource)) {
      try {
        observations.add(
            new JdbcTemplate(dataSource)
                .queryForMap(
                    "SELECT pg_is_in_recovery() AS replica, pg_backend_pid() AS pid, current_user AS role, "
                        + "current_setting('transaction_read_only') AS read_only, current_setting('transaction_isolation') AS isolation"));
      } catch (RuntimeException unavailable) {
        observations.add(Map.of("unavailable", true));
      }
    }
    // Witness trước completion không tự chứng minh commit thành công; lỗi thật vẫn đi ra.
    return invocation.callRealMethod();
  }

  private void assertPhysicalRole(boolean expectedReplica, Callable<?> operation) throws Exception {
    observations.clear();
    operation.call();
    assertThat(observations).isNotEmpty();
    assertThat(observations)
        .allSatisfy(
            row ->
                assertThat(row)
                    .containsEntry("replica", expectedReplica)
                    .containsEntry("role", "ticket_owner"));
  }

  private static void setReplayPaused(boolean paused) throws Exception {
    String id = Objects.requireNonNull(System.getenv("FIXTURE_ID"));
    String container = Objects.requireNonNull(System.getenv("FIXTURE_READER"));
    if (!id.matches("[a-f0-9]{12}") || !container.equals("ticket-replica-" + id + "-reader")) {
      throw new IllegalStateException("Fixture identity required");
    }
    var inspect =
        new ProcessBuilder("docker", "inspect", "--format", "{{json .Config.Labels}}", container)
            .redirectErrorStream(true)
            .start();
    assertThat(inspect.waitFor(10, TimeUnit.SECONDS)).isTrue();
    assertThat(
            TicketPostgresIT.JSON
                .readTree(
                    new String(
                        inspect.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8))
                .path("flash-ticket.ticket-replica-fixture")
                .asText())
        .isEqualTo(id);
    String database =
        System.getenv("TICKET_TEST_DB_URL")
            .substring(System.getenv("TICKET_TEST_DB_URL").lastIndexOf('/') + 1);
    var command =
        new ProcessBuilder(
                "docker",
                "exec",
                container,
                "psql",
                "-U",
                System.getenv("TICKET_TEST_DB_USER"),
                "-d",
                database,
                "-Atqc",
                paused
                    ? "SELECT pg_wal_replay_pause(); SELECT pg_get_wal_replay_pause_state()"
                    : "SELECT pg_wal_replay_resume(); SELECT pg_get_wal_replay_pause_state()")
            .redirectErrorStream(true)
            .start();
    assertThat(command.waitFor(10, TimeUnit.SECONDS)).isTrue();
    assertThat(command.exitValue()).isZero();
    // Pause là yêu cầu bất đồng bộ; đợi trạng thái thật trước khi giữ replica lag.
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (true) {
      var state =
          new ProcessBuilder(
                  "docker",
                  "exec",
                  container,
                  "psql",
                  "-U",
                  System.getenv("TICKET_TEST_DB_USER"),
                  "-d",
                  database,
                  "-Atqc",
                  "SELECT pg_get_wal_replay_pause_state()")
              .redirectErrorStream(true)
              .start();
      assertThat(state.waitFor(5, TimeUnit.SECONDS)).isTrue();
      assertThat(state.exitValue()).isZero();
      String actual =
          new String(state.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
              .trim();
      if (actual.equals(paused ? "paused" : "not paused")) break;
      if (System.nanoTime() > deadline)
        throw new IllegalStateException("Fixture pause transition deadline exceeded");
      Thread.sleep(100);
    }
  }

  private static void awaitReplay() throws Exception {
    String lsn =
        TicketPostgresIT.jdbc.queryForObject(
            "SELECT pg_current_wal_flush_lsn()::text", String.class);
    try (var pool = new HikariDataSource()) {
      pool.setJdbcUrl(System.getenv("TICKET_TEST_READER_DB_URL"));
      pool.setUsername(System.getenv("PG_USER"));
      pool.setPassword(System.getenv("PG_PASSWORD"));
      pool.setConnectionTimeout(5000);
      pool.setMaximumPoolSize(1);
      pool.setMinimumIdle(0);
      var jdbc = new JdbcTemplate(pool);
      long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (!Boolean.TRUE.equals(
          jdbc.queryForObject(
              "SELECT pg_is_in_recovery() AND pg_last_wal_replay_lsn()>=?::pg_lsn",
              Boolean.class,
              lsn))) {
        if (System.nanoTime() > end)
          throw new IllegalStateException("Fixture replay deadline exceeded");
        Thread.sleep(100);
      }
    }
  }

  private static void setReaderRunning(boolean running) throws Exception {
    String id = Objects.requireNonNull(System.getenv("FIXTURE_ID"));
    String container = Objects.requireNonNull(System.getenv("FIXTURE_READER"));
    if (!id.matches("[a-f0-9]{12}") || !container.equals("ticket-replica-" + id + "-reader"))
      throw new IllegalStateException("Fixture identity required");
    var inspect =
        new ProcessBuilder("docker", "inspect", "--format", "{{json .Config.Labels}}", container)
            .redirectErrorStream(true)
            .start();
    assertThat(inspect.waitFor(10, TimeUnit.SECONDS)).isTrue();
    assertThat(
            TicketPostgresIT.JSON
                .readTree(
                    new String(
                        inspect.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8))
                .path("flash-ticket.ticket-replica-fixture")
                .asText())
        .isEqualTo(id);
    var command =
        new ProcessBuilder("docker", running ? "start" : "stop", container)
            .redirectErrorStream(true)
            .start();
    assertThat(command.waitFor(30, TimeUnit.SECONDS)).isTrue();
    assertThat(command.exitValue()).isZero();
    if (running) {
      String database =
          System.getenv("TICKET_TEST_DB_URL")
              .substring(System.getenv("TICKET_TEST_DB_URL").lastIndexOf('/') + 1);
      long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (true) {
        var ready =
            new ProcessBuilder(
                    "docker",
                    "exec",
                    container,
                    "pg_isready",
                    "-U",
                    System.getenv("TICKET_TEST_DB_USER"),
                    "-d",
                    database)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        if (ready.waitFor(3, TimeUnit.SECONDS) && ready.exitValue() == 0) break;
        if (System.nanoTime() > end)
          throw new IllegalStateException("Reader restart deadline exceeded");
        Thread.sleep(100);
      }
    }
  }

  private ConfigurableApplicationContext openServiceContext(boolean businessEnabled)
      throws Exception {
    var properties = fixtureProperties();
    properties.put("ticket.features.business-enabled", businessEnabled);
    properties.put("server.port", 0);
    properties.put("spring.jmx.enabled", false);
    return new SpringApplicationBuilder(TicketServiceApplication.class)
        .properties("spring.config.location=classpath:service-config/application.yaml")
        .initializers(
            application -> {
              // Fixture cần thắng YAML thật; defaultProperties có độ ưu tiên thấp hơn YAML.
              application
                  .getEnvironment()
                  .getPropertySources()
                  .addFirst(
                      new org.springframework.core.env.MapPropertySource(
                          "ticket-physical-fixture", properties));
              application.getBeanFactory().registerSingleton("jwtDecoder", mock(JwtDecoder.class));
              application
                  .getBeanFactory()
                  .registerSingleton("mailSender", mock(JavaMailSender.class));
              application
                  .getBeanFactory()
                  .registerSingleton("rabbitTemplate", mock(RabbitTemplate.class));
            })
        .run();
  }

  @Test
  void jpaAndJdbcUseTheSamePhysicalTransaction() throws Exception {
    for (boolean readOnly : new boolean[] {true, false}) {
      var tx = new TransactionTemplate(manager);
      tx.setReadOnly(readOnly);
      tx.execute(
          status -> {
            assertThat(accessRepository.findById(fixture.event)).isPresent();
            var entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(emf);
            var physical =
                entityManager
                    .unwrap(Session.class)
                    .doReturningWork(
                        connection -> {
                          try (var statement = connection.createStatement();
                              var rows =
                                  statement.executeQuery(
                                      "SELECT pg_is_in_recovery(),pg_backend_pid(),current_user")) {
                            assertThat(rows.next()).isTrue();
                            return List.<Object>of(
                                rows.getBoolean(1), rows.getInt(2), rows.getString(3));
                          }
                        });
            var jdbcRow =
                new JdbcTemplate(dataSource)
                    .queryForMap("SELECT pg_is_in_recovery() AS replica,pg_backend_pid() AS pid");
            assertThat(physical).containsExactly(readOnly, jdbcRow.get("pid"), "ticket_owner");
            assertThat(jdbcRow).containsEntry("replica", readOnly);
            return null;
          });
    }
    assertThat(
            new JdbcTemplate(dataSource)
                .queryForObject("SELECT pg_is_in_recovery()", Boolean.class))
        .isFalse();
    assertPhysicalRole(true, () -> issuanceRepository.count());
  }

  @Test
  void buyerGenerationChangesOnlyAfterOuterCommit() throws Exception {
    org.springframework.test.util.ReflectionTestUtils.setField(
        ticketListCacheService, "cacheTtl", Duration.ofSeconds(10));
    new TransactionTemplate(manager)
        .execute(
            status -> {
              context.publishEvent(
                  new com.flashticket.ticket_service.application.event.BuyerTicketsChangedEvent(
                      fixture.buyer));
              verifyNoInteractions(redisService);
              return null;
            });
    drainCacheInvalidations();
    verify(redisService).set(anyString(), anyString());
    clearInvocations(redisService);
    UUID ticketId =
        service.listTickets(fixture.order, fixture.buyer).tickets().getFirst().ticketId();
    String token = service.qr(ticketId, fixture.buyer);
    new TransactionTemplate(manager)
        .execute(
            status -> {
              assertThat(
                      service
                          .checkIn(
                              fixture.event,
                              fixture.organizer,
                              UUID.randomUUID(),
                              token,
                              UUID.randomUUID())
                          .succeeded())
                  .isTrue();
              verifyNoInteractions(redisService);
              return null;
            });
    drainCacheInvalidations();
    verify(redisService).set(anyString(), anyString());
  }

  @Test
  void rollbackDoesNotInvalidateBuyerGeneration() throws Exception {
    org.springframework.test.util.ReflectionTestUtils.setField(
        ticketListCacheService, "cacheTtl", Duration.ofSeconds(10));
    new TransactionTemplate(manager)
        .execute(
            status -> {
              context.publishEvent(
                  new com.flashticket.ticket_service.application.event.BuyerTicketsChangedEvent(
                      fixture.buyer));
              status.setRollbackOnly();
              return null;
            });
    verifyNoInteractions(redisService);
    fixture.order = UUID.randomUUID();
    fixture.charge = UUID.randomUUID();
    new TransactionTemplate(manager)
        .execute(
            status -> {
              service.issue(fixture.issue());
              verifyNoInteractions(redisService);
              status.setRollbackOnly();
              return null;
            });
    verifyNoInteractions(redisService);
    assertThat(
            TicketPostgresIT.jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_issuances WHERE order_id=?",
                Integer.class,
                fixture.order))
        .isZero();
  }

  @Test
  void cachedBuyerListDoesNotStartDatabaseTransaction() throws Exception {
    var result = service.listTickets(fixture.order, fixture.buyer);
    org.springframework.test.util.ReflectionTestUtils.setField(
        ticketListCacheService, "cacheTtl", Duration.ofSeconds(10));
    String buyerKey =
        "flash-ticket:dev:ticket:buyer-tickets:v1:"
            + java.util.Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(fixture.buyer.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    when(redisService.get(buyerKey + ":generation")).thenReturn("g1");
    when(redisService.get(buyerKey + ":data:g1:order:" + fixture.order))
        .thenReturn(TicketPostgresIT.JSON.writeValueAsString(result));
    clearInvocations(service);
    observations.clear();
    long connectionsBefore =
        context
            .getBean("readDs", HikariDataSource.class)
            .getHikariPoolMXBean()
            .getActiveConnections();
    mvc.perform(
            get("/api/v1/orders/" + fixture.order + "/tickets")
                .with(
                    jwt()
                        .jwt(token -> token.subject(fixture.buyer))
                        .authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tickets.length()").value(2));
    verify(service, never()).listTickets(any(), any());
    assertThat(observations).isEmpty();
    assertThat(
            context
                .getBean("readDs", HikariDataSource.class)
                .getHikariPoolMXBean()
                .getActiveConnections())
        .isEqualTo(connectionsBefore);
  }

  @Test
  void redisInvalidationFailureDoesNotChangeCommittedCheckIn() throws Exception {
    UUID ticketId =
        service.listTickets(fixture.order, fixture.buyer).tickets().getFirst().ticketId();
    String token = service.qr(ticketId, fixture.buyer);
    org.springframework.test.util.ReflectionTestUtils.setField(
        ticketListCacheService, "cacheTtl", Duration.ofSeconds(10));
    doThrow(new org.springframework.data.redis.RedisConnectionFailureException("fixture"))
        .when(redisService)
        .set(anyString(), anyString());
    assertThat(
            service
                .checkIn(
                    fixture.event, fixture.organizer, UUID.randomUUID(), token, UUID.randomUUID())
                .succeeded())
        .isTrue();
    assertThat(
            TicketPostgresIT.jdbc.queryForObject(
                "SELECT state FROM ticket_schema.tbl_tickets WHERE id=?", String.class, ticketId))
        .isEqualTo("USED");
    assertThat(
            TicketPostgresIT.jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_checkin_attempts WHERE ticket_id=? AND succeeded",
                Integer.class,
                ticketId))
        .isEqualTo(1);
    var worker =
        context.getBean(com.flashticket.ticket_service.cache.CacheInvalidationWorker.class);
    Object target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(worker);
    var executor =
        (java.util.concurrent.ExecutorService)
            org.springframework.test.util.ReflectionTestUtils.getField(target, "executor");
    org.springframework.test.util.ReflectionTestUtils.setField(target, "workerEnabled", true);
    try {
      worker.dispatchInvalidations();
      executor.submit(() -> {}).get(10, java.util.concurrent.TimeUnit.SECONDS);
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(target, "workerEnabled", false);
    }
    verify(redisService).set(anyString(), anyString());
    assertThat(
            TicketPostgresIT.jdbc.queryForObject(
                "SELECT last_error_code FROM ticket_schema.tbl_cache_invalidation_jobs",
                String.class))
        .isEqualTo("REDIS_UNAVAILABLE");
    reset(redisService);
    drainCacheInvalidations();
  }

  @Test
  void cacheMissKeepsReplicaRoutingAndOwnerChecks() throws Exception {
    org.springframework.test.util.ReflectionTestUtils.setField(
        ticketListCacheService, "cacheTtl", Duration.ofSeconds(10));
    when(redisService.get(anyString())).thenReturn("g1", null, "g1", null);
    observations.clear();
    mvc.perform(
            get("/api/v1/orders/" + fixture.order + "/tickets")
                .with(
                    jwt()
                        .jwt(token -> token.subject(fixture.buyer))
                        .authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tickets.length()").value(2));
    mvc.perform(
            get("/api/v1/orders/" + fixture.order + "/tickets")
                .with(
                    jwt()
                        .jwt(token -> token.subject("foreign-buyer"))
                        .authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
        .andExpect(status().isNotFound());
    assertThat(observations)
        .isNotEmpty()
        .allSatisfy(
            row ->
                assertThat(row)
                    .containsEntry("replica", true)
                    .containsEntry("isolation", "repeatable read"));
  }

  @Test
  void buyerTicketListUsesReplicaAndKeepsRepeatableReadOwnershipAndDto() throws Exception {
    assertPhysicalRole(true, () -> service.listTickets(fixture.order, fixture.buyer));
    assertThat(observations)
        .allSatisfy(
            row ->
                assertThat(row)
                    .containsEntry("read_only", "on")
                    .containsEntry("isolation", "repeatable read"));
    assertPhysicalRole(
        true,
        () ->
            mvc.perform(
                    get("/api/v1/orders/" + fixture.order + "/tickets")
                        .with(
                            jwt()
                                .jwt(token -> token.subject(fixture.buyer))
                                .authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tickets.length()").value(2))
                .andExpect(jsonPath("$.tickets[0].qrToken").doesNotExist()));
    assertPhysicalRole(
        true,
        () ->
            assertThatThrownBy(() -> service.listTickets(fixture.order, "foreign-buyer"))
                .isInstanceOf(TicketProblem.class));
  }

  @Test
  void outerWriteTransactionKeepsNestedTicketListOnPrimary() throws Exception {
    assertPhysicalRole(
        false,
        () ->
            new TransactionTemplate(manager)
                .execute(
                    status -> {
                      assertThat(service.listTickets(fixture.order, fixture.buyer).tickets())
                          .hasSize(2);
                      assertThat(
                              new JdbcTemplate(dataSource)
                                  .queryForObject("SELECT pg_is_in_recovery()", Boolean.class))
                          .isFalse();
                      return null;
                    }));
  }

  @Test
  void qrAndIssuanceProbeStayPrimaryDuringReplayLag() throws Exception {
    UUID ticket =
        TicketPostgresIT.jdbc.queryForObject(
            "SELECT id FROM ticket_schema.tbl_tickets LIMIT 1", UUID.class);
    replayPaused = true;
    setReplayPaused(true);
    assertPhysicalRole(false, () -> service.probe(fixture.order));
    assertPhysicalRole(
        false,
        () -> {
          service.cancel(fixture.cancellation());
          return null;
        });
    assertPhysicalRole(
        false,
        () ->
            assertThatThrownBy(() -> service.qr(ticket, fixture.buyer))
                .isInstanceOf(TicketProblem.class));
    for (String accept : List.of("application/json", "image/png")) {
      assertPhysicalRole(
          false,
          () ->
              mvc.perform(
                      get("/api/v1/tickets/" + ticket + "/qr")
                          .accept(accept)
                          .with(
                              jwt()
                                  .jwt(token -> token.subject(fixture.buyer))
                                  .authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
                  .andExpect(status().isConflict()));
    }
  }

  @Test
  void checkInAndRedeliveryUseCurrentPrimaryStateAndReceipts() throws Exception {
    UUID ticket =
        TicketPostgresIT.jdbc.queryForObject(
            "SELECT id FROM ticket_schema.tbl_tickets LIMIT 1", UUID.class);
    String token = service.qr(ticket, fixture.buyer);
    UUID key = UUID.randomUUID();
    replayPaused = true;
    setReplayPaused(true);
    assertPhysicalRole(
        false,
        () ->
            assertThat(
                    service
                        .checkIn(fixture.event, fixture.organizer, key, token, fixture.order)
                        .succeeded())
                .isTrue());
    assertPhysicalRole(
        false,
        () ->
            assertThat(
                    service
                        .checkIn(fixture.event, fixture.organizer, key, token, fixture.order)
                        .succeeded())
                .isTrue());
    assertThat(
            TicketPostgresIT.jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_checkin_attempts WHERE succeeded",
                Integer.class))
        .isEqualTo(1);
    UUID deliveryKey = UUID.randomUUID();
    var receipt = service.redeliver(fixture.order, fixture.buyer, deliveryKey);
    assertPhysicalRole(
        false,
        () ->
            assertThat(service.redeliver(fixture.order, fixture.buyer, deliveryKey))
                .isEqualTo(receipt));
    service.cancel(fixture.cancellation());
    assertPhysicalRole(
        false,
        () ->
            assertThatThrownBy(
                    () -> service.redeliver(fixture.order, fixture.buyer, UUID.randomUUID()))
                .isInstanceOf(TicketProblem.class));
  }

  @Test
  void consumersAndWorkersKeepPrimaryLocksAndEffects() throws Exception {
    replayPaused = true;
    setReplayPaused(true);
    assertPhysicalRole(
        false,
        () -> {
          service.access(fixture.access("PUBLISHED", "2"));
          return null;
        });
    fixture.order = UUID.randomUUID();
    fixture.charge = UUID.randomUUID();
    assertPhysicalRole(
        false,
        () -> {
          service.issue(fixture.issue());
          return null;
        });
    assertPhysicalRole(
        false,
        () -> {
          service.cancel(fixture.cancellation());
          return null;
        });
    assertPhysicalRole(false, () -> service.voidCancelled(20));
    var jdbc = new JdbcTemplate(dataSource);
    when(rabbit.getExchange()).thenReturn("business.ex");
    doAnswer(
            invocation -> {
              CorrelationData correlation = invocation.getArgument(3);
              correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
              return null;
            })
        .when(rabbit)
        .send(
            anyString(),
            anyString(),
            any(org.springframework.amqp.core.Message.class),
            any(CorrelationData.class));
    var outbox =
        new TicketOutboxPublisher(
            jdbc,
            TicketPostgresIT.JSON,
            manager,
            rabbit,
            Duration.ofSeconds(1),
            Duration.ofSeconds(3),
            TicketPostgresIT.saga());
    assertPhysicalRole(false, () -> assertThat(outbox.publishBatch(1)).isEqualTo(1));
    var composer =
        new TicketEmailComposer(fixture.tokens, TicketPostgresIT.JSON, "Asia/Ho_Chi_Minh");
    var worker =
        new TicketDeliveryWorker(
            jdbc, manager, mail, "", "fixture@example.test", Duration.ofSeconds(3), composer);
    assertPhysicalRole(false, () -> assertThat(worker.deliverBatch(1)).isEqualTo(1));
    verify(mail, never()).send(any(jakarta.mail.internet.MimeMessage.class));
    assertThat(
            TicketPostgresIT.jdbc.queryForObject(
                "SELECT outcome FROM ticket_schema.tbl_ticket_deliveries WHERE finished_at IS NOT NULL",
                String.class))
        .isEqualTo("NOT_SENT");
  }

  @Test
  void pausedReplicaMayReturnStaleListWithoutFallback() throws Exception {
    replayPaused = true;
    setReplayPaused(true);
    service.cancel(fixture.cancellation());
    service.voidCancelled(20);
    assertPhysicalRole(
        true,
        () ->
            assertThat(service.listTickets(fixture.order, fixture.buyer).tickets())
                .allSatisfy(ticket -> assertThat(ticket.state()).isEqualTo("VALID")));
    UUID original = fixture.order;
    fixture.order = UUID.randomUUID();
    service.issue(fixture.issue());
    assertPhysicalRole(
        true,
        () ->
            assertThatThrownBy(() -> service.listTickets(fixture.order, fixture.buyer))
                .isInstanceOf(TicketProblem.class));
    assertPhysicalRole(false, () -> service.probe(fixture.order));
    fixture.order = original;
  }

  @Test
  void readerFailureDoesNotRetryWriterOrFailWriterHealth() throws Exception {
    service.listTickets(fixture.order, fixture.buyer);
    clearInvocations(service);
    readerStopped = true;
    setReaderRunning(false);
    assertThatThrownBy(() -> service.listTickets(fixture.order, fixture.buyer))
        .isInstanceOf(RuntimeException.class);
    verify(service, atMostOnce()).listTickets(fixture.order, fixture.buyer);
    var health =
        context
            .getBean(
                "dbHealthContributor",
                org.springframework.boot.jdbc.health.DataSourceHealthIndicator.class)
            .health();
    assertThat(health.getStatus().getCode()).isEqualTo("UP");
    assertPhysicalRole(false, () -> service.probe(fixture.order));
  }

  @Test
  void mixedJpaAndJdbcWritesCommitAndRollbackTogether() throws Exception {
    for (boolean rollback : new boolean[] {false, true}) {
      UUID event = UUID.randomUUID();
      var tx = new TransactionTemplate(manager);
      Runnable operation =
          () ->
              tx.execute(
                  status -> {
                    var entity = new EventAccessSnapshot();
                    entity.setEventId(event);
                    entity.setOrganizerSubject("jpa-fixture");
                    entity.setEventStatus(EventState.PUBLISHED);
                    entity.setEventStartsAt(Instant.now().minusSeconds(60));
                    entity.setEventEndsAt(Instant.now().plusSeconds(600));
                    entity.setSourceConfigVersion(1L);
                    entity.setReceivedAt(Instant.now());
                    accessRepository.save(entity);
                    new JdbcTemplate(dataSource)
                        .update(
                            "UPDATE ticket_schema.tbl_event_access_snapshots SET source_config_version=2 WHERE event_id=?",
                            fixture.event);
                    assertThat(
                            new JdbcTemplate(dataSource)
                                .queryForObject("SELECT pg_is_in_recovery()", Boolean.class))
                        .isFalse();
                    if (rollback) throw new IllegalStateException("fixture rollback");
                    return null;
                  });
      if (rollback) assertThatThrownBy(operation::run).isInstanceOf(IllegalStateException.class);
      else operation.run();
      assertThat(
              TicketPostgresIT.jdbc.queryForObject(
                  "SELECT count(*) FROM ticket_schema.tbl_event_access_snapshots WHERE event_id=?",
                  Integer.class,
                  event))
          .isEqualTo(rollback ? 0 : 1);
      assertThat(
              TicketPostgresIT.jdbc.queryForObject(
                  "SELECT source_config_version FROM ticket_schema.tbl_event_access_snapshots WHERE event_id=?",
                  Long.class,
                  fixture.event))
          .isEqualTo(rollback ? 1L : 2L);
      TicketPostgresIT.jdbc.update(
          "UPDATE ticket_schema.tbl_event_access_snapshots SET source_config_version=1 WHERE event_id=?",
          fixture.event);
    }
  }

  @Test
  void fullContextsHaveOneEntityManagerFactoryAndOneTransactionManager() throws Exception {
    for (boolean enabled : new boolean[] {false, true}) {
      try (var application = openServiceContext(enabled)) {
        assertThat(application.getBeansOfType(EntityManagerFactory.class)).hasSize(1);
        assertThat(application.getBeansOfType(PlatformTransactionManager.class)).hasSize(1);
        assertThat(application.getBean(PlatformTransactionManager.class))
            .isInstanceOf(JpaTransactionManager.class);
        if (enabled)
          assertThat(application.getBean("transactionManager"))
              .isSameAs(application.getBean("ticketTransactionManager"));
        assertThat(application.getBeansOfType(HikariDataSource.class)).hasSize(2);
        assertThat(application.getBean(DataSource.class))
            .isInstanceOf(org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy.class);
        assertThat(application.getEnvironment().getProperty("spring.jpa.hibernate.ddl-auto"))
            .isEqualTo("none");
        assertThat(application.getEnvironment().getProperty("spring.sql.init.mode"))
            .isEqualTo("never");
      }
    }
  }
}
