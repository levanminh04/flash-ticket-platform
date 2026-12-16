package com.flashticket.ticket_service;

import static org.assertj.core.api.Assertions.*;

import com.flashticket.ticket_service.application.TicketService;
import com.flashticket.ticket_service.contract.TicketContracts;
import com.flashticket.ticket_service.contract.TicketContracts.*;
import com.flashticket.ticket_service.qr.QrTokens;
import com.flashticket.ticket_service.web.TicketProblem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/** Explicitly opt-in; the harness creates/drops a dedicated database, never ticket_db. */
class TicketPostgresIT {
  static JdbcTemplate jdbc;
  static com.zaxxer.hikari.HikariDataSource pool;
  private static boolean schemaInitialized;
  static final JsonMapper JSON = JsonMapper.builder().build();
  @TempDir Path temp;
  TicketService service;
  org.springframework.context.ApplicationEventPublisher applicationEventPublisher;
  QrTokens tokens;
  UUID event, order, charge;
  String buyer = "buyer-test", organizer = "organizer-test";

  @BeforeAll
  static void database() throws Exception {
    String url = System.getenv("TICKET_TEST_DB_URL");
    if (url == null
        || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/ticket_test_[a-f0-9]+"))
      throw new IllegalStateException("Dedicated test DB required");
    if (pool != null && !pool.isClosed()) return;
    var ds = new com.zaxxer.hikari.HikariDataSource();
    pool = ds;
    ds.setJdbcUrl(url);
    ds.setUsername(System.getenv("TICKET_TEST_DB_USER"));
    ds.setPassword(System.getenv("TICKET_TEST_DB_PASSWORD"));
    ds.setMaximumPoolSize(5);
    ds.setMinimumIdle(1);
    ds.setConnectionTimeout(15000);
    ds.addDataSourceProperty("connectTimeout", "10");
    ds.addDataSourceProperty("socketTimeout", "20");
    jdbc = new JdbcTemplate(ds);
    // Both opt-in suites share this dedicated database in one Surefire JVM. The canonical
    // script creates domains as well as tables, so execute it once; each test truncates its data.
    if (schemaInitialized) return;
    // DB test sống qua nhiều lượt Maven; reset cả domain/bảng một lần cho mỗi JVM mới.
    jdbc.execute("DROP SCHEMA IF EXISTS ticket_schema CASCADE");
    jdbc.execute("CREATE SCHEMA ticket_schema AUTHORIZATION ticket_owner");
    String ddl = Files.readString(Path.of("../../docs/architecture/data/postgres/40-ticket.sql"));
    ddl =
        ddl.replaceAll("(?m)^\\\\.*$", "")
            .replace("BEGIN;", "")
            .replace("COMMIT;", "")
            .replace("SET LOCAL ROLE ticket_owner;", "")
            .replace(
                "SET LOCAL search_path = ticket_schema, pg_catalog;",
                "SET search_path = ticket_schema, pg_catalog;");
    for (String table :
        List.of(
            "event_access_snapshots",
            "issuances",
            "tickets",
            "ticket_deliveries",
            "checkin_attempts",
            "outbox_messages",
            "inbox_messages")) ddl = ddl.replaceAll("\\b" + table + "\\b", "tbl_" + table);
    try (var connection = ds.getConnection()) {
      org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(
          connection,
          new org.springframework.core.io.ByteArrayResource(
              ddl.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
    jdbc.execute(
        "DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='ticket_app') THEN CREATE ROLE ticket_app NOLOGIN; END IF; END $$");
    try (var connection = ds.getConnection()) {
      org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(
          connection,
          new FileSystemResource("../../deploy/migration/cache-invalidation-outbox/ticket.sql"));
    }
    schemaInitialized = true;
  }

  @AfterAll
  static void closePool() {
    if (pool != null) pool.close();
  }

  @BeforeEach
  void setup() throws Exception {
    jdbc.execute(
        "TRUNCATE ticket_schema.tbl_cache_invalidation_jobs,ticket_schema.tbl_checkin_attempts,ticket_schema.tbl_ticket_deliveries,ticket_schema.tbl_tickets,ticket_schema.tbl_issuances,ticket_schema.tbl_event_access_snapshots,ticket_schema.tbl_inbox_messages,ticket_schema.tbl_outbox_messages CASCADE");
    var ring = temp.resolve("ring.json");
    Files.writeString(
        ring, "{\"keys\":{\"v1\":\"" + Base64.getEncoder().encodeToString(new byte[32]) + "\"}}");
    tokens = new QrTokens(new FileSystemResource(ring), "v1");
    tokens.loadKeyRing();
    applicationEventPublisher =
        org.mockito.Mockito.mock(org.springframework.context.ApplicationEventPublisher.class);
    service =
        new TicketService(
            jdbc,
            JSON,
            new JdbcTransactionManager(jdbc.getDataSource()),
            tokens,
            saga(),
            applicationEventPublisher,
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    event = UUID.randomUUID();
    order = UUID.randomUUID();
    charge = UUID.randomUUID();
    service.access(access("PUBLISHED", "1"));
  }

  static com.flashticket.ticket_service.contract.TicketSagaMessages saga() {
    return new com.flashticket.ticket_service.contract.TicketSagaMessages(
        "ticket.issued.v1", "ticket.issued.v1", "ticket.issuance-failed.v1");
  }

  Envelope<AccessConfiguration> access(String state, String version) {
    return new Envelope<>(
        UUID.randomUUID(),
        TicketContracts.ACCESS,
        1,
        event,
        version,
        Instant.now(),
        event,
        null,
        null,
        new AccessConfiguration(
            event,
            organizer,
            state,
            Instant.now().minusSeconds(600),
            Instant.now().plusSeconds(600),
            version));
  }

  Envelope<IssueTickets> issue() {
    var item =
        new OrderItem(
            UUID.randomUUID(), UUID.randomUUID(), "General", 2, "100", "200", null, List.of());
    var purchase =
        new PurchaseSnapshot(
            1,
            order,
            event,
            buyer,
            "buyer@example.test",
            "1",
            "2",
            Instant.now().minusSeconds(30),
            Instant.now().plusSeconds(60),
            "VND",
            "Fixture",
            Instant.now().minusSeconds(600),
            Instant.now().plusSeconds(600),
            null,
            "QUANTITY",
            null,
            "200",
            "0",
            "200",
            null,
            List.of(item));
    return new Envelope<>(
        UUID.randomUUID(),
        TicketContracts.ISSUE,
        1,
        order,
        "2",
        Instant.now(),
        order,
        null,
        null,
        new IssueTickets(order, charge, purchase));
  }

  Envelope<EventCancellation> cancellation() {
    var a = access("CANCELLED", "3").data();
    var sales =
        JSON.createObjectNode()
            .put("schemaVersion", 1)
            .put("eventId", event.toString())
            .put("sourceConfigVersion", "3")
            .put("eventStatus", "CANCELLED");
    return new Envelope<>(
        UUID.randomUUID(),
        TicketContracts.CANCELLED,
        1,
        event,
        "3",
        Instant.now(),
        event,
        null,
        null,
        new EventCancellation(event, UUID.randomUUID(), "3", Instant.now(), organizer, sales, a));
  }

  @Test
  void issuancePublishesBuyerInvalidationOnlyForChangedState() throws Exception {
    var command = issue();
    service.issue(command);
    var issued = service.listTickets(order, buyer);
    assertThat(issued.tickets()).hasSize(2);
    assertThat(issued.tickets())
        .allSatisfy(ticket -> assertThat(ticket.ticketId().version()).isEqualTo(7));
    assertThat(
            jdbc.queryForObject(
                    "SELECT id FROM ticket_schema.tbl_issuances WHERE order_id=?",
                    UUID.class,
                    order)
                .version())
        .isEqualTo(7);
    assertThat(
            jdbc.queryForObject(
                    "SELECT message_id FROM ticket_schema.tbl_outbox_messages WHERE aggregate_id=?",
                    UUID.class,
                    order)
                .version())
        .isEqualTo(7);
    var changed =
        org.mockito.ArgumentCaptor.forClass(
            com.flashticket.ticket_service.application.event.BuyerTicketsChangedEvent.class);
    org.mockito.Mockito.verify(applicationEventPublisher).publishEvent(changed.capture());
    assertThat(changed.getValue().getBuyerSubject()).isEqualTo(buyer);
    org.mockito.Mockito.clearInvocations(applicationEventPublisher);
    service.issue(command);
    assertThat(applicationEventPublisher).isNotNull();
    org.mockito.Mockito.verifyNoInteractions(applicationEventPublisher);
    order = UUID.randomUUID();
    charge = UUID.randomUUID();
    service.cancel(cancellation());
    service.issue(issue());
    org.mockito.Mockito.verify(applicationEventPublisher).publishEvent(changed.capture());
    assertThat(changed.getValue().getBuyerSubject()).isEqualTo(buyer);
    assertThat(service.listTickets(order, buyer).issuanceState()).isEqualTo("FAILED");
  }

  @Test
  void successfulCheckInPublishesHolderInvalidation() throws Exception {
    service.issue(issue());
    UUID ticketId = service.listTickets(order, buyer).tickets().getFirst().ticketId();
    String token = service.qr(ticketId, buyer);
    org.mockito.Mockito.clearInvocations(applicationEventPublisher);
    UUID key = UUID.randomUUID();
    assertThat(service.checkIn(event, organizer, key, token, UUID.randomUUID()).succeeded())
        .isTrue();
    var changed =
        org.mockito.ArgumentCaptor.forClass(
            com.flashticket.ticket_service.application.event.BuyerTicketsChangedEvent.class);
    org.mockito.Mockito.verify(applicationEventPublisher).publishEvent(changed.capture());
    assertThat(changed.getValue().getBuyerSubject()).isEqualTo(buyer).isNotEqualTo(organizer);
    org.mockito.Mockito.clearInvocations(applicationEventPublisher);
    service.checkIn(event, organizer, key, token, UUID.randomUUID());
    service.checkIn(event, organizer, UUID.randomUUID(), token, UUID.randomUUID());
    org.mockito.Mockito.verifyNoInteractions(applicationEventPublisher);
  }

  @Test
  void voidBatchReturnsChangedCountAndInvalidatesDistinctHolders() throws Exception {
    service.issue(issue());
    service.cancel(cancellation());
    org.mockito.Mockito.clearInvocations(applicationEventPublisher);
    assertThat(service.voidCancelled(1)).isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_tickets WHERE state='VOID' AND row_version=1",
                Integer.class))
        .isEqualTo(1);
    var changed =
        org.mockito.ArgumentCaptor.forClass(
            com.flashticket.ticket_service.application.event.BuyerTicketsChangedEvent.class);
    org.mockito.Mockito.verify(applicationEventPublisher).publishEvent(changed.capture());
    assertThat(changed.getValue().getBuyerSubject()).isEqualTo(buyer);
    org.mockito.Mockito.clearInvocations(applicationEventPublisher);
    assertThat(service.voidCancelled(20)).isEqualTo(1);
    org.mockito.Mockito.verify(applicationEventPublisher).publishEvent(changed.capture());
    org.mockito.Mockito.clearInvocations(applicationEventPublisher);
    assertThat(service.voidCancelled(20)).isZero();
    org.mockito.Mockito.verifyNoInteractions(applicationEventPublisher);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_tickets WHERE state='VOID' AND row_version=1",
                Integer.class))
        .isEqualTo(2);
    // Hai vé cùng buyer trong một batch vẫn trả count=2 nhưng chỉ phát một event.
    event = UUID.randomUUID();
    order = UUID.randomUUID();
    charge = UUID.randomUUID();
    service.access(access("PUBLISHED", "1"));
    service.issue(issue());
    service.cancel(cancellation());
    org.mockito.Mockito.clearInvocations(applicationEventPublisher);
    assertThat(service.voidCancelled(20)).isEqualTo(2);
    org.mockito.Mockito.verify(applicationEventPublisher).publishEvent(changed.capture());
    assertThat(changed.getValue().getBuyerSubject()).isEqualTo(buyer);
  }

  @Test
  void issueIsAtomicIdempotentAndOwnershipProtected() {
    var command = issue();
    service.issue(command);
    service.issue(command);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_tickets", Integer.class))
        .isEqualTo(2);
    assertThat(service.listTickets(order, buyer).tickets()).hasSize(2);
    assertThatThrownBy(() -> service.listTickets(order, "other")).isInstanceOf(TicketProblem.class);
    UUID ticket = service.listTickets(order, buyer).tickets().getFirst().ticketId();
    assertThat(service.qr(ticket, buyer)).hasSize(43);
    assertThat(service.qr(ticket, buyer)).isEqualTo(service.qr(ticket, buyer));
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_outbox_messages", Integer.class))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_ticket_deliveries", Integer.class))
        .isEqualTo(1);
  }

  @Test
  void inputConflictAndSameMessageDifferentHashAreRejected() {
    var original = issue();
    service.issue(original);
    var changed =
        new Envelope<>(
            original.messageId(),
            original.messageType(),
            1,
            order,
            "2",
            original.occurredAt(),
            order,
            null,
            null,
            new IssueTickets(order, UUID.randomUUID(), original.data().purchase()));
    assertThatThrownBy(() -> service.issue(changed))
        .isInstanceOf(TicketContracts.InvalidContractException.class);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_tickets", Integer.class))
        .isEqualTo(2);
  }

  @Test
  void missingKeysRollbackAllTicketsAndAllowRetry() throws Exception {
    var command = issue();
    Files.delete(temp.resolve("ring.json"));
    // Giả lập pod thiếu key; xóa file không xóa key đã nạp trong RAM của pod cũ.
    org.springframework.test.util.ReflectionTestUtils.setField(tokens, "keyRing", Map.of());
    assertThatThrownBy(() -> service.issue(command))
        .isInstanceOf(com.flashticket.ticket_service.qr.QrUnavailableException.class);
    assertThat(
            jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_issuances", Integer.class))
        .isZero();
    Files.writeString(
        temp.resolve("ring.json"),
        "{\"keys\":{\"v1\":\"" + Base64.getEncoder().encodeToString(new byte[32]) + "\"}}");
    tokens.loadKeyRing();
    service.issue(command);
    assertThat(service.listTickets(order, buyer).tickets()).hasSize(2);
  }

  @Test
  void checkInHasOneSuccessAndEveryReceiptIsAuditedIncludingReplay() {
    service.issue(issue());
    UUID ticket = service.listTickets(order, buyer).tickets().getFirst().ticketId();
    String token = service.qr(ticket, buyer);
    UUID key = UUID.randomUUID();
    var first = service.checkIn(event, organizer, key, token, order);
    assertThat(first.succeeded()).isTrue();
    assertThat(service.checkIn(event, organizer, key, token, order)).isEqualTo(first);
    assertThat(service.checkIn(event, organizer, UUID.randomUUID(), token, order).result())
        .isEqualTo("ALREADY_USED");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_checkin_attempts", Integer.class))
        .isEqualTo(3);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_checkin_attempts WHERE succeeded",
                Integer.class))
        .isEqualTo(1);
  }

  @Test
  void concurrentScansAndIssuanceRetriesDoNotDuplicateRights() throws Exception {
    var command = issue();
    try (var executor = Executors.newFixedThreadPool(4)) {
      var calls = new ArrayList<Callable<Void>>();
      for (int i = 0; i < 4; i++)
        calls.add(
            () -> {
              service.issue(command);
              return null;
            });
      for (var future : executor.invokeAll(calls)) future.get();
      UUID ticket = service.listTickets(order, buyer).tickets().getFirst().ticketId();
      String token = service.qr(ticket, buyer);
      var scans = new ArrayList<Callable<Boolean>>();
      for (int i = 0; i < 4; i++)
        scans.add(
            () -> service.checkIn(event, organizer, UUID.randomUUID(), token, order).succeeded());
      int successes = 0;
      for (var future : executor.invokeAll(scans)) if (future.get()) successes++;
      assertThat(successes).isEqualTo(1);
    }
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_tickets", Integer.class))
        .isEqualTo(2);
  }

  @Test
  void cancellationClosesGateBeforeVoidBatchAndNeverReopensFromOldConfig() {
    service.issue(issue());
    UUID ticket = service.listTickets(order, buyer).tickets().getFirst().ticketId();
    String token = service.qr(ticket, buyer);
    service.cancel(cancellation());
    service.access(access("PUBLISHED", "2"));
    assertThat(service.checkIn(event, organizer, UUID.randomUUID(), token, order).result())
        .isEqualTo("EVENT_CANCELLED");
    assertThatThrownBy(() -> service.qr(ticket, buyer)).isInstanceOf(TicketProblem.class);
    service.voidCancelled(20);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_tickets WHERE state='VOID'", Integer.class))
        .isEqualTo(2);
  }

  @Test
  void cancelledEventProducesTerminalFailureWithoutTickets() {
    service.cancel(cancellation());
    service.issue(issue());
    assertThat(service.listTickets(order, buyer).issuanceState()).isEqualTo("FAILED");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_tickets", Integer.class))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT payload->>'failureCode' FROM ticket_schema.tbl_outbox_messages",
                String.class))
        .isEqualTo("EVENT_CANCELLED");
  }

  @Test
  void redeliveryUsesFrozenEmailAndReusesJobForSameKey() {
    service.issue(issue());
    UUID key = UUID.randomUUID();
    assertThat(service.redeliver(order, buyer, key))
        .isEqualTo(service.redeliver(order, buyer, key));
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_ticket_deliveries", Integer.class))
        .isEqualTo(2);
    assertThatThrownBy(() -> service.redeliver(order, "other", key))
        .isInstanceOf(TicketProblem.class);
  }

  @Test
  void resendReceiptRemainsIdempotentAfterCancellation() {
    service.issue(issue());
    UUID key = UUID.randomUUID();
    var receipt = service.redeliver(order, buyer, key);
    service.cancel(cancellation());
    assertThat(service.redeliver(order, buyer, key)).isEqualTo(receipt);
    assertThatThrownBy(() -> service.redeliver(order, buyer, UUID.randomUUID()))
        .isInstanceOf(TicketProblem.class);
  }

  @Test
  void failureAfterFirstTicketRollsBackEntireIssuance() {
    var tokens =
        org.mockito.Mockito.spy(
            new QrTokens(new FileSystemResource(temp.resolve("ring.json")), "v1"));
    tokens.loadKeyRing();
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    org.mockito.Mockito.doAnswer(
            call -> {
              if (calls.incrementAndGet() == 2)
                throw new com.flashticket.ticket_service.qr.QrUnavailableException();
              return call.callRealMethod();
            })
        .when(tokens)
        .issue(org.mockito.ArgumentMatchers.any(UUID.class));
    var failing =
        new TicketService(
            jdbc,
            JSON,
            new JdbcTransactionManager(jdbc.getDataSource()),
            tokens,
            saga(),
            applicationEventPublisher,
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    assertThatThrownBy(() -> failing.issue(issue()))
        .isInstanceOf(com.flashticket.ticket_service.qr.QrUnavailableException.class);
    for (String table :
        List.of("tbl_issuances", "tbl_tickets", "tbl_ticket_deliveries", "tbl_outbox_messages"))
      assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema." + table, Integer.class))
          .isZero();
  }

  @Test
  void seatMapSeatedAndStandingUseFrozenSeatsAndRetryPreservesRights() {
    var original = issue();
    var p = original.data().purchase();
    UUID sector = UUID.randomUUID();
    var item = p.items().getFirst();
    var seats =
        List.of(
            new Seat(UUID.randomUUID(), "A1", "A", "1"),
            new Seat(UUID.randomUUID(), "A2", "A", "2"));
    var seatedItem =
        new OrderItem(
            item.orderItemId(),
            item.ticketTypeId(),
            item.ticketTypeName(),
            2,
            "100",
            "200",
            sector,
            seats);
    var seated =
        new PurchaseSnapshot(
            1,
            order,
            event,
            buyer,
            p.customerEmail(),
            "1",
            "2",
            p.frozenAt(),
            p.expiresAt(),
            "VND",
            p.eventTitle(),
            p.eventStartsAt(),
            p.eventEndsAt(),
            null,
            "SEAT_MAP",
            sector,
            "200",
            "0",
            "200",
            null,
            List.of(seatedItem));
    var command =
        new Envelope<>(
            UUID.randomUUID(),
            TicketContracts.ISSUE,
            1,
            order,
            "2",
            Instant.now(),
            order,
            null,
            null,
            new IssueTickets(order, charge, seated));
    service.issue(command);
    service.issue(
        new Envelope<>(
            UUID.randomUUID(),
            command.messageType(),
            1,
            order,
            "2",
            Instant.now(),
            order,
            command.messageId(),
            null,
            command.data()));
    assertThat(
            jdbc.queryForList(
                "SELECT seat_id FROM ticket_schema.tbl_tickets ORDER BY ordinal", UUID.class))
        .containsExactly(seats.get(0).seatId(), seats.get(1).seatId());
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_tickets", Integer.class))
        .isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_outbox_messages", Integer.class))
        .isEqualTo(2);
    UUID standingOrder = UUID.randomUUID();
    var standingItem =
        new OrderItem(
            UUID.randomUUID(), UUID.randomUUID(), "Standing", 2, "100", "200", sector, List.of());
    var standing =
        new PurchaseSnapshot(
            1,
            standingOrder,
            event,
            buyer,
            p.customerEmail(),
            "1",
            "2",
            p.frozenAt(),
            p.expiresAt(),
            "VND",
            p.eventTitle(),
            p.eventStartsAt(),
            p.eventEndsAt(),
            null,
            "SEAT_MAP",
            sector,
            "200",
            "0",
            "200",
            null,
            List.of(standingItem));
    service.issue(
        new Envelope<>(
            UUID.randomUUID(),
            TicketContracts.ISSUE,
            1,
            standingOrder,
            "2",
            Instant.now(),
            standingOrder,
            null,
            null,
            new IssueTickets(standingOrder, UUID.randomUUID(), standing)));
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_tickets WHERE seat_id IS NULL AND sector_id=?",
                Integer.class,
                sector))
        .isEqualTo(2);
  }

  @Test
  void missingAccessConfigurationRemainsRetryableWithoutRecordingSuccess() {
    var command = issue();
    jdbc.update("DELETE FROM ticket_schema.tbl_event_access_snapshots WHERE event_id=?", event);
    assertThatThrownBy(() -> service.issue(command))
        .isInstanceOfSatisfying(
            TicketProblem.class, error -> assertThat(error.status()).isEqualTo(503));
    assertThat(
            jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_issuances", Integer.class))
        .isZero();
    service.access(access("PUBLISHED", "2"));
    service.issue(command);
    assertThat(service.listTickets(order, buyer).tickets()).hasSize(2);
  }

  @Test
  void rejectedScansAndConflictingReplayAreAuditedWithoutRawTokens() {
    service.issue(issue());
    String token =
        service.qr(service.listTickets(order, buyer).tickets().getFirst().ticketId(), buyer);
    assertThat(service.checkIn(event, "other-organizer", UUID.randomUUID(), token, order).result())
        .isEqualTo("NOT_EVENT_OWNER");
    UUID key = UUID.randomUUID();
    assertThat(service.checkIn(event, organizer, key, "malformed-token", order).result())
        .isEqualTo("UNKNOWN_QR");
    assertThatThrownBy(() -> service.checkIn(event, organizer, key, token, order))
        .isInstanceOfSatisfying(
            TicketProblem.class,
            error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_CONFLICT"));
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_checkin_attempts", Integer.class))
        .isEqualTo(3);
    assertThat(
            jdbc.queryForList(
                "SELECT request_hash FROM ticket_schema.tbl_checkin_attempts", String.class))
        .allMatch(hash -> hash.matches("[a-f0-9]{64}"));
  }

  @Test
  void aScanWaitingForTicketLockCannotSucceedAfterWindowEnds() throws Exception {
    service.issue(issue());
    UUID id = service.listTickets(order, buyer).tickets().getFirst().ticketId();
    String token = service.qr(id, buyer);
    var deadline =
        jdbc.queryForObject(
                "SELECT clock_timestamp()+interval '15 seconds'", java.sql.Timestamp.class)
            .toInstant();
    jdbc.update(
        "UPDATE ticket_schema.tbl_event_access_snapshots SET event_ends_at=? WHERE event_id=?",
        java.sql.Timestamp.from(deadline),
        event);
    try (var lock = jdbc.getDataSource().getConnection();
        var executor = Executors.newSingleThreadExecutor()) {
      lock.setAutoCommit(false);
      try (var statement =
          lock.prepareStatement("SELECT id FROM ticket_schema.tbl_tickets WHERE id=? FOR UPDATE")) {
        statement.setObject(1, id);
        statement.executeQuery().close();
      }
      var pending =
          executor.submit(() -> service.checkIn(event, organizer, UUID.randomUUID(), token, order));
      boolean waiting = false;
      long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (System.nanoTime() < waitUntil) {
        Integer blocked =
            jdbc.queryForObject(
                "SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE '%FOR SHARE OF i FOR UPDATE OF t%'",
                Integer.class);
        if (blocked != null && blocked > 0) {
          waiting = true;
          break;
        }
        Thread.sleep(20);
      }
      if (!waiting) {
        lock.commit();
        throw new AssertionError("Scanner did not reach ticket lock");
      }
      // The deadline belongs to PostgreSQL; a developer laptop clock is not its authority.
      while (!Boolean.TRUE.equals(
          jdbc.queryForObject(
              "SELECT clock_timestamp() >= ?", Boolean.class, java.sql.Timestamp.from(deadline))))
        Thread.sleep(50);
      lock.commit();
      var result = pending.get(10, TimeUnit.SECONDS);
      assertThat(result.processedAt()).isAfterOrEqualTo(deadline);
      assertThat(result.result()).isEqualTo("OUTSIDE_WINDOW");
    }
  }

  @Test
  void sagaSuccessGoesDirectlyToBookingAndRecoveryKeepsTheIssuedRights() {
    var command = issue();
    service.issue(command);
    var original = service.listTickets(order, buyer).tickets();
    String token = service.qr(original.getFirst().ticketId(), buyer);
    // Payment recovery has a new command ID/version but the same immutable purchase and charge.
    var retry =
        new Envelope<>(
            UUID.randomUUID(),
            "ticket.issue.v1",
            1,
            order,
            "99",
            Instant.now(),
            order,
            command.messageId(),
            null,
            command.data());
    service.issue(retry);
    assertThat(service.listTickets(order, buyer).tickets()).isEqualTo(original);
    assertThat(service.qr(original.getFirst().ticketId(), buyer)).isEqualTo(token);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_ticket_deliveries", Integer.class))
        .isEqualTo(1);
    var rabbit = new RecordingRabbit();
    var publisher =
        new com.flashticket.ticket_service.worker.TicketOutboxPublisher(
            jdbc,
            JSON,
            new JdbcTransactionManager(jdbc.getDataSource()),
            rabbit,
            java.time.Duration.ofSeconds(1),
            java.time.Duration.ofSeconds(30),
            saga());
    assertThat(publisher.publishBatch(10)).isEqualTo(2);
    assertThat(rabbit.routes).containsOnly("business.ex|ticket.issued.v1");
    var causations = new HashSet<String>();
    for (var sent : rabbit.sent) {
      var envelope = JSON.readTree(sent.getBody());
      // dev/son rejects any other success type before calling its transaction service.
      assertThat(envelope.path("messageType").asText()).isEqualTo("ticket.issued.v1");
      assertThat(sent.getMessageProperties().getType()).isEqualTo("ticket.issued.v1");
      assertThat(envelope.path("aggregateVersion").asText()).isEqualTo("2");
      assertThat(envelope.path("data").path("state").asText()).isEqualTo("COMPLETED");
      assertThat(envelope.path("data").path("ticketCount").intValue()).isEqualTo(2);
      assertThat(envelope.path("data").path("failureCode").isNull()).isTrue();
      causations.add(envelope.path("causationId").asText());
    }
    assertThat(causations)
        .containsExactlyInAnyOrder(command.messageId().toString(), retry.messageId().toString());
  }

  @Test
  void sagaFailureIsFencedAndGoesToPaymentWithItsCanonicalType() {
    service.cancel(cancellation());
    var command = issue();
    service.issue(command);
    service.issue(command);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_tickets", Integer.class))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_ticket_deliveries", Integer.class))
        .isZero();
    var result = (TicketService.IssuanceResult) service.probe(order);
    assertThat(result.state()).isEqualTo("FAILED");
    assertThat(result.failureCode()).isEqualTo("EVENT_CANCELLED");
    var rabbit = new RecordingRabbit();
    var publisher =
        new com.flashticket.ticket_service.worker.TicketOutboxPublisher(
            jdbc,
            JSON,
            new JdbcTransactionManager(jdbc.getDataSource()),
            rabbit,
            java.time.Duration.ofSeconds(1),
            java.time.Duration.ofSeconds(30),
            saga());
    assertThat(publisher.publishBatch(10)).isEqualTo(1);
    assertThat(rabbit.routes).containsExactly("business.ex|ticket.issuance-failed.v1");
    var envelope = JSON.readTree(rabbit.sent.getFirst().getBody());
    assertThat(envelope.path("messageType").asText()).isEqualTo("ticket.issuance-result.v1");
    assertThat(envelope.path("data").path("ticketCount").intValue()).isZero();
    assertThat(envelope.path("data").path("issuanceId").asText())
        .isEqualTo(result.issuanceId().toString());
    assertThat(envelope.path("causationId").asText()).isEqualTo(command.messageId().toString());
  }

  @Test
  void pipelinesTicketConfirmsWithIndependentOutcomes() throws Exception {
    service.issue(issue());
    UUID original =
        jdbc.queryForObject("SELECT message_id FROM ticket_schema.tbl_outbox_messages", UUID.class);
    for (int index = 1; index < 5; index++)
      jdbc.update(
          "INSERT INTO ticket_schema.tbl_outbox_messages(message_id,aggregate_id,aggregate_version,message_type,schema_version,payload,occurred_at,correlation_id,causation_id,traceparent,next_attempt_at) SELECT ?,aggregate_id,aggregate_version,message_type,schema_version,payload,occurred_at+(? * interval '1 second'),correlation_id,causation_id,traceparent,next_attempt_at FROM ticket_schema.tbl_outbox_messages WHERE message_id=?",
          UUID.randomUUID(),
          index,
          original);
    var rabbit =
        org.mockito.Mockito.mock(org.springframework.amqp.rabbit.core.RabbitTemplate.class);
    org.mockito.Mockito.when(rabbit.getExchange()).thenReturn("business.ex");
    var sent = new ArrayList<org.springframework.amqp.rabbit.connection.CorrelationData>();
    var ids = new ArrayList<String>();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              assertThat(
                      org.springframework.transaction.support.TransactionSynchronizationManager
                          .isActualTransactionActive())
                  .isFalse();
              var outgoing = invocation.getArgument(2, org.springframework.amqp.core.Message.class);
              var correlation =
                  invocation.getArgument(
                      3, org.springframework.amqp.rabbit.connection.CorrelationData.class);
              assertThat(correlation.getId())
                  .isNotEqualTo(outgoing.getMessageProperties().getMessageId());
              sent.add(correlation);
              ids.add(outgoing.getMessageProperties().getMessageId());
              if (sent.size() == 4)
                throw new org.springframework.amqp.AmqpConnectException(
                    new java.net.ConnectException("test unavailable"));
              if (sent.size() == 3)
                correlation.setReturned(
                    new org.springframework.amqp.core.ReturnedMessage(
                        outgoing, 312, "NO_ROUTE", "business.ex", "ticket.issued.v1"));
              if (sent.size() == 5)
                for (int index = 0; index < sent.size(); index++)
                  if (index != 3)
                    sent.get(index)
                        .getFuture()
                        .complete(
                            new org.springframework.amqp.rabbit.connection.CorrelationData.Confirm(
                                index != 1, null));
              return null;
            })
        .when(rabbit)
        .send(
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any(org.springframework.amqp.core.Message.class),
            org.mockito.ArgumentMatchers.any(
                org.springframework.amqp.rabbit.connection.CorrelationData.class));
    var publisher =
        new com.flashticket.ticket_service.worker.TicketOutboxPublisher(
            jdbc,
            JSON,
            new JdbcTransactionManager(jdbc.getDataSource()),
            rabbit,
            java.time.Duration.ofMillis(200),
            java.time.Duration.ofSeconds(30),
            saga());
    assertThat(publisher.publishBatch(20)).isEqualTo(2);
    assertThat(sent).hasSize(5);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_outbox_messages WHERE published_at IS NOT NULL",
                Integer.class))
        .isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT last_error_code FROM ticket_schema.tbl_outbox_messages WHERE message_id=?",
                String.class,
                UUID.fromString(ids.get(1))))
        .isEqualTo("BROKER_NACK");
    assertThat(
            jdbc.queryForObject(
                "SELECT last_error_code FROM ticket_schema.tbl_outbox_messages WHERE message_id=?",
                String.class,
                UUID.fromString(ids.get(2))))
        .isEqualTo("UNROUTABLE");
    assertThat(
            jdbc.queryForObject(
                "SELECT last_error_code FROM ticket_schema.tbl_outbox_messages WHERE message_id=?",
                String.class,
                UUID.fromString(ids.get(3))))
        .isEqualTo("BROKER_UNAVAILABLE");
  }

  @Test
  void claimsDisjointTicketWavesAndFencesStaleCompletion() throws Exception {
    service.issue(issue());
    UUID original =
        jdbc.queryForObject("SELECT message_id FROM ticket_schema.tbl_outbox_messages", UUID.class);
    var ids = new ArrayList<UUID>();
    ids.add(original);
    for (int index = 1; index < 4; index++) {
      var id = UUID.randomUUID();
      ids.add(id);
      jdbc.update(
          "INSERT INTO ticket_schema.tbl_outbox_messages(message_id,aggregate_id,aggregate_version,message_type,schema_version,payload,occurred_at,correlation_id,next_attempt_at) SELECT ?,aggregate_id,aggregate_version,message_type,schema_version,payload,occurred_at+(? * interval '1 second'),correlation_id,next_attempt_at FROM ticket_schema.tbl_outbox_messages WHERE message_id=?",
          id,
          index,
          original);
    }
    var rabbit =
        org.mockito.Mockito.mock(org.springframework.amqp.rabbit.core.RabbitTemplate.class);
    org.mockito.Mockito.when(rabbit.getExchange()).thenReturn("business.ex");
    var sentIds = new java.util.concurrent.CopyOnWriteArrayList<UUID>();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              var outgoing = invocation.getArgument(2, org.springframework.amqp.core.Message.class);
              UUID id = UUID.fromString(outgoing.getMessageProperties().getMessageId());
              sentIds.add(id);
              if (id.equals(ids.get(1)))
                jdbc.update(
                    "UPDATE ticket_schema.tbl_outbox_messages SET attempts=attempts+1 WHERE message_id=?",
                    id);
              invocation
                  .getArgument(3, org.springframework.amqp.rabbit.connection.CorrelationData.class)
                  .getFuture()
                  .complete(
                      new org.springframework.amqp.rabbit.connection.CorrelationData.Confirm(
                          true, null));
              return null;
            })
        .when(rabbit)
        .send(
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any(org.springframework.amqp.core.Message.class),
            org.mockito.ArgumentMatchers.any(
                org.springframework.amqp.rabbit.connection.CorrelationData.class));
    var publisher =
        new com.flashticket.ticket_service.worker.TicketOutboxPublisher(
            jdbc,
            JSON,
            new JdbcTransactionManager(jdbc.getDataSource()),
            rabbit,
            java.time.Duration.ofSeconds(1),
            java.time.Duration.ofSeconds(30),
            saga());
    var locked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var head =
          executor.submit(
              () ->
                  (Void)
                      new org.springframework.transaction.support.TransactionTemplate(
                              new JdbcTransactionManager(jdbc.getDataSource()))
                          .execute(
                              status -> {
                                jdbc.queryForObject(
                                    "SELECT message_id FROM ticket_schema.tbl_outbox_messages WHERE message_id=? FOR UPDATE",
                                    UUID.class,
                                    original);
                                locked.countDown();
                                try {
                                  assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                                } catch (InterruptedException interrupted) {
                                  Thread.currentThread().interrupt();
                                  throw new AssertionError(interrupted);
                                }
                                return null;
                              }));
      try {
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(publisher.publishBatch(2)).isEqualTo(1);
        var other =
            new com.flashticket.ticket_service.worker.TicketOutboxPublisher(
                jdbc,
                JSON,
                new JdbcTransactionManager(jdbc.getDataSource()),
                rabbit,
                java.time.Duration.ofSeconds(1),
                java.time.Duration.ofSeconds(30),
                saga());
        assertThat(other.publishBatch(2)).isEqualTo(1);
        assertThat(sentIds).containsExactly(ids.get(1), ids.get(2), ids.get(3));
        assertThat(
                jdbc.queryForObject(
                    "SELECT published_at IS NULL FROM ticket_schema.tbl_outbox_messages WHERE message_id=?",
                    Boolean.class,
                    ids.get(1)))
            .isTrue();
      } finally {
        release.countDown();
      }
      head.get(5, TimeUnit.SECONDS);
    }
    jdbc.update(
        "UPDATE ticket_schema.tbl_outbox_messages SET published_at=NULL,attempts=0,next_attempt_at=clock_timestamp()");
    sentIds.clear();
    assertThat(publisher.publishBatch(100)).isEqualTo(3);
    assertThat(sentIds).hasSize(4);
  }

  @Test
  void boundsTicketWaveWaitsAndRecoversInterruptedClaims() throws Exception {
    var command = issue().data();
    for (boolean interrupt : List.of(false, true)) {
      jdbc.update("DELETE FROM ticket_schema.tbl_outbox_messages");
      service.issue(
          new Envelope<>(
              UUID.randomUUID(),
              TicketContracts.ISSUE,
              1,
              order,
              "2",
              Instant.now(),
              order,
              null,
              null,
              command));
      UUID original =
          jdbc.queryForObject(
              "SELECT message_id FROM ticket_schema.tbl_outbox_messages", UUID.class);
      for (int index = 1; index < 3; index++)
        jdbc.update(
            "INSERT INTO ticket_schema.tbl_outbox_messages(message_id,aggregate_id,aggregate_version,message_type,schema_version,payload,occurred_at,correlation_id,next_attempt_at) SELECT ?,aggregate_id,aggregate_version,message_type,schema_version,payload,occurred_at+(? * interval '1 second'),correlation_id,next_attempt_at FROM ticket_schema.tbl_outbox_messages WHERE message_id=?",
            UUID.randomUUID(),
            index,
            original);
      var rabbit =
          org.mockito.Mockito.mock(org.springframework.amqp.rabbit.core.RabbitTemplate.class);
      org.mockito.Mockito.when(rabbit.getExchange()).thenReturn("business.ex");
      var sent = new ArrayList<org.springframework.amqp.rabbit.connection.CorrelationData>();
      long[] lastSend = new long[1];
      org.mockito.Mockito.doAnswer(
              invocation -> {
                var correlation =
                    invocation.getArgument(
                        3, org.springframework.amqp.rabbit.connection.CorrelationData.class);
                sent.add(correlation);
                lastSend[0] = System.nanoTime();
                if (interrupt) Thread.currentThread().interrupt();
                else if (sent.size() == 3)
                  correlation
                      .getFuture()
                      .complete(
                          new org.springframework.amqp.rabbit.connection.CorrelationData.Confirm(
                              true, null));
                return null;
              })
          .when(rabbit)
          .send(
              org.mockito.ArgumentMatchers.anyString(),
              org.mockito.ArgumentMatchers.anyString(),
              org.mockito.ArgumentMatchers.any(org.springframework.amqp.core.Message.class),
              org.mockito.ArgumentMatchers.any(
                  org.springframework.amqp.rabbit.connection.CorrelationData.class));
      var publisher =
          new com.flashticket.ticket_service.worker.TicketOutboxPublisher(
              jdbc,
              JSON,
              new JdbcTransactionManager(jdbc.getDataSource()),
              rabbit,
              java.time.Duration.ofMillis(200),
              java.time.Duration.ofSeconds(30),
              saga());
      try {
        assertThat(publisher.publishBatch(20)).isEqualTo(interrupt ? 0 : 1);
        assertThat(sent).hasSize(interrupt ? 1 : 3);
        if (interrupt) assertThat(Thread.currentThread().isInterrupted()).isTrue();
        else
          assertThat(java.time.Duration.ofNanos(System.nanoTime() - lastSend[0]))
              .isLessThan(java.time.Duration.ofMillis(500));
      } finally {
        Thread.interrupted();
      }
      for (var correlation : sent)
        correlation
            .getFuture()
            .complete(
                new org.springframework.amqp.rabbit.connection.CorrelationData.Confirm(true, null));
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM ticket_schema.tbl_outbox_messages WHERE published_at IS NOT NULL",
                  Integer.class))
          .isEqualTo(interrupt ? 0 : 1);
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM ticket_schema.tbl_outbox_messages WHERE attempts=1",
                  Integer.class))
          .isEqualTo(3);
    }
  }

  @Test
  void outboxConfirmsAndReturnsControlPublicationAndRetryKeepsMessageId() {
    service.issue(issue());
    var rabbit = new RecordingRabbit();
    var publisher =
        new com.flashticket.ticket_service.worker.TicketOutboxPublisher(
            jdbc,
            JSON,
            new JdbcTransactionManager(jdbc.getDataSource()),
            rabbit,
            java.time.Duration.ofSeconds(1),
            java.time.Duration.ofSeconds(30),
            saga());
    rabbit.ack = false;
    assertThat(publisher.publishBatch(1)).isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_outbox_messages WHERE published_at IS NOT NULL",
                Integer.class))
        .isZero();
    jdbc.update("UPDATE ticket_schema.tbl_outbox_messages SET next_attempt_at=clock_timestamp()");
    rabbit.ack = true;
    assertThat(publisher.publishBatch(1)).isEqualTo(1);
    assertThat(rabbit.sent).hasSize(2);
    assertThat(rabbit.sent.get(0).getMessageProperties().getMessageId())
        .isEqualTo(rabbit.sent.get(1).getMessageProperties().getMessageId());
    var envelope = JSON.readTree(rabbit.sent.get(1).getBody());
    assertThat(envelope.path("aggregateVersion").asText()).isEqualTo("2");
    assertThat(envelope.path("data").path("ticketCount").intValue()).isEqualTo(2);
    jdbc.update(
        "UPDATE ticket_schema.tbl_outbox_messages SET published_at=NULL,next_attempt_at=clock_timestamp()");
    rabbit.returned = true;
    assertThat(publisher.publishBatch(1)).isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT last_error_code FROM ticket_schema.tbl_outbox_messages", String.class))
        .isEqualTo("UNROUTABLE");
  }

  @Test
  void rollsBackPreviouslyFlushedTicketChunksWhenLaterInsertFails() throws Exception {
    var original = issue();
    var base = original.data().purchase();
    var many =
        new OrderItem(
            UUID.randomUUID(), UUID.randomUUID(), "General", 65, "100", "6500", null, List.of());
    var purchase =
        new PurchaseSnapshot(
            1,
            order,
            event,
            buyer,
            base.customerEmail(),
            "1",
            "2",
            base.frozenAt(),
            base.expiresAt(),
            "VND",
            base.eventTitle(),
            base.eventStartsAt(),
            base.eventEndsAt(),
            null,
            "QUANTITY",
            null,
            "6500",
            "0",
            "6500",
            null,
            List.of(many));
    var command =
        new Envelope<>(
            original.messageId(),
            original.messageType(),
            1,
            order,
            "2",
            original.occurredAt(),
            order,
            null,
            null,
            new IssueTickets(order, charge, purchase));
    var watchedJdbc = org.mockito.Mockito.spy(jdbc);
    var batchSizes = new ArrayList<Integer>();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              batchSizes.add(((List<?>) invocation.getArgument(1)).size());
              return invocation.callRealMethod();
            })
        .when(watchedJdbc)
        .batchUpdate(
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.<List<Object[]>>any(),
            org.mockito.ArgumentMatchers.any(int[].class));
    var watchedService =
        new TicketService(
            watchedJdbc,
            JSON,
            new JdbcTransactionManager(jdbc.getDataSource()),
            tokens,
            saga(),
            applicationEventPublisher,
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    jdbc.execute(
        "ALTER TABLE ticket_schema.tbl_tickets ADD CONSTRAINT ticket_test_fail_chunk CHECK (ordinal < 65)");
    try {
      assertThatThrownBy(() -> watchedService.issue(command))
          .isInstanceOf(org.springframework.dao.DataAccessException.class);
    } finally {
      jdbc.execute("ALTER TABLE ticket_schema.tbl_tickets DROP CONSTRAINT ticket_test_fail_chunk");
    }
    assertThat(batchSizes).containsExactly(64, 1);
    for (String table :
        List.of("tbl_issuances", "tbl_tickets", "tbl_ticket_deliveries", "tbl_outbox_messages"))
      assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema." + table, Integer.class))
          .as("rollback rows in " + table)
          .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_inbox_messages WHERE consumer_name='ticket.issuance' AND message_id=?",
                Integer.class,
                command.messageId()))
        .as("failed issuance inbox row")
        .isZero();
    service.issue(command);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_tickets", Integer.class))
        .isEqualTo(65);
    assertThat(service.listTickets(order, buyer).tickets()).hasSize(65);
  }

  @Test
  void batchesTicketInsertsWithoutChangingOrdinalSeatOrQrRights() throws Exception {
    var original = issue();
    var base = original.data().purchase();
    var first =
        new OrderItem(
            UUID.randomUUID(), UUID.randomUUID(), "First", 1, "100", "100", null, List.of());
    var second =
        new OrderItem(
            UUID.randomUUID(), UUID.randomUUID(), "Second", 2, "100", "200", null, List.of());
    var third =
        new OrderItem(
            UUID.randomUUID(), UUID.randomUUID(), "Third", 62, "100", "6200", null, List.of());
    var purchase =
        new PurchaseSnapshot(
            1,
            order,
            event,
            buyer,
            base.customerEmail(),
            "1",
            "2",
            base.frozenAt(),
            base.expiresAt(),
            "VND",
            base.eventTitle(),
            base.eventStartsAt(),
            base.eventEndsAt(),
            null,
            "QUANTITY",
            null,
            "6500",
            "0",
            "6500",
            null,
            List.of(first, second, third));
    var command =
        new Envelope<>(
            original.messageId(),
            original.messageType(),
            1,
            order,
            "2",
            original.occurredAt(),
            order,
            null,
            null,
            new IssueTickets(order, charge, purchase));
    var watchedJdbc = org.mockito.Mockito.spy(jdbc);
    var batchSizes = new ArrayList<Integer>();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              batchSizes.add(((List<?>) invocation.getArgument(1)).size());
              return invocation.callRealMethod();
            })
        .when(watchedJdbc)
        .batchUpdate(
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.<List<Object[]>>any(),
            org.mockito.ArgumentMatchers.any(int[].class));
    var watchedService =
        new TicketService(
            watchedJdbc,
            JSON,
            new JdbcTransactionManager(jdbc.getDataSource()),
            tokens,
            saga(),
            applicationEventPublisher,
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    watchedService.issue(command);
    assertThat(batchSizes).containsExactly(64, 1);
    assertThat(
            jdbc.queryForList(
                "SELECT order_item_id,ordinal FROM ticket_schema.tbl_tickets ORDER BY order_item_id,ordinal"))
        .hasSize(65);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_tickets WHERE ordinal=1", Integer.class))
        .isEqualTo(3);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_tickets WHERE seat_id IS NULL AND sector_id IS NULL AND octet_length(qr_token_ciphertext)>0",
                Integer.class))
        .isEqualTo(65);
    var originalTickets = service.listTickets(order, buyer).tickets();
    var firstQr = service.qr(originalTickets.getFirst().ticketId(), buyer);
    var lastQr = service.qr(originalTickets.getLast().ticketId(), buyer);
    service.issue(
        new Envelope<>(
            UUID.randomUUID(),
            original.messageType(),
            1,
            order,
            "2",
            Instant.now(),
            order,
            original.messageId(),
            null,
            command.data()));
    assertThat(service.listTickets(order, buyer).tickets()).isEqualTo(originalTickets);
    assertThat(service.qr(originalTickets.getFirst().ticketId(), buyer)).isEqualTo(firstQr);
    assertThat(service.qr(originalTickets.getLast().ticketId(), buyer)).isEqualTo(lastQr);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_tickets", Integer.class))
        .isEqualTo(65);
  }

  @Test
  void verifiesMissingExtraAndIncorrectTicketCountsWithOneGroupedQuery() throws Exception {
    var original = issue();
    service.issue(original);
    var issuanceId =
        jdbc.queryForObject(
            "SELECT id FROM ticket_schema.tbl_issuances WHERE order_id=?", UUID.class, order);
    var expectedOrderItemId = original.data().purchase().items().getFirst().orderItemId();
    var watchedJdbc = org.mockito.Mockito.spy(jdbc);
    var watchedService =
        new TicketService(
            watchedJdbc,
            JSON,
            new JdbcTransactionManager(jdbc.getDataSource()),
            tokens,
            saga(),
            applicationEventPublisher,
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    watchedService.listTickets(order, buyer);
    var groupedReads =
        org.mockito.Mockito.mockingDetails(watchedJdbc).getInvocations().stream()
            .filter(
                invocation ->
                    invocation.getMethod().getName().equals("queryForList")
                        && invocation.getArgument(0).toString().contains("GROUP BY order_item_id"))
            .count();
    assertThat(groupedReads).isZero();
    watchedService.issue(
        new Envelope<>(
            UUID.randomUUID(),
            original.messageType(),
            original.schemaVersion(),
            order,
            original.aggregateVersion(),
            original.occurredAt(),
            order,
            original.messageId(),
            null,
            original.data()));
    var replayGroupedReads =
        org.mockito.Mockito.mockingDetails(watchedJdbc).getInvocations().stream()
            .filter(
                invocation ->
                    invocation.getMethod().getName().equals("queryForList")
                        && invocation.getArgument(0).toString().contains("GROUP BY order_item_id"))
            .count();
    assertThat(replayGroupedReads).isEqualTo(1);
    jdbc.update(
        "DELETE FROM ticket_schema.tbl_tickets WHERE issuance_id=? AND ordinal=1", issuanceId);
    assertThatThrownBy(() -> watchedService.listTickets(order, buyer))
        .isInstanceOfSatisfying(
            TicketProblem.class, failure -> assertThat(failure.status()).isEqualTo(503));
    jdbc.update(
        "INSERT INTO ticket_schema.tbl_tickets(id,issuance_id,event_id,order_item_id,ordinal,holder_subject,ticket_type_id,sector_id,seat_id,display_snapshot,state,qr_token_ciphertext,qr_key_version,qr_token_hash) SELECT gen_random_uuid(),issuance_id,event_id,?,1,holder_subject,ticket_type_id,sector_id,seat_id,display_snapshot,state,qr_token_ciphertext,qr_key_version,? FROM ticket_schema.tbl_tickets WHERE issuance_id=? LIMIT 1",
        expectedOrderItemId,
        UUID.randomUUID().toString(),
        issuanceId);
    assertThat(watchedService.listTickets(order, buyer).tickets()).hasSize(2);
    jdbc.update(
        "INSERT INTO ticket_schema.tbl_tickets(id,issuance_id,event_id,order_item_id,ordinal,holder_subject,ticket_type_id,sector_id,seat_id,display_snapshot,state,qr_token_ciphertext,qr_key_version,qr_token_hash) SELECT gen_random_uuid(),issuance_id,event_id,gen_random_uuid(),1,holder_subject,ticket_type_id,sector_id,seat_id,display_snapshot,state,qr_token_ciphertext,qr_key_version,? FROM ticket_schema.tbl_tickets WHERE issuance_id=? LIMIT 1",
        UUID.randomUUID().toString(),
        issuanceId);
    assertThatThrownBy(() -> watchedService.listTickets(order, buyer))
        .isInstanceOfSatisfying(
            TicketProblem.class, failure -> assertThat(failure.status()).isEqualTo(503));
    var finalGroupedReads =
        org.mockito.Mockito.mockingDetails(watchedJdbc).getInvocations().stream()
            .filter(
                invocation ->
                    invocation.getMethod().getName().equals("queryForList")
                        && invocation.getArgument(0).toString().contains("GROUP BY order_item_id"))
            .count();
    assertThat(finalGroupedReads).isEqualTo(1);
  }

  @Test
  void preservesCancellationAcrossReorderedIssuanceRecovery() throws Exception {
    var oldCommand = issue();
    service.issue(oldCommand);
    service.cancel(cancellation());
    assertThat(service.voidCancelled(20)).isEqualTo(2);
    var staleCommand =
        new Envelope<>(
            UUID.randomUUID(),
            oldCommand.messageType(),
            oldCommand.schemaVersion(),
            oldCommand.aggregateId(),
            oldCommand.aggregateVersion(),
            Instant.now(),
            oldCommand.correlationId(),
            oldCommand.messageId(),
            oldCommand.traceparent(),
            oldCommand.data());
    service.issue(staleCommand);
    assertThat(
            jdbc.queryForObject(
                "SELECT state FROM ticket_schema.tbl_issuances WHERE order_id=?",
                String.class,
                order))
        .isEqualTo("COMPLETED");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_tickets WHERE state='VOID'", Integer.class))
        .isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_tickets WHERE state='VALID'",
                Integer.class))
        .isZero();
    assertThat(service.voidCancelled(20)).isZero();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_tickets", Integer.class))
        .isEqualTo(2);
  }

  @Test
  void smtpFailureRetriesSameJobWithInlineQrWithoutChangingTickets() throws Exception {
    service.issue(issue());
    var mail = new RecordingMail();
    mail.fail = true;
    var worker =
        new com.flashticket.ticket_service.worker.TicketDeliveryWorker(
            jdbc,
            new JdbcTransactionManager(jdbc.getDataSource()),
            mail,
            "https://buyer.example.test",
            "tickets@example.test",
            java.time.Duration.ofSeconds(30),
            new com.flashticket.ticket_service.worker.TicketEmailComposer(
                tokens, JSON, "Asia/Ho_Chi_Minh"));
    assertThat(worker.deliverBatch(1)).isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_ticket_deliveries WHERE finished_at IS NOT NULL",
                Integer.class))
        .isZero();
    jdbc.update("UPDATE ticket_schema.tbl_ticket_deliveries SET next_attempt_at=clock_timestamp()");
    mail.fail = false;
    assertThat(worker.deliverBatch(1)).isEqualTo(1);
    assertThat(mail.sent).hasSize(1);
    mail.sent.getFirst().saveChanges();
    assertThat(mail.sent.getFirst().getAllRecipients()[0].toString())
        .isEqualTo("buyer@example.test");
    var parts = mailParts(mail.sent.getFirst());
    var images = parts.stream().filter(p -> mime(p, "image/png")).toList();
    assertThat(images).hasSize(2);
    var decoded = new HashSet<String>();
    for (var image : images) {
      try (var input = image.getInputStream()) {
        decoded.add(
            com.flashticket.ticket_service.qr.QrImageAssertions.decode(input.readAllBytes()));
      }
    }
    for (var ticket : service.listTickets(order, buyer).tickets())
      assertThat(decoded).contains(service.qr(ticket.ticketId(), buyer));
    var html = parts.stream().filter(p -> mime(p, "text/html")).findFirst().orElseThrow();
    assertThat((String) html.getContent())
        .contains("https://buyer.example.test/orders/" + order + "/tickets");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_ticket_deliveries", Integer.class))
        .isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_tickets", Integer.class))
        .isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_outbox_messages", Integer.class))
        .isEqualTo(1);
  }

  @Test
  void cancellationSuppressesPendingEmailAndStaleLeaseCannotFinishAnotherAttempt() {
    service.issue(issue());
    var mail = new RecordingMail();
    var worker =
        new com.flashticket.ticket_service.worker.TicketDeliveryWorker(
            jdbc,
            new JdbcTransactionManager(jdbc.getDataSource()),
            mail,
            "https://buyer.example.test",
            "tickets@example.test",
            java.time.Duration.ofSeconds(30),
            new com.flashticket.ticket_service.worker.TicketEmailComposer(
                tokens, JSON, "Asia/Ho_Chi_Minh"));
    mail.onSend =
        () -> jdbc.update("UPDATE ticket_schema.tbl_ticket_deliveries SET attempts=attempts+1");
    assertThat(worker.deliverBatch(1)).isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_ticket_deliveries WHERE finished_at IS NULL",
                Integer.class))
        .isEqualTo(1);
    service.cancel(cancellation());
    jdbc.update("UPDATE ticket_schema.tbl_ticket_deliveries SET next_attempt_at=clock_timestamp()");
    mail.sent.clear();
    mail.onSend = () -> {};
    worker.deliverBatch(1);
    assertThat(mail.sent).isEmpty();
    assertThat(
            jdbc.queryForObject(
                "SELECT outcome FROM ticket_schema.tbl_ticket_deliveries", String.class))
        .isEqualTo("NOT_SENT");
  }

  @Test
  void invalidBuyerUrlDefersOnlyEmailAndDoesNotThrow() {
    service.issue(issue());
    var mail = new RecordingMail();
    var worker =
        new com.flashticket.ticket_service.worker.TicketDeliveryWorker(
            jdbc,
            new JdbcTransactionManager(jdbc.getDataSource()),
            mail,
            "buyer.example.test",
            "tickets@example.test",
            java.time.Duration.ofSeconds(30),
            new com.flashticket.ticket_service.worker.TicketEmailComposer(tokens, JSON, "UTC"));
    assertThatCode(() -> worker.deliverBatch(1)).doesNotThrowAnyException();
    assertThat(mail.sent).isEmpty();
    assertThat(
            jdbc.queryForObject(
                "SELECT failure_code FROM ticket_schema.tbl_ticket_deliveries", String.class))
        .isEqualTo("DELIVERY_CONFIGURATION_UNAVAILABLE");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_ticket_deliveries WHERE finished_at IS NULL",
                Integer.class))
        .isEqualTo(1);
    assertThat(service.listTickets(order, buyer).issuanceState()).isEqualTo("COMPLETED");
    assertThat(service.listTickets(order, buyer).tickets()).hasSize(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_outbox_messages", Integer.class))
        .isEqualTo(1);
  }

  @Test
  void emailWithoutBuyerUrlRetriesSmtpAndKeepsQrAndSagaResult() throws Exception {
    service.issue(issue());
    var tickets = service.listTickets(order, buyer).tickets();
    var originalTokens = new HashSet<String>();
    for (var ticket : tickets) originalTokens.add(service.qr(ticket.ticketId(), buyer));
    var mail = new RecordingMail();
    mail.fail = true;
    var worker =
        new com.flashticket.ticket_service.worker.TicketDeliveryWorker(
            jdbc,
            new JdbcTransactionManager(jdbc.getDataSource()),
            mail,
            "",
            "tickets@example.test",
            java.time.Duration.ofSeconds(30),
            new com.flashticket.ticket_service.worker.TicketEmailComposer(tokens, JSON, "UTC"));
    assertThat(worker.deliverBatch(1)).isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT failure_code FROM ticket_schema.tbl_ticket_deliveries", String.class))
        .isEqualTo("SMTP_UNAVAILABLE");
    assertThat(mail.sent).isEmpty();
    assertThat(service.listTickets(order, buyer).issuanceState()).isEqualTo("COMPLETED");
    var rabbit = new RecordingRabbit();
    var publisher =
        new com.flashticket.ticket_service.worker.TicketOutboxPublisher(
            jdbc,
            JSON,
            new JdbcTransactionManager(jdbc.getDataSource()),
            rabbit,
            java.time.Duration.ofSeconds(1),
            java.time.Duration.ofSeconds(30),
            saga());
    assertThat(publisher.publishBatch(1)).isEqualTo(1);
    assertThat(rabbit.routes).containsExactly("business.ex|ticket.issued.v1");
    jdbc.update("UPDATE ticket_schema.tbl_ticket_deliveries SET next_attempt_at=clock_timestamp()");
    mail.fail = false;
    assertThat(worker.deliverBatch(1)).isEqualTo(1);
    assertThat(mail.sent).hasSize(1);
    mail.sent.getFirst().saveChanges();
    var parts = mailParts(mail.sent.getFirst());
    var images = parts.stream().filter(p -> mime(p, "image/png")).toList();
    assertThat(images).hasSize(2);
    var decoded = new HashSet<String>();
    for (var image : images) {
      try (var input = image.getInputStream()) {
        decoded.add(
            com.flashticket.ticket_service.qr.QrImageAssertions.decode(input.readAllBytes()));
      }
    }
    assertThat(decoded).containsExactlyInAnyOrderElementsOf(originalTokens);
    String html =
        (String)
            parts.stream().filter(p -> mime(p, "text/html")).findFirst().orElseThrow().getContent();
    String plain =
        (String)
            parts.stream()
                .filter(p -> mime(p, "text/plain"))
                .findFirst()
                .orElseThrow()
                .getContent();
    assertThat(html).doesNotContain("href=", "Xem vé của tôi");
    assertThat(plain).doesNotContain("Đăng nhập để xem");
    assertThat(service.listTickets(order, buyer).tickets()).isEqualTo(tickets);
    assertThat(
            jdbc.queryForObject(
                "SELECT outcome FROM ticket_schema.tbl_ticket_deliveries", String.class))
        .isEqualTo("DELIVERED");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ticket_schema.tbl_ticket_deliveries", Integer.class))
        .isEqualTo(1);
  }

  @Test
  void missingQrKeyDefersEmailAndRecoverySendsTheOriginalTickets() throws Exception {
    service.issue(issue());
    String original =
        service.qr(service.listTickets(order, buyer).tickets().getFirst().ticketId(), buyer);
    var mail = new RecordingMail();
    var worker =
        new com.flashticket.ticket_service.worker.TicketDeliveryWorker(
            jdbc,
            new JdbcTransactionManager(jdbc.getDataSource()),
            mail,
            "https://buyer.example.test",
            "tickets@example.test",
            java.time.Duration.ofSeconds(30),
            new com.flashticket.ticket_service.worker.TicketEmailComposer(tokens, JSON, "UTC"));
    Path ring = temp.resolve("ring.json");
    String keys = Files.readString(ring);
    Files.delete(ring);
    org.springframework.test.util.ReflectionTestUtils.setField(tokens, "keyRing", Map.of());
    assertThat(worker.deliverBatch(1)).isZero();
    assertThat(mail.sent).isEmpty();
    assertThat(
            jdbc.queryForObject(
                "SELECT failure_code FROM ticket_schema.tbl_ticket_deliveries", String.class))
        .isEqualTo("QR_UNAVAILABLE");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_schema.tbl_tickets", Integer.class))
        .isEqualTo(2);
    Files.writeString(ring, keys);
    tokens.loadKeyRing();
    jdbc.update("UPDATE ticket_schema.tbl_ticket_deliveries SET next_attempt_at=clock_timestamp()");
    assertThat(worker.deliverBatch(1)).isEqualTo(1);
    assertThat(service.qr(service.listTickets(order, buyer).tickets().getFirst().ticketId(), buyer))
        .isEqualTo(original);
  }

  static final class RecordingRabbit extends org.springframework.amqp.rabbit.core.RabbitTemplate {
    boolean ack = true, returned = false;
    final List<org.springframework.amqp.core.Message> sent = new ArrayList<>();
    final List<String> routes = new ArrayList<>();

    RecordingRabbit() {
      setExchange("business.ex");
    }

    @Override
    public void send(
        String exchange,
        String routing,
        org.springframework.amqp.core.Message message,
        org.springframework.amqp.rabbit.connection.CorrelationData correlation) {
      sent.add(message);
      routes.add(exchange + "|" + routing);
      if (returned)
        correlation.setReturned(
            new org.springframework.amqp.core.ReturnedMessage(
                message, 312, "NO_ROUTE", exchange, routing));
      correlation
          .getFuture()
          .complete(
              new org.springframework.amqp.rabbit.connection.CorrelationData.Confirm(
                  ack, ack ? null : "NACK"));
    }
  }

  static final class RecordingMail extends org.springframework.mail.javamail.JavaMailSenderImpl {
    boolean fail;
    Runnable onSend = () -> {};
    final List<jakarta.mail.internet.MimeMessage> sent = new ArrayList<>();

    @Override
    public void send(jakarta.mail.internet.MimeMessage... messages) {
      if (fail) throw new org.springframework.mail.MailSendException("sensitive SMTP fixture");
      sent.addAll(Arrays.asList(messages));
      onSend.run();
    }
  }

  static boolean mime(jakarta.mail.Part part, String type) {
    try {
      return part.isMimeType(type);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  static List<jakarta.mail.Part> mailParts(jakarta.mail.Part part) throws Exception {
    if (!part.isMimeType("multipart/*")) return List.of(part);
    var content = (jakarta.mail.Multipart) part.getContent();
    var result = new ArrayList<jakarta.mail.Part>();
    for (int i = 0; i < content.getCount(); i++) result.addAll(mailParts(content.getBodyPart(i)));
    return result;
  }
}
