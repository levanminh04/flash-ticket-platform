import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { SharedArray } from 'k6/data';
import { Counter, Rate, Trend } from 'k6/metrics';
import { buildReadOnlyRequest, readOnlyOutcome, validateReadOnlyInputs, isAllowedOrigin } from './shared/get-only.js';
import { arrivalScenario, paymentSchedule, bookingSchedule, bookingSeatBudget, GET_ONLY_RAMP_DOWN_SECONDS, GET_ONLY_RAMP_SECONDS, phaseAt } from './shared/model.js';
import { classifyBooking, validateFullFlowEvidence } from './shared/contracts.js';

const env = __ENV;
const mode = env.K6_WORKLOAD_MODE || 'get-only';
if (!['get-only', 'booking-hold', 'full-flow', 'payment-create'].includes(mode)) throw Error('K6_WORKLOAD_MODE_INVALID');

function integer(name, fallback, min, max) {
  const value = Number(env[name] || fallback);
  if (!Number.isSafeInteger(value) || value < min || value > max) throw Error(name + '_INVALID');
  return value;
}

const baseUrl = env.K6_BASE_URL;
const productionEnabled = env.K6_ENABLE_PROD_LOAD === 'true';
if (!isAllowedOrigin(baseUrl, productionEnabled)) throw Error('K6_BASE_URL_INVALID');
const paymentOnly = mode === 'payment-create';
const writes = mode !== 'get-only' && !paymentOnly;
if ((writes || paymentOnly) && env.K6_ENABLE_PROD_WRITES !== 'true') throw Error('K6_ENABLE_PROD_WRITES_REQUIRED');

const fullFlow = mode === 'full-flow';
const completionTarget = env.K6_FULL_FLOW_COMPLETION_TARGET || 'ticket';
if (!['ticket', 'payment-start'].includes(completionTarget)) throw Error('K6_COMPLETION_TARGET_INVALID');
const purchaseMode = writes ? (env.K6_PURCHASE_MODE || 'SEAT_MAP') : 'SEAT_MAP';
if (!['SEAT_MAP', 'QUANTITY'].includes(purchaseMode)) throw Error('K6_PURCHASE_MODE_INVALID');
const runId = env.K6_RUN_ID || 'local';
const mockUrl = env.K6_VNPAY_MOCK_URL;
if (fullFlow && !/^http:\/\/127\.0\.0\.1:[1-9][0-9]{0,4}\/checkout$/.test(mockUrl || '')) {
  throw Error('K6_VNPAY_MOCK_URL_INVALID');
}

const steadySeconds = integer('K6_STEADY_SECONDS', 30, 1, (paymentOnly || writes) ? 300 : 120);
const readRate = integer('K6_READ_RATE', 0, (writes || paymentOnly) ? 0 : 1, 5000);
const bookingRate = writes ? integer('K6_BOOKING_RATE', 0, 1, 500) : 0;
const timeoutSeconds = integer('K6_REQUEST_TIMEOUT_SECONDS', 10, 1, 10);
const journeySeconds = fullFlow ? integer('K6_JOURNEY_TIMEOUT_SECONDS', 60, 5, 120) : timeoutSeconds;
const pollSeconds = fullFlow ? integer('K6_PAYMENT_POLL_INTERVAL_SECONDS', 2, 1, 30) : 0;
const paymentRate = paymentOnly ? integer('K6_PAYMENT_RATE', 100, 1, 1000) : 0;
const paymentTimeout = paymentOnly ? integer('K6_PAYMENT_REQUEST_TIMEOUT_SECONDS', 30, 1, 30) : 0;
const schedule = paymentOnly ? paymentSchedule(paymentRate, steadySeconds) : writes ? bookingSchedule(bookingRate, steadySeconds) : null;
const minSessionMs = ((schedule?.durationSeconds ?? GET_ONLY_RAMP_SECONDS + 20 + GET_ONLY_RAMP_DOWN_SECONDS)
  + (fullFlow ? 120 : 0) + journeySeconds) * 1000;
