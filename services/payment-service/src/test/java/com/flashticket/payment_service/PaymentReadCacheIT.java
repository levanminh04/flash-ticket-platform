package com.flashticket.payment_service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.flashticket.payment_service.client.BookingPurchaseClient;
import com.flashticket.payment_service.client.VNPayRefundClient;
import com.flashticket.payment_service.dto.common.ContractCodec;
import com.flashticket.payment_service.dto.common.Envelope;
import com.flashticket.payment_service.dto.message.*;
import com.flashticket.payment_service.dto.request.*;
import com.flashticket.payment_service.entity.enums.*;
import com.flashticket.payment_service.event.*;
import com.flashticket.payment_service.exception.PaymentException;
import com.flashticket.payment_service.messaging.PaymentMessageListener;
import com.flashticket.payment_service.redis.service.RedisService;
import com.flashticket.payment_service.repository.*;
import com.flashticket.payment_service.service.*;
import com.flashticket.payment_service.support.*;
import com.rabbitmq.client.Channel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("payment-flow-test")
@Import(PaymentHaInstanceConfiguration.class)
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PaymentReadCacheIT {
  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);

  @Autowired ApplicationContext context;
  @Autowired MockMvc mvc;
  @MockitoSpyBean RedisService redisService;
  String keyPrefix;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) throws Exception {
    PaymentPostgresFixture.registerProperties(registry, true);
    registry.add("cache.invalidation-outbox.worker-enabled", () -> false);
    registry.add("spring.data.redis.host", redis::getHost);
    registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    registry.add("spring.data.redis.username", () -> "");
    registry.add("spring.data.redis.password", () -> "");
    registry.add("spring.data.redis.database", () -> 0);
    registry.add("spring.data.redis.connect-timeout", () -> "PT0.2S");
    registry.add("spring.data.redis.timeout", () -> "PT0.2S");
    registry.add("management.health.redis.enabled", () -> false);
    registry.add("payment.read-cache.key-prefix", () -> "flash-ticket:it:payment:client-read:v1:");
    registry.add("payment.read-cache.payment-status-ttl", () -> "PT2S");
    registry.add("payment.read-cache.refund-list-ttl", () -> "PT10S");
    registry.add("payment.read-cache.refund-progress-ttl", () -> "PT5S");
    registry.add("payment.read-cache.reconciliation-ttl", () -> "PT30S");
  }

  private void drainCacheInvalidations() {
    var worker =
        context.getBean(com.flashticket.payment_service.cache.CacheInvalidationWorker.class);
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
                          "select count(*) from payment_schema.tbl_cache_invalidation_jobs",
                          Long.class))
                  .isZero();
            });
  }

  @BeforeEach
  void setUp() throws Exception {
    drainCacheInvalidations();
    PaymentPostgresFixture.resetDatabase();
    reset(
        redisService,
        context.getBean(BookingPurchaseClient.class),
        context.getBean(VNPayRefundClient.class));
    // JIT/handshake lạnh có thể vượt200ms; chờ readiness chỉ trong fixture, không nới timeout ứng
    // dụng.
    Awaitility.await()
        .atMost(Duration.ofSeconds(15))
        .ignoreExceptionsMatching(
            failure -> failure instanceof org.springframework.dao.DataAccessException)
        .untilAsserted(
            () ->
                assertThat(
                        context
                            .getBean(StringRedisTemplate.class)
                            .execute(
                                (org.springframework.data.redis.core.RedisCallback<String>)
                                    connection -> connection.ping()))
                    .isEqualTo("PONG"));
    keyPrefix = "flash-ticket:it:payment:" + UUID.randomUUID() + ":";
    var cache = context.getBean(PaymentReadCacheService.class);
    ReflectionTestUtils.setField(cache, "keyPrefix", keyPrefix);
    ReflectionTestUtils.setField(cache, "paymentStatusTtl", Duration.ofSeconds(2));
    ReflectionTestUtils.setField(cache, "refundListTtl", Duration.ofSeconds(10));
    ReflectionTestUtils.setField(cache, "refundProgressTtl", Duration.ofSeconds(5));
    ReflectionTestUtils.setField(cache, "reconciliationTtl", Duration.ofSeconds(30));
  }

  @Test
  void invalidatesOnlyAfterCommittedChanges() throws Exception {
    var event = UUID.randomUUID();
    var order = PaymentPostgresFixture.seedConfirmedOrder(context, event, "owner");
    var tx = context.getBean(TransactionTemplate.class);
    var key = keyPrefix + "order:" + order + ":generation";
    redisService.set(key, "initial");
    tx.executeWithoutResult(
        status -> {
          context.publishEvent(new PaymentChangedEvent(order, event));
          assertThat(redisService.get(key)).isEqualTo("initial");
        });
    drainCacheInvalidations();
    var committed = redisService.get(key);
    assertThat(committed).isNotEqualTo("initial");
    assertThatCode(() -> UUID.fromString(committed)).doesNotThrowAnyException();
    tx.executeWithoutResult(
        status -> {
          context.publishEvent(new PaymentChangedEvent(order, event));
          status.setRollbackOnly();
        });
    assertThat(redisService.get(key)).isEqualTo(committed);
    context.publishEvent(new PaymentChangedEvent(order, event));
    assertThat(redisService.get(key)).isEqualTo(committed);
    tx.executeWithoutResult(
        status -> {
          var charge =
              context
                  .getBean(ChargeRepository.class)
                  .findFirstByAttemptId(
                      context
                          .getBean(PaymentAttemptRepository.class)
                          .findFirstByOrderIdOrderByStartedAtDescIdDesc(order)
                          .orElseThrow()
                          .getId())
                  .orElseThrow();
          context
              .getBean(RefundService.class)
              .ensureRefund(charge, RefundReason.EVENT_CANCELLED, Instant.now());
          assertThat(redisService.get(key)).isEqualTo(committed);
          status.setRollbackOnly();
        });
    assertThat(
            context
                .getBean(JdbcTemplate.class)
                .queryForObject("select count(*) from payment_schema.tbl_refunds", Long.class))
        .isZero();
    assertThat(redisService.get(key)).isEqualTo(committed);
  }

  @Test
  void expiresPayloadsWithoutRefreshingHits() throws Exception {
    var event = UUID.randomUUID();
    var order = PaymentPostgresFixture.seedConfirmedOrder(context, event, "owner");
    var run = UUID.randomUUID();
    context
        .getBean(JdbcTemplate.class)
        .update(
            "insert into payment_schema.tbl_event_refund_runs(id,event_id,source_cancellation_id,selection_complete) values (?,?,?,false)",
            run,
            event,
            UUID.randomUUID());
    PaymentPostgresFixture.awaitReplay();
    var cache = context.getBean(PaymentReadCacheService.class);
    var before = Instant.now();
    var payment = cache.getPayment(order, null, "buyer-1");
    var page = cache.getRefunds(RefundState.FAILED, 0, 20);
    var progress = cache.getEventRefundProgress(event);
    var ledger = cache.getReconciliation(event, "owner", false);
    assertThat(ledger.asOf()).isAfterOrEqualTo(before);
    var template = context.getBean(StringRedisTemplate.class);
    var generations =
        List.of(
            keyPrefix + "order:" + order + ":generation",
            keyPrefix + "refunds:generation",
            keyPrefix + "event:" + event + ":refund-progress:generation",
            keyPrefix + "event:" + event + ":reconciliation:generation");
    var payloads =
        List.of(
            keyPrefix
                + "order:"
                + order
                + ":data:"
                + redisService.get(generations.get(0))
                + ":buyer:YnV5ZXItMQ",
            keyPrefix
                + "refunds:data:"
                + redisService.get(generations.get(1))
                + ":state:FAILED:page:0:size:20",
            keyPrefix
                + "event:"
                + event
                + ":refund-progress:data:"
                + redisService.get(generations.get(2)),
            keyPrefix
                + "event:"
                + event
                + ":reconciliation:data:"
                + redisService.get(generations.get(3))
                + ":actor:b3duZXI:scope:ORGANIZER");
    for (int i = 0; i < 4; i++) {
      assertThat(template.getExpire(generations.get(i), TimeUnit.MILLISECONDS)).isEqualTo(-1);
      assertThat(template.getExpire(payloads.get(i), TimeUnit.MILLISECONDS))
          .isPositive()
          .isLessThanOrEqualTo(List.of(2000L, 10000L, 5000L, 30000L).get(i));
    }
    clearInvocations(redisService);
    assertThat(cache.getPayment(order, null, "buyer-1")).isEqualTo(payment);
    assertThat(cache.getRefunds(RefundState.FAILED, 0, 20)).isEqualTo(page);
    assertThat(cache.getEventRefundProgress(event)).isEqualTo(progress);
    assertThat(cache.getReconciliation(event, "owner", false)).isEqualTo(ledger);
    verify(redisService, never()).set(anyString(), anyString(), any(Duration.class));
    var original = redisService.get(generations.get(1));
    redisService.clear(generations.get(1));
    cache.getRefunds(RefundState.FAILED, 0, 20);
    assertThat(redisService.get(generations.get(1))).isNotEqualTo(original);
    Awaitility.await()
        .atMost(Duration.ofSeconds(45))
        .untilAsserted(
            () -> {
              for (var payload : payloads) assertThat(template.hasKey(payload)).isFalse();
            });
    for (var generation : generations)
      assertThat(template.getExpire(generation, TimeUnit.MILLISECONDS)).isEqualTo(-1);
  }

  @Test
  void coversAttemptAndConfirmationInvalidation() throws Exception {
    var event = UUID.randomUUID();
    var purchase = PaymentPostgresFixture.purchase(context, event, "buyer-1");
    when(context
            .getBean(BookingPurchaseClient.class)
            .preparePurchaseSnapshot(purchase.orderId(), "buyer-1"))
        .thenReturn(purchase);
    var payment = context.getBean(PaymentService.class);
    var cache = context.getBean(PaymentReadCacheService.class);
    var key = keyPrefix + "order:" + purchase.orderId() + ":generation";
    var ledgerKey = keyPrefix + "event:" + event + ":reconciliation:generation";
    redisService.set(key, "before-create");
    var requestKey = UUID.randomUUID();
    var result =
        mvc.perform(
                post("/api/v1/payments")
                    .with(
                        jwt()
                            .jwt(token -> token.subject("buyer-1"))
                            .authorities(new SimpleGrantedAuthority("ROLE_BUYER")))
                    .header("Idempotency-Key", requestKey)
                    .contentType("application/json")
                    .content("{\"orderId\":\"" + purchase.orderId() + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    var attempt =
        context
            .getBean(JsonMapper.class)
            .readValue(
                context
                    .getBean(JsonMapper.class)
                    .readTree(result.getResponse().getContentAsString())
                    .path("data")
                    .toString(),
                com.flashticket.payment_service.dto.response.PaymentStart.class);
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isNotEqualTo("before-create");
    assertThat(cache.getPayment(purchase.orderId(), null, "buyer-1").latestAttempt().attemptState())
        .isEqualTo(PaymentAttemptState.PENDING);
    drainCacheInvalidations();
    var createdGeneration = redisService.get(key);
    payment.createPayment(
        new CreatePaymentRequest(purchase.orderId(), "127.0.0.1"),
        new MockHttpServletRequest(),
        "buyer-1",
        requestKey);
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isEqualTo(createdGeneration);
    assertThat(payment.handleIPN(Map.of())).contains("97");
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isEqualTo(createdGeneration);
    var ipn = PaymentPostgresFixture.signedIpn(attempt);
    assertThat(payment.handleIPN(ipn)).contains("00");
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isNotEqualTo(createdGeneration);
    assertThat(cache.getPayment(purchase.orderId(), null, "buyer-1").latestAttempt().attemptState())
        .isEqualTo(PaymentAttemptState.SUCCEEDED);
    drainCacheInvalidations();
    var ipnGeneration = redisService.get(key);
    assertThat(payment.handleIPN(ipn)).contains("02");
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isEqualTo(ipnGeneration);
    var charge =
        context
            .getBean(JdbcTemplate.class)
            .queryForObject(
                "select id from payment_schema.tbl_charges where order_id=?",
                UUID.class,
                purchase.orderId());
    var decision =
        new Envelope<>(
            UUID.randomUUID(),
            "booking.payment-decision.v1",
            1,
            purchase.orderId(),
            "1",
            Instant.now(),
            purchase.orderId(),
            null,
            null,
            new PaymentDecision(
                purchase.orderId(),
                charge,
                Instant.now(),
                PaymentDecisionOutcome.ACCEPTED,
                charge));
    drainCacheInvalidations();
    var beforeLedger = redisService.get(ledgerKey);
    context.getBean(PaymentSagaService.class).recordPaymentDecision(decision);
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isNotEqualTo(ipnGeneration);
    drainCacheInvalidations();
    assertThat(redisService.get(ledgerKey)).isNotEqualTo(beforeLedger);
    assertThat(cache.getPayment(purchase.orderId(), null, "buyer-1").acceptedChargeId())
        .isEqualTo(charge);
    drainCacheInvalidations();
    var decisionGeneration = redisService.get(key);
    context.getBean(PaymentSagaService.class).recordPaymentDecision(decision);
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isEqualTo(decisionGeneration);
  }

  @Test
  void coversRefundCreationAndCompletionInvalidation() throws Exception {
    var refunds = context.getBean(RefundService.class);
    var tx = context.getBean(TransactionTemplate.class);
    var jdbc = context.getBean(JdbcTemplate.class);
    var cache = context.getBean(PaymentReadCacheService.class);
    for (boolean manual : List.of(false, true)) {
      var event = UUID.randomUUID();
      var order = PaymentPostgresFixture.seedConfirmedOrder(context, event, "owner");
      var chargeId =
          jdbc.queryForObject(
              "select id from payment_schema.tbl_charges where order_id=?", UUID.class, order);
      cache.getPayment(order, null, "buyer-1");
      cache.getRefunds(RefundState.FAILED, 0, 1);
      var key = keyPrefix + "order:" + order + ":generation";
      drainCacheInvalidations();
      var beforeCreate = redisService.get(key);
      var refund =
          tx.execute(
              status ->
                  refunds.ensureRefund(
                      context.getBean(ChargeRepository.class).findById(chargeId).orElseThrow(),
                      RefundReason.EVENT_CANCELLED,
                      Instant.now()));
      drainCacheInvalidations();
      assertThat(redisService.get(key)).isNotEqualTo(beforeCreate);
      assertThat(cache.getPayment(order, null, "buyer-1").refunds()).hasSize(1);
      drainCacheInvalidations();
      var createdGeneration = redisService.get(key);
      tx.executeWithoutResult(
          status ->
              refunds.ensureRefund(
                  context.getBean(ChargeRepository.class).findById(chargeId).orElseThrow(),
                  RefundReason.EVENT_CANCELLED,
                  Instant.now()));
      drainCacheInvalidations();
      assertThat(redisService.get(key)).isEqualTo(createdGeneration);
      jdbc.update(
          "update payment_schema.tbl_refunds set state='FAILED' where id=?", refund.getId());
      PaymentPostgresFixture.awaitReplay();
      context.publishEvent(new RefundChangedEvent(order, event)); // Không TX: không tự invalidate.
      // Chuẩn bị cache FAILED bằng xóa đúng payload namespace trong fixture, không flush DB Redis.
      redisService.clear(keyPrefix + "refunds:generation");
      var failed = cache.getRefunds(RefundState.FAILED, 0, 1);
      assertThat(failed.totalElements()).isEqualTo(1);
      if (manual) {
        assertThat(
                refunds
                    .settleRefundManually(
                        refund.getId(), new ManualSettlementRequest("manual-reference"), "admin")
                    .state())
            .isEqualTo(RefundState.SUCCEEDED);
      } else {
        refunds.retryRefund(refund.getId());
        drainCacheInvalidations();
        var retryGeneration = redisService.get(key);
        assertThat(retryGeneration).isNotEqualTo(createdGeneration);
        refunds.retryRefund(refund.getId());
        drainCacheInvalidations();
        assertThat(redisService.get(key)).isEqualTo(retryGeneration);
        refunds.pollRefund(refund.getId());
        drainCacheInvalidations();
        assertThat(redisService.get(key)).isNotEqualTo(retryGeneration);
      }
      drainCacheInvalidations();
      PaymentPostgresFixture.awaitReplay();
      assertThat(cache.getRefunds(RefundState.FAILED, 0, 1).totalElements()).isZero();
      assertThat(cache.getPayment(order, null, "buyer-1").refunds().getFirst().state())
          .isEqualTo(RefundState.SUCCEEDED);
      drainCacheInvalidations();
      var completed = redisService.get(key);
      if (manual)
        refunds.settleRefundManually(
            refund.getId(), new ManualSettlementRequest("manual-reference"), "admin");
      else refunds.sendRefund(refund.getId());
      drainCacheInvalidations();
      assertThat(redisService.get(key)).isEqualTo(completed);
    }
    // Các nhánh Saga đều dùng ensureRefund; state guard replay không tạo refund lần hai.
    for (var reason : List.of("LATE", "DUPLICATE", "ISSUANCE", "RECOVERY")) {
      var event = UUID.randomUUID();
      var order = PaymentPostgresFixture.seedConfirmedOrder(context, event, "owner");
      var chargeId =
          jdbc.queryForObject(
              "select id from payment_schema.tbl_charges where order_id=?", UUID.class, order);
      var key = keyPrefix + "order:" + order + ":generation";
      redisService.set(key, "before");
      if (reason.equals("LATE")) {
        jdbc.update("delete from payment_schema.tbl_payment_confirmations where order_id=?", order);
        jdbc.update(
            "update payment_schema.tbl_payment_sagas set state='WAITING_BOOKING' where order_id=?",
            order);
        context
            .getBean(PaymentSagaService.class)
            .recordPaymentDecision(
                new Envelope<>(
                    UUID.randomUUID(),
                    "booking.payment-decision.v1",
                    1,
                    order,
                    "1",
                    Instant.now(),
                    order,
                    null,
                    null,
                    new PaymentDecision(
                        order, chargeId, Instant.now(), PaymentDecisionOutcome.LATE, null)));
      } else if (reason.equals("DUPLICATE")) {
        var attemptId =
            jdbc.queryForObject(
                "select attempt_id from payment_schema.tbl_charges where id=?",
                UUID.class,
                chargeId);
        var charge =
            tx.execute(
                status ->
                    context
                        .getBean(ChargeRepository.class)
                        .save(
                            com.flashticket.payment_service.entity.Charge.received(
                                context
                                    .getBean(PaymentAttemptRepository.class)
                                    .findById(attemptId)
                                    .orElseThrow(),
                                UUID.randomUUID().toString(),
                                Instant.now(),
                                Instant.now())));
        tx.executeWithoutResult(
            status -> context.getBean(PaymentSagaService.class).recordSuccessfulCharge(charge));
      } else if (reason.equals("ISSUANCE")) {
        jdbc.update(
            "update payment_schema.tbl_payment_sagas set state='WAITING_TICKETS' where order_id=?",
            order);
        context
            .getBean(PaymentSagaService.class)
            .recordIssuanceResult(
                new Envelope<>(
                    UUID.randomUUID(),
                    "ticket.issuance-result.v1",
                    1,
                    order,
                    "1",
                    Instant.now(),
                    order,
                    null,
                    null,
                    new IssuanceResult(
                        order,
                        chargeId,
                        UUID.randomUUID(),
                        IssuanceState.FAILED,
                        0,
                        "TEST_FAILURE")));
      } else {
        jdbc.update(
            "update payment_schema.tbl_event_finance_snapshots set cancellation_id=?,cancelled_at=now() where event_id=?",
            UUID.randomUUID(),
            event);
        jdbc.update(
            "update payment_schema.tbl_payment_sagas set state='WAITING_TICKETS' where order_id=?",
            order);
        context.getBean(PaymentSagaService.class).recoverSaga(order);
      }
      drainCacheInvalidations();
      assertThat(redisService.get(key)).as(reason).isNotEqualTo("before");
      assertThat(
              jdbc.queryForObject(
                  "select count(*) from payment_schema.tbl_refunds where order_id=?",
                  Long.class,
                  order))
          .isEqualTo(1);
    }
  }

  @Test
  void coversCancellationAndSelectionCompletionInvalidation() throws Exception {
    var event = UUID.randomUUID();
    var order = PaymentPostgresFixture.seedConfirmedOrder(context, event, "owner");
    var refunds = context.getBean(RefundService.class);
    var cache = context.getBean(PaymentReadCacheService.class);
    var jdbc = context.getBean(JdbcTemplate.class);
    var progressKey = keyPrefix + "event:" + event + ":refund-progress:generation";
    redisService.set(progressKey, "before");
    var cancellationNode =
        (tools.jackson.databind.node.ObjectNode)
            context
                .getBean(JsonMapper.class)
                .readTree(
                    new org.springframework.core.io.ClassPathResource(
                            "contracts/EventCancellation.json")
                        .getContentAsString(StandardCharsets.UTF_8));
    cancellationNode.put("eventId", event.toString());
    ((tools.jackson.databind.node.ObjectNode) cancellationNode.get("sales"))
        .put("eventId", event.toString());
    ((tools.jackson.databind.node.ObjectNode) cancellationNode.get("access"))
        .put("eventId", event.toString());
    var cancellationData =
        context.getBean(ContractCodec.class).fromTree(cancellationNode, EventCancellation.class);
    var cancellation =
        new Envelope<>(
            UUID.randomUUID(),
            "event.cancelled.v1",
            1,
            event,
            "1",
            Instant.now(),
            event,
            null,
            null,
            cancellationData);
    refunds.recordEventCancellation(cancellation);
    drainCacheInvalidations();
    assertThat(redisService.get(progressKey)).isNotEqualTo("before");
    drainCacheInvalidations();
    var first = redisService.get(progressKey);
    refunds.recordEventCancellation(cancellation);
    drainCacheInvalidations();
    assertThat(redisService.get(progressKey)).isEqualTo(first);
    var run =
        jdbc.queryForObject(
            "select id from payment_schema.tbl_event_refund_runs where event_id=?",
            UUID.class,
            event);
    PaymentPostgresFixture.awaitReplay();
    assertThat(cache.getEventRefundProgress(event).selectionComplete()).isFalse();
    PaymentPostgresFixture.psql(true, "select pg_wal_replay_pause()");
    try {
      refunds.selectEventRefundOrders(run, 1);
      drainCacheInvalidations();
      assertThat(redisService.get(progressKey)).isNotEqualTo(first);
      // Đổi token không xóa replica lag: standby vẫn có thể trả snapshot cũ.
      assertThat(cache.getEventRefundProgress(event).selectedOrderCount()).isZero();
    } finally {
      PaymentPostgresFixture.psql(true, "select pg_wal_replay_resume()");
      PaymentPostgresFixture.awaitReplay();
    }
    redisService.clear(progressKey);
    assertThat(cache.getEventRefundProgress(event).selectedOrderCount()).isEqualTo(1);
    drainCacheInvalidations();
    var selected = redisService.get(progressKey);
    refunds.selectEventRefundOrders(run, 1); // Batch cuối rỗng sau một trang đầy.
    drainCacheInvalidations();
    assertThat(redisService.get(progressKey)).isNotEqualTo(selected);
    PaymentPostgresFixture.awaitReplay();
    assertThat(cache.getEventRefundProgress(event).selectionComplete()).isTrue();
    drainCacheInvalidations();
    var completeSelection = redisService.get(progressKey);
    refunds.selectEventRefundOrders(run, 1);
    drainCacheInvalidations();
    assertThat(redisService.get(progressKey)).isEqualTo(completeSelection);
    var refund =
        jdbc.queryForObject(
            "select id from payment_schema.tbl_refunds where order_id=?", UUID.class, order);
    refunds.sendRefund(refund);
    drainCacheInvalidations();
    assertThat(redisService.get(progressKey)).isNotEqualTo(completeSelection);
    PaymentPostgresFixture.awaitReplay();
    var completed = cache.getEventRefundProgress(event);
    assertThat(completed.completedAt()).isNotNull();
    assertThat(completed.refundedCount()).isEqualTo(1);
    assertThat(completed.pendingCount()).isZero();
  }

  @Test
  void coversFinanceOwnershipAndPayoutInvalidation() throws Exception {
    var event = UUID.randomUUID();
    var finance = context.getBean(FinanceService.class);
    var cache = context.getBean(PaymentReadCacheService.class);
    var key = keyPrefix + "event:" + event + ":reconciliation:generation";
    redisService.set(key, "before");
    var configuration =
        new Envelope<>(
            UUID.randomUUID(),
            "event.finance-configured.v1",
            1,
            event,
            "1",
            Instant.now(),
            event,
            null,
            null,
            new FinanceConfiguration(
                event, "owner-a", Instant.now().minusSeconds(3600), "0.075", "1", "VND"));
    finance.recordFinanceConfiguration(configuration);
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isNotEqualTo("before");
    drainCacheInvalidations();
    var inserted = redisService.get(key);
    finance.recordFinanceConfiguration(configuration);
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isEqualTo(inserted);
    finance.recordFinanceConfiguration(
        new Envelope<>(
            UUID.randomUUID(),
            "event.finance-configured.v1",
            1,
            event,
            "1",
            Instant.now(),
            event,
            null,
            null,
            new FinanceConfiguration(
                event, "ignored-old-version", Instant.now(), "0.075", "1", "VND")));
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isEqualTo(inserted);
    var payload = cache.getReconciliation(event, "owner-a", false);
    var dataKey =
        keyPrefix
            + "event:"
            + event
            + ":reconciliation:data:"
            + inserted
            + ":actor:b3duZXItYQ:scope:ORGANIZER";
    assertThat(redisService.get(dataKey)).isNotNull();
    PaymentPostgresFixture.awaitReplay();
    PaymentPostgresFixture.psql(true, "select pg_wal_replay_pause()");
    doThrow(new DataAccessResourceFailureException("invalidation fixture failure"))
        .when(redisService)
        .set(eq(key), anyString());
    try {
      finance.recordFinanceConfiguration(
          new Envelope<>(
              UUID.randomUUID(),
              "event.finance-configured.v1",
              1,
              event,
              "2",
              Instant.now(),
              event,
              null,
              null,
              new FinanceConfiguration(
                  event, "owner-b", payload.eventEndsAt(), "0.075", "2", "VND")));
      var worker =
          context.getBean(com.flashticket.payment_service.cache.CacheInvalidationWorker.class);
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
      assertThat(
              context
                  .getBean(JdbcTemplate.class)
                  .queryForObject(
                      "SELECT count(*) FROM payment_schema.tbl_cache_invalidation_jobs WHERE last_error_code='REDIS_UNAVAILABLE'",
                      Long.class))
          .isPositive();
      assertThat(redisService.get(key)).isEqualTo(inserted);
      assertThat(redisService.get(dataKey)).isNotNull();
      var observations =
          PaymentPostgresFixture.inspectRead(
              () ->
                  mvc.perform(
                          get("/api/v1/events/" + event + "/reconciliation")
                              .with(
                                  jwt()
                                      .jwt(token -> token.subject("owner-a"))
                                      .authorities(new SimpleGrantedAuthority("ROLE_ORGANIZER"))))
                      .andExpect(status().isNotFound())
                      .andReturn());
      assertThat(observations).hasSize(1);
      assertThat(observations.getFirst().get("replica")).isEqualTo(false);
    } finally {
      doCallRealMethod().when(redisService).set(eq(key), anyString());
      PaymentPostgresFixture.psql(true, "select pg_wal_replay_resume()");
      PaymentPostgresFixture.awaitReplay();
    }
    drainCacheInvalidations();
    assertThat(cache.getReconciliation(event, "owner-b", false).organizerSubject())
        .isEqualTo("owner-b");
    finance.confirmReconciliation(
        event, new ReconciliationRequest("verified local fixture"), "admin");
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isNotEqualTo(inserted);
    drainCacheInvalidations();
    var reconciled = redisService.get(key);
    assertThat(cache.getReconciliation(event, "owner-b", false).reconciledAt()).isNotNull();
    finance.recordFinanceConfiguration(
        new Envelope<>(
            UUID.randomUUID(),
            "event.finance-configured.v1",
            1,
            event,
            "3",
            Instant.now(),
            event,
            null,
            null,
            new FinanceConfiguration(event, "ignored", payload.eventEndsAt(), "0.1", "3", "VND")));
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isEqualTo(reconciled);
    finance.markEventPaid(event, "admin");
    drainCacheInvalidations();
    assertThat(redisService.get(key)).isNotEqualTo(reconciled);
    assertThat(cache.getReconciliation(event, "owner-b", false).paidAt()).isNotNull();
  }

  @Test
  void preservesClientSecurityAndHttpContracts() throws Exception {
    var event = UUID.randomUUID();
    var order = PaymentPostgresFixture.seedConfirmedOrder(context, event, "owner");
    context
        .getBean(JdbcTemplate.class)
        .update(
            "insert into payment_schema.tbl_event_refund_runs(id,event_id,source_cancellation_id,selection_complete) values (?,?,?,false)",
            UUID.randomUUID(),
            event,
            UUID.randomUUID());
    PaymentPostgresFixture.awaitReplay();
    for (var reportPath :
        List.of(
            "/api/v1/admin/refunds",
            "/api/v1/admin/events/" + event + "/refund-progress",
            "/api/v1/events/" + event + "/reconciliation")) {
      for (int hit = 0; hit < 2; hit++) {
        mvc.perform(
                get(reportPath)
                    .with(
                        jwt()
                            .jwt(token -> token.subject("admin"))
                            .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
            .andExpect(status().isOk())
            .andExpect(
                header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
            .andExpect(jsonPath("$.data").isMap());
      }
      mvc.perform(get(reportPath).with(jwt().authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
          .andExpect(status().isForbidden());
    }
    var path = "/api/v1/orders/" + order + "/payment";
    mvc.perform(get(path)).andExpect(status().isUnauthorized());
    mvc.perform(get(path).with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ORGANIZER"))))
        .andExpect(status().isForbidden());
    mvc.perform(
            get(path)
                .with(
                    jwt()
                        .jwt(token -> token.subject("buyer-1"))
                        .authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
        .andExpect(status().isOk())
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
        .andExpect(jsonPath("$.data.orderId").value(order.toString()));
    mvc.perform(
            get(path)
                .with(
                    jwt()
                        .jwt(token -> token.subject("foreign"))
                        .authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
        .andExpect(status().isNotFound());
    var request = UUID.randomUUID();
    var observations =
        PaymentPostgresFixture.inspectRead(
            () ->
                mvc.perform(
                        get(path)
                            .param("requestId", request.toString())
                            .with(
                                jwt()
                                    .jwt(token -> token.subject("buyer-1"))
                                    .authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.startRequest.requestId").value(request.toString()))
                    .andReturn());
    assertThat(observations).isNotEmpty();
    for (var query : List.of("?page=-1", "?size=101", "?state=BOGUS"))
      mvc.perform(
              get("/api/v1/admin/refunds" + query)
                  .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
          .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/v1/orders/not-a-uuid/payment")
                .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
        .andExpect(status().isBadRequest());
    clearInvocations(redisService);
    assertThat(context.getBean(FinanceService.class).getFinancialSummary(event).eventId())
        .isEqualTo(event);
    assertThat(context.getBean(PaymentService.class).handleIPN(Map.of())).contains("97");
    assertThatThrownBy(() -> context.getBean(PaymentService.class).handleReturn(Map.of()))
        .isInstanceOf(PaymentException.class);
    verifyNoInteractions(redisService);
  }

  @Test
  void reducesDatabaseReadsOnWarmCaches() throws Exception {
    var event = UUID.randomUUID();
    var order = PaymentPostgresFixture.seedConfirmedOrder(context, event, "owner");
    context
        .getBean(JdbcTemplate.class)
        .update(
            "insert into payment_schema.tbl_event_refund_runs(id,event_id,source_cancellation_id,selection_complete) values (?,?,?,false)",
            UUID.randomUUID(),
            event,
            UUID.randomUUID());
    PaymentPostgresFixture.awaitReplay();
    var cache = context.getBean(PaymentReadCacheService.class);
    var reads =
        List.<Callable<?>>of(
            () -> cache.getPayment(order, null, "buyer-1"),
            () -> cache.getRefunds(RefundState.FAILED, 0, 20),
            () -> cache.getEventRefundProgress(event),
            () -> cache.getReconciliation(event, "owner", false));
    var fields =
        List.of("paymentStatusTtl", "refundListTtl", "refundProgressTtl", "reconciliationTtl");
    for (int api = 0; api < reads.size(); api++) {
      var read = reads.get(api);
      var cold = PaymentPostgresFixture.inspectRead(read);
      assertThat(cold).isNotEmpty();
      var warm = PaymentPostgresFixture.inspectRead(read);
      if (api == 3) {
        assertThat(warm).hasSize(1);
        assertThat(warm.getFirst().get("replica")).isEqualTo(false);
        assertThat(warm.getFirst().get("sql").toString())
            .contains("tbl_event_finance_snapshots")
            .doesNotContain("sum(", "count(");
      } else assertThat(warm).isEmpty();
      for (var observation : cold)
        assertThat(observation.get("replica")).isEqualTo(api == 1 || api == 2);
      ReflectionTestUtils.setField(cache, fields.get(api), Duration.ZERO);
      var disabled = PaymentPostgresFixture.inspectRead(read);
      assertThat(disabled).isNotEmpty();
      ReflectionTestUtils.setField(
          cache, fields.get(api), Duration.ofSeconds(List.of(2, 10, 5, 30).get(api)));
      System.out.printf(
          "CACHE_SQL A%d cold=%d warm=%d disabled=%d%n",
          api + 1, cold.size(), warm.size(), disabled.size());
      for (boolean enabled : List.of(true, false)) {
        ReflectionTestUtils.setField(
            cache,
            fields.get(api),
            enabled ? Duration.ofSeconds(List.of(2, 10, 5, 30).get(api)) : Duration.ZERO);
        for (int i = 0; i < 20; i++) read.call();
        clearInvocations(redisService);
        var latencies = new long[50];
        var started = System.nanoTime();
        int selects = 0;
        for (int i = 0; i < latencies.length; i++) {
          long begin = System.nanoTime();
          selects += PaymentPostgresFixture.inspectRead(read).size();
          latencies[i] = System.nanoTime() - begin;
        }
        long elapsed = System.nanoTime() - started;
        Arrays.sort(latencies);
        long hits =
            mockingDetails(redisService).getInvocations().stream()
                .filter(
                    invocation ->
                        invocation.getMethod().getName().equals("get")
                            && invocation.getArgument(0, String.class).contains(":data:")
                            && invocation.getRawArguments().length == 1)
                .count();
        // Requests từng đọc payload; source SELECT count mới là bằng chứng DB reduction.
        System.out.printf(
            Locale.ROOT,
            "CACHE_BENCH A%d cache=%s requests=50 payloadReads=%d selects=%d p50ms=%.3f p95ms=%.3f rps=%.2f elapsedMs=%.2f witness=enabled%n",
            api + 1,
            enabled,
            hits,
            selects,
            latencies[24] / 1e6,
            latencies[47] / 1e6,
            50e9 / elapsed,
            elapsed / 1e6);
      }
      ReflectionTestUtils.setField(
          cache, fields.get(api), Duration.ofSeconds(List.of(2, 10, 5, 30).get(api)));
    }
  }

  @Test
  void keepsRedisOptionalForServiceAvailability() throws Exception {
    var event = UUID.randomUUID();
    var order = PaymentPostgresFixture.seedConfirmedOrder(context, event, "owner");
    var cache = context.getBean(PaymentReadCacheService.class);
    cache.getPayment(order, null, "buyer-1");
    redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
    try {
      assertThat(cache.getPayment(order, null, "buyer-1").orderId()).isEqualTo(order);
      assertThat(cache.getRefunds(RefundState.FAILED, 0, 20).items()).isEmpty();
      var updated = context.getBean(FinanceService.class);
      updated.recordFinanceConfiguration(
          new Envelope<>(
              UUID.randomUUID(),
              "event.finance-configured.v1",
              1,
              event,
              "2",
              Instant.now(),
              event,
              null,
              null,
              new FinanceConfiguration(
                  event, "owner-new", Instant.now().minusSeconds(3600), "0.075", "2", "VND")));
      assertThat(updated.getReconciliation(event, "owner-new", false).organizerSubject())
          .isEqualTo("owner-new");
    } finally {
      redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
    }
    doThrow(new DataAccessResourceFailureException("after-commit fixture failure"))
        .when(redisService)
        .set(anyString(), anyString());
    var configuredEvent = UUID.randomUUID();
    var envelope =
        new Envelope<>(
            UUID.randomUUID(),
            "event.finance-configured.v1",
            1,
            configuredEvent,
            "1",
            Instant.now(),
            configuredEvent,
            null,
            null,
            new FinanceConfiguration(
                configuredEvent, "owner", Instant.now().minusSeconds(3600), "0.075", "1", "VND"));
    var properties = new MessageProperties();
    properties.setDeliveryTag(42L);
    var message =
        new Message(
            context.getBean(ContractCodec.class).write(envelope).getBytes(StandardCharsets.UTF_8),
            properties);
    var channel = mock(Channel.class);
    context.getBean(PaymentMessageListener.class).onFinanceConfigured(message, channel);
    verify(channel).basicAck(42L, false);
    verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    assertThat(
            context
                .getBean(FinanceService.class)
                .getReconciliation(configuredEvent, "owner", false)
                .organizerSubject())
        .isEqualTo("owner");
    doCallRealMethod().when(redisService).set(anyString(), anyString());
    drainCacheInvalidations();
    assertThat(context.containsBean("redisHealthContributor")).isFalse();
  }
}