const loadFixture = () => {
  try { return JSON.parse(open(env.K6_FIXTURE_FILE)); }
  catch { throw Error('K6_FIXTURE_FILE_INVALID'); }
};
const readInputs = readRate > 0 ? new SharedArray('read inputs', () => [
  validateReadOnlyInputs(loadFixture(), { allowedOrigin: baseUrl, now: Date.now(), minSessionMs, enableProductionRead: productionEnabled }),
]) : null;
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const seats = writes && purchaseMode === 'SEAT_MAP' ? new SharedArray('booking seats', () => {
  const fixture = loadFixture();
  const list = fixture?.seats;
  if (fixture?.origin !== baseUrl || !Array.isArray(list) || list.length < bookingSeatBudget(bookingRate, steadySeconds)) {
    throw Error('K6_BOOKING_FIXTURE_OR_SEAT_BUDGET_INVALID');
  }
  const seatIds = new Set();
  for (const seat of list) {
    if (![seat?.eventId, seat?.sectorId, seat?.ticketTypeId, seat?.seatId].every(id => uuid.test(id))
      || (fullFlow && (typeof seat.seatLabel !== 'string' || !seat.seatLabel.trim()))
      || seatIds.has(seat.seatId.toLowerCase())) throw Error('K6_BOOKING_SEAT_INVALID');
    seatIds.add(seat.seatId.toLowerCase());
  }
  return list;
}) : null;
const quantityBooking = writes && purchaseMode === 'QUANTITY' ? new SharedArray('quantity booking', () => {
  const fixture = loadFixture();
  const booking = fixture?.booking;
  if (fixture?.origin !== baseUrl || booking?.mode !== 'QUANTITY'
    || !uuid.test(booking.eventId || '') || !uuid.test(booking.ticketTypeId || '')
    || booking.quantity !== 1 || !/^[1-9][0-9]{0,18}$/.test(booking.unitPrice || '')
    || booking.currency !== 'VND' || !Number.isSafeInteger(booking.requestBudget)
    || booking.requestBudget < bookingSeatBudget(bookingRate, steadySeconds)
    || !Number.isSafeInteger(booking.availableQuantity) || booking.availableQuantity < booking.requestBudget) {
    throw Error('K6_QUANTITY_FIXTURE_OR_BUDGET_INVALID');
  }
  return [booking];
}) : null;
const buyers = writes ? new SharedArray('booking buyers', () => {
  const list = loadFixture()?.buyers;
  if (!Array.isArray(list) || !list.length || list.some(buyer =>
    !/^[A-Za-z0-9._~+/=-]{1,16384}$/.test(buyer?.accessToken || '')
    || !Number.isSafeInteger(buyer?.expiresAt) || buyer.expiresAt - Date.now() <= minSessionMs
    || typeof buyer.email !== 'string' || !/^[^\s@]+@[^\s@]+$/.test(buyer.email))) {
    throw Error('K6_BUYERS_INVALID_OR_EXPIRED');
  }
  return list;
}) : null;

const scenarios = {};
const thresholds = { dropped_iterations: ['count==0'] };
const errorThreshold = [{ threshold: 'rate<=0.01' }];
const paymentFixtureMode = env.K6_PAYMENT_FIXTURE_MODE || 'fresh';
const paymentBuyers = paymentOnly ? new SharedArray('payment buyers', () => loadFixture().buyers) : null;
const paymentOrders = paymentOnly ? new SharedArray('payment orders', () => {
  const fixture = loadFixture();
  const orders = fixture.paymentOrders;
  if (!['fresh', 'replay'].includes(paymentFixtureMode) || fixture.origin !== baseUrl
    || !Array.isArray(orders) || !orders.length || !Array.isArray(fixture.buyers)
    || (paymentFixtureMode === 'fresh' && orders.length < schedule.requestBudget)) {
    throw Error('K6_PAYMENT_FIXTURE_BUDGET_INVALID');
  }
  const orderIds = new Set();
  const validUntil = Date.now() + (schedule.durationSeconds + paymentTimeout + 15) * 1000;
  for (const order of orders) {
    const buyer = fixture.buyers[order.buyerIndex];
    if (!uuid.test(order.orderId || '') || !uuid.test(order.requestKey || '')
      || orderIds.has(order.orderId) || !Number.isInteger(order.buyerIndex)
      || !buyer || !/^[A-Za-z0-9._~+/=-]{1,16384}$/.test(buyer.accessToken || '')
      || buyer.expiresAt <= validUntil || Date.parse(order.expiresAt) <= validUntil
      || !Number.isFinite(Date.parse(order.expiresAt)) || !/^[1-9][0-9]*$/.test(order.amount || '')) {
      throw Error('K6_PAYMENT_ORDER_OR_TOKEN_INVALID');
    }
    orderIds.add(order.orderId);
  }
  return orders;
}) : null;
if (paymentOnly) {
  const vus = integer('K6_PAYMENT_PREALLOCATED_VUS', 100, 1, 2000);
  const maxVUs = integer('K6_PAYMENT_MAX_VUS', vus, vus, 2000);
  scenarios.payment = { executor: 'ramping-arrival-rate', exec: 'createPayment', startRate: 0,
    timeUnit: '1s', preAllocatedVUs: vus, maxVUs, gracefulStop: '35s', stages: schedule.stages };
  thresholds['payment_errors{phase:steady}'] = errorThreshold;
}
if (readInputs) {
  scenarios.read = arrivalScenario('readRequest', readRate, 100, steadySeconds, integer('K6_READ_PREALLOCATED_VUS', 0, 1, 10000), timeoutSeconds, !writes);
  thresholds.read_errors = errorThreshold;
}
if (writes) {
  const bookingPreallocatedVUs = integer('K6_BOOKING_PREALLOCATED_VUS', 0, 1, 10000);
  const bookingMaxVUs = integer('K6_BOOKING_MAX_VUS', bookingPreallocatedVUs, bookingPreallocatedVUs, 10000);
  scenarios.booking = arrivalScenario('bookSeat', bookingRate, 5, steadySeconds,
    bookingPreallocatedVUs, journeySeconds, false, bookingMaxVUs);
  thresholds['booking_errors{phase:steady}'] = errorThreshold;
}
export const options = {
  scenarios, thresholds, discardResponseBodies: true, throw: true, setupTimeout: '90s',
  systemTags: ['status', 'method', 'name', 'scenario', 'error_code', 'expected_response'],
  summaryTrendStats: ['avg', 'p(95)', 'p(99)', 'count'],
};

const readSent = new Counter('read_sent');
const readOK = new Counter('read_ok');
const readErrors = new Rate('read_errors');
const bookingErrors = new Rate('booking_errors');
const bookingStarts = new Counter('booking_started');
const held = new Counter('booking_accepted');
const completed = new Counter('transactions_completed');
const paymentLinks = new Counter('payment_links_completed');
const journeyLatency = new Trend('journey_latency', true);
const stageLatency = new Trend('full_flow_stage_latency', true);
const stageErrors = new Counter('full_flow_stage_errors');
const paymentPollOutcomes = new Counter('payment_poll_outcomes');
const paymentErrors = new Rate('payment_errors');
const paymentStarted = new Counter('payment_started');
const paymentCompleted = new Counter('payment_completed');
const paymentSucceeded = new Counter('payment_succeeded');
const paymentTimeouts = new Counter('payment_timeouts');
let readInput;

export function setup() {
  const effective = exec.test.options;
  const tags = effective.systemTags;
  if (effective.httpDebug || effective.throw !== true || !tags?.includes('name') || tags.includes('url')) {
    exec.test.abort('K6_UNSAFE_HTTP_LOG_OPTIONS');
  }
  if (fullFlow) {
    const buyer = buyers[0];
    const probeId = '00000000-0000-4000-8000-000000000000';
    const paths = ['/api/v1/orders/' + probeId, '/api/v1/orders/' + probeId + '/payment'];
    if (completionTarget === 'ticket') paths.push('/api/v1/orders/' + probeId + '/tickets');
    let ready = false;
    const preflightDeadline = Date.now() + 60000;
    while (Date.now() < preflightDeadline) {
      let responses;
      try {
        responses = http.batch(paths.map(path => ({ method: 'GET', url: baseUrl + path,
          params: { headers: { Authorization: 'Bearer ' + buyer.accessToken }, timeout: '2s',
            responseCallback: http.expectedStatuses(200, 404),
            tags: { name: 'GET purchase route preflight', phase: 'preflight' } } })));
      } catch {
        sleep(1);
        continue;
      }
      if (responses.every(response => [200, 404].includes(response.status))) { ready = true; break; }
      if (responses.some(response => [401, 403].includes(response.status))) exec.test.abort('K6_BUYER_AUTH_FAILED');
      sleep(1);
    }
    if (!ready) exec.test.abort('K6_PURCHASE_ROUTES_NOT_READY');
    if (buyers.some(buyer => buyer.expiresAt <= Date.now() + minSessionMs)) exec.test.abort('K6_BUYER_SESSION_EXPIRED_DURING_PREFLIGHT');
  }
}

function request(method, url, body, params) {
  try { return http.request(method, url, body, params); }
  catch { return { status: 0, body: null }; }
}

function responseBody(response) {
  try { return JSON.parse(response.body); }
  catch { return null; }
}

function currentPhase() {
  return phaseAt(Date.now() - exec.scenario.startTime, steadySeconds,
    (writes || paymentOnly) ? 0 : GET_ONLY_RAMP_SECONDS, (writes || paymentOnly) ? 0 : GET_ONLY_RAMP_DOWN_SECONDS, schedule?.phases);
}

export function readRequest() {
  readInput ??= readInputs[0];
  let read;
  try {
    read = buildReadOnlyRequest({ input: readInput, index: exec.scenario.iterationInTest, now: Date.now(), timeoutSeconds });
  } catch {
    exec.test.abort('K6_READ_FIXTURE_INVALID_OR_EXPIRED');
    return;
  }
  const { url, params, ...contract } = read;
  const tags = { ...params.tags, phase: currentPhase() };
  readSent.add(1, tags);
  const response = request('GET', url, null, { ...params, tags });
  const outcome = readOnlyOutcome({ request: contract, status: response.status, body: response.body });
  const success = outcome.kind === 'success';
  readOK.add(success ? 1 : 0, tags);
  readErrors.add(!success, tags);
  if (outcome.kind === 'auth') exec.test.abort('K6_BUYER_AUTH_FAILED');
}

function journal(event) {
  console.log('K6_JOURNAL ' + JSON.stringify({ runId, ...event }));
}

function appRequest(method, path, name, buyer, phase, body, deadline, context, stage) {
  const remaining = deadline - Date.now();
  if (remaining <= 0) return { status: 0, body: null };
  const started = Date.now();
  const response = request(method, baseUrl + path, body === undefined ? null : JSON.stringify(body), {
    headers: {
      Authorization: 'Bearer ' + buyer.accessToken,
      ...(context?.correlationId ? { 'X-Correlation-ID': context.correlationId } : {}),
      ...(body === undefined ? {} : {
        'Content-Type': 'application/json',
        'Idempotency-Key': path === '/api/v1/orders' ? context.orderRequestKey : context.paymentRequestKey,
      }),
    },
    timeout: Math.min(timeoutSeconds * 1000, remaining) + 'ms',
    redirects: 0,
    responseType: 'text',
    tags: { name, phase, ...(stage ? { stage } : {}) },
  });
  if (stage) stageLatency.add(Date.now() - started, { phase, stage });
  return response;
}

function completeOrder(orderId, intent, buyer, phase, deadline) {
  const context = intent.context;
  const paymentResponse = appRequest('POST', '/api/v1/payments', 'POST payments', buyer, phase,
    { orderId }, deadline, context, 'payment_create');
  const payment = responseBody(paymentResponse)?.data;
  if (paymentResponse.status !== 200 || payment?.orderId !== orderId
    || (intent.amount != null && payment?.amount !== intent.amount) || !uuid.test(payment?.attemptId)
    || typeof payment.amount !== 'string' || !/^[1-9][0-9]{0,18}$/.test(payment.amount)
    || typeof payment.paymentUrl !== 'string' || !payment.paymentUrl.startsWith(mockUrl + '?')
    || payment.paymentUrl.includes('#')) return { success: false, stage: 'payment_create',
      code: paymentResponse.error_code === 1050 || paymentResponse.status === 504 ? 'PAYMENT_TIMEOUT' : `HTTP_${paymentResponse.status || 0}` };

  const remaining = deadline - Date.now();
  if (remaining <= 0) return { success: false, stage: 'vnpay_mock', code: 'JOURNEY_DEADLINE' };
  const checkoutStarted = Date.now();
  const checkout = request('GET', payment.paymentUrl, null, {
    timeout: Math.min(timeoutSeconds * 1000, remaining) + 'ms', redirects: 0,
    tags: { name: 'GET VNPay mock checkout', phase, stage: 'vnpay_mock' },
  });
  stageLatency.add(Date.now() - checkoutStarted, { phase, stage: 'vnpay_mock' });
  if (checkout.status !== 202) return { success: false, stage: 'vnpay_mock', code: `HTTP_${checkout.status || 0}` };
  if (completionTarget === 'payment-start') return { success: true, stage: 'payment_started', attemptId: payment.attemptId };

  const orderPath = '/api/v1/orders/' + orderId;
  let paymentPollCount = 0;
  while (Date.now() < deadline) {
    const status = appRequest('GET', orderPath + '/payment', 'GET purchase payment', buyer, phase,
      undefined, deadline, context, 'payment_poll');
    const paymentView = status.status === 200 ? responseBody(status)?.data : null;
    paymentPollCount++;
    paymentPollOutcomes.add(1, {
      phase,
      outcome: status.status !== 200 ? 'http_error' : paymentView?.acceptedChargeId ? 'charge_seen' : 'pending',
      status: String(status.status),
    });
    if (status.status === 401 || status.status === 403
      || paymentView?.latestAttempt?.attemptState === 'FAILED') {
      return { success: false, stage: 'payment_poll', code: `HTTP_${status.status || 0}` };
    }

    if (paymentView?.acceptedChargeId) {
      const orderResponse = appRequest('GET', orderPath, 'GET purchase order', buyer, phase,
        undefined, deadline, context, 'order_read');
      const ticketResponse = appRequest('GET', orderPath + '/tickets', 'GET purchase tickets', buyer, phase,
        undefined, deadline, context, 'ticket_read');
      if ([orderResponse.status, ticketResponse.status].some(code => code === 401 || code === 403)) {
        return { success: false, stage: orderResponse.status === 401 || orderResponse.status === 403 ? 'order_read' : 'ticket_read', code: 'AUTH_FAILED' };
      }
      const outcome = validateFullFlowEvidence({
        intent: { ...intent, orderId, attemptId: payment.attemptId },
        order: orderResponse.status === 200 ? responseBody(orderResponse) : null,
        payment: paymentView,
        tickets: ticketResponse.status === 200 ? responseBody(ticketResponse) : null,
        expectedTicketCount: 1,
      });
      if (outcome.kind === 'success') return { success: true, ticketIds: outcome.ticketIds };
      if (outcome.kind !== 'ambiguous') return { success: false, stage: 'ticket_read', code: outcome.code };
    }
    const pollDelaySeconds = Math.min(pollSeconds * (1.5 ** (paymentPollCount - 1)), 5);
    const jitteredPollDelay = pollDelaySeconds * (0.8 + Math.random() * 0.4);
    sleep(Math.min(jitteredPollDelay, Math.max(0, (deadline - Date.now()) / 1000)));
  }
  return { success: false, stage: 'payment_poll', code: 'JOURNEY_DEADLINE' };
}

export function bookSeat() {
  const index = exec.scenario.iterationInTest;
  const fixture = purchaseMode === 'QUANTITY' ? quantityBooking[0] : seats[index];
  const buyer = buyers[index % buyers.length];
  if (!fixture || !buyer || buyer.expiresAt <= Date.now()) {
    exec.test.abort('K6_BOOKING_FIXTURE_EXHAUSTED_OR_EXPIRED');
    return;
  }
  const started = Date.now();
  const phase = currentPhase();
  const tags = { phase };
  const deadline = started + journeySeconds * 1000;
  const context = {
    journeyId: crypto.randomUUID(), correlationId: crypto.randomUUID(),
    orderRequestKey: crypto.randomUUID(), paymentRequestKey: crypto.randomUUID(), cohort: phase,
  };
  bookingStarts.add(1, tags);
  if (fullFlow) journal({ event: 'start', journeyId: context.journeyId, correlationId: context.correlationId,
    orderRequestKey: context.orderRequestKey, paymentRequestKey: context.paymentRequestKey,
    cohort: phase, scenarioStartTime: exec.scenario.startTime, time: started });
  const intent = purchaseMode === 'QUANTITY'
    ? { ...fixture, amount: fixture.unitPrice }
    : { ...fixture, mode: 'SEAT_MAP', quantity: 1, amount: fixture.unitPrice || undefined };
  const body = purchaseMode === 'QUANTITY'
    ? { eventId: intent.eventId, customerEmail: buyer.email,
      selection: { mode: 'QUANTITY', items: [{ ticketTypeId: intent.ticketTypeId, quantity: intent.quantity }] } }
    : { eventId: intent.eventId, customerEmail: buyer.email,
      selection: { mode: 'SEAT_MAP', kind: 'SEATED', sectorId: intent.sectorId, seatIds: [intent.seatId] } };
  intent.context = context;
  const response = appRequest('POST', '/api/v1/orders', 'POST orders', buyer, phase, body, deadline,
    context, 'order_create');
  const orderBody = responseBody(response);
  const order = classifyBooking(response.status, orderBody, intent);
  const orderId = uuid.test(orderBody?.orderId || '') ? orderBody.orderId : null;
  if (fullFlow && orderId) journal({ event: 'order', journeyId: context.journeyId,
    orderRequestKey: context.orderRequestKey, orderId, time: Date.now() });
  const accepted = order.kind === 'success';
  held.add(accepted ? 1 : 0, tags);
  const result = !accepted ? { success: false, stage: 'order_create', code: order.code }
    : fullFlow ? completeOrder(order.orderId, intent, buyer, phase, deadline) : { success: true };
  const success = accepted && result.success;
  if (fullFlow && !success) stageErrors.add(1, { phase, stage: result.stage, reason: result.code || 'UNKNOWN' });
  bookingErrors.add(!success, tags);
  if (fullFlow) {
    journeyLatency.add(Date.now() - started, tags);
    if (completionTarget === 'payment-start') paymentLinks.add(success ? 1 : 0, { phase, finished_phase: currentPhase() });
    else completed.add(success ? 1 : 0, { phase, finished_phase: currentPhase() });
    journal({ event: 'finish', journeyId: context.journeyId, orderRequestKey: context.orderRequestKey,
      orderId: orderId || order.orderId || null, cohort: phase, time: Date.now(),
      durationMs: Date.now() - started, outcome: success ? 'success' : 'failure',
      stage: success ? result.stage || 'complete' : result.stage, code: success ? null : result.code,
      completionTarget, attemptId: result.attemptId || null,
      ticketIds: success ? result.ticketIds : undefined });
  }
  if (order.kind === 'auth') exec.test.abort('K6_BUYER_AUTH_FAILED');
}

export function createPayment() {
  const index = exec.scenario.iterationInTest;
  const order = paymentOrders[paymentFixtureMode === 'replay' ? index % paymentOrders.length : index];
  if (!order) { exec.test.abort('K6_PAYMENT_FIXTURE_EXHAUSTED'); return; }
  const buyer = paymentBuyers[order.buyerIndex];
  const phase = currentPhase();
  const tags = { phase, workload: paymentFixtureMode };
  const started = Date.now();
  paymentStarted.add(1, tags);
  journal({ event: 'payment_start', iteration: index, orderId: order.orderId,
    cohort: phase, time: started, scenarioStartTime: exec.scenario.startTime });
  const response = request('POST', baseUrl + '/api/v1/payments', JSON.stringify({ orderId: order.orderId }), {
    headers: { Authorization: 'Bearer ' + buyer.accessToken, 'Content-Type': 'application/json',
      'Idempotency-Key': order.requestKey },
    timeout: paymentTimeout + 's', responseType: 'text',
    tags: { ...tags, name: 'POST payments', stage: 'payment_create' },
  });
  const body = responseBody(response)?.data;
  const success = response.status === 200 && body?.orderId === order.orderId
    && uuid.test(body?.attemptId || '') && body.amount === order.amount;
  paymentErrors.add(!success, tags);
  paymentCompleted.add(1, { ...tags, finished_phase: currentPhase() });
  paymentSucceeded.add(success ? 1 : 0, tags);
  paymentTimeouts.add(response.error_code === 1050 ? 1 : 0, tags);
  stageLatency.add(Date.now() - started, { ...tags, stage: 'payment_create' });
  journal({ event: 'payment_finish', iteration: index, orderId: order.orderId, attemptId: body?.attemptId || null,
    cohort: phase, time: Date.now(), durationMs: Date.now() - started,
    outcome: success ? 'success' : 'failure', status: response.status,
    errorCode: response.error_code || null });
}
