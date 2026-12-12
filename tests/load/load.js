import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { SharedArray } from 'k6/data';
import { Counter, Rate, Trend } from 'k6/metrics';
import { buildReadOnlyRequest, readOnlyOutcome, validateReadOnlyInputs, isAllowedOrigin } from './shared/get-only.js';
import { arrivalScenario, bookingSeatBudget, GET_ONLY_RAMP_DOWN_SECONDS, GET_ONLY_RAMP_SECONDS, phaseAt } from './shared/model.js';
import { classifyBooking, validateFullFlowEvidence } from './shared/contracts.js';

const env = __ENV;
const mode = env.K6_WORKLOAD_MODE || 'get-only';
if (!['get-only', 'booking-hold', 'full-flow'].includes(mode)) throw Error('K6_WORKLOAD_MODE_INVALID');

function integer(name, fallback, min, max) {
  const value = Number(env[name] || fallback);
  if (!Number.isSafeInteger(value) || value < min || value > max) throw Error(name + '_INVALID');
  return value;
}

const baseUrl = env.K6_BASE_URL;
const productionEnabled = env.K6_ENABLE_PROD_LOAD === 'true';
if (!isAllowedOrigin(baseUrl, productionEnabled)) throw Error('K6_BASE_URL_INVALID');
const writes = mode !== 'get-only';
if (writes && env.K6_ENABLE_PROD_WRITES !== 'true') throw Error('K6_ENABLE_PROD_WRITES_REQUIRED');

const fullFlow = mode === 'full-flow';
const mockUrl = env.K6_VNPAY_MOCK_URL;
if (fullFlow && !/^http:\/\/127\.0\.0\.1:[1-9][0-9]{0,4}\/checkout$/.test(mockUrl || '')) {
  throw Error('K6_VNPAY_MOCK_URL_INVALID');
}

const steadySeconds = integer('K6_STEADY_SECONDS', 30, 1, 300);
const readRate = integer('K6_READ_RATE', 0, writes ? 0 : 1, 5000);
const bookingRate = writes ? integer('K6_BOOKING_RATE', 0, 1, 500) : 0;
const timeoutSeconds = integer('K6_REQUEST_TIMEOUT_SECONDS', 10, 1, 10);
const journeySeconds = fullFlow ? integer('K6_JOURNEY_TIMEOUT_SECONDS', 60, 5, 120) : timeoutSeconds;
const pollSeconds = fullFlow ? integer('K6_PAYMENT_POLL_INTERVAL_SECONDS', 2, 1, 30) : 0;
const rampSeconds = writes ? 60 : GET_ONLY_RAMP_SECONDS;
const rampDownSeconds = writes ? 30 : GET_ONLY_RAMP_DOWN_SECONDS;
const minSessionMs = (20 + rampSeconds + steadySeconds + rampDownSeconds + journeySeconds) * 1000;
const loadFixture = () => {
  try { return JSON.parse(open(env.K6_FIXTURE_FILE)); }
  catch { throw Error('K6_FIXTURE_FILE_INVALID'); }
};
const readInputs = readRate > 0 ? new SharedArray('read inputs', () => [
  validateReadOnlyInputs(loadFixture(), { allowedOrigin: baseUrl, now: Date.now(), minSessionMs, enableProductionRead: productionEnabled }),
]) : null;
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const seats = writes ? new SharedArray('booking seats', () => {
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
const errorThreshold = [{ threshold: 'rate<=0.01', abortOnFail: true, delayAbortEval: '10s' }];
if (readInputs) {
  scenarios.read = arrivalScenario('readRequest', readRate, 100, steadySeconds, integer('K6_READ_PREALLOCATED_VUS', 0, 1, 10000), timeoutSeconds, !writes, integer('K6_READ_MAX_VUS', integer('K6_READ_PREALLOCATED_VUS', 0, 1, 10000), 1, 20000));
  thresholds.read_errors = errorThreshold;
}
if (writes) {
  scenarios.booking = arrivalScenario('bookSeat', bookingRate, 5, steadySeconds, integer('K6_BOOKING_PREALLOCATED_VUS', 0, 1, 10000), journeySeconds, false, integer('K6_BOOKING_MAX_VUS', integer('K6_BOOKING_PREALLOCATED_VUS', 0, 1, 10000), 1, 20000));
  thresholds.booking_errors = errorThreshold;
  if (fullFlow) {
    thresholds.payment_errors = errorThreshold;
    thresholds.full_flow_errors = ['rate<=0.01'];
  }
}
for (const scenario of Object.values(scenarios)) {
  if (scenario.maxVUs < scenario.preAllocatedVUs) throw Error('K6_MAX_VUS_BELOW_PREALLOCATED');
}

export const options = {
  scenarios, thresholds, discardResponseBodies: true, throw: true,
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
const flowErrors = new Rate('full_flow_errors');
const purchaseApiLatency = new Trend('purchase_api_latency', true);
const paymentErrors = new Rate('payment_errors');
const journeyLatency = new Trend('journey_latency', true);
let readInput;

export function setup() {
  const effective = exec.test.options;
  const tags = effective.systemTags;
  if (effective.httpDebug || effective.throw !== true || !tags?.includes('name') || tags.includes('url')) {
    exec.test.abort('K6_UNSAFE_HTTP_LOG_OPTIONS');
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
  return phaseAt(Date.now() - exec.scenario.startTime, steadySeconds, rampSeconds, rampDownSeconds);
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

function appRequest(method, path, name, buyer, phase, body, deadline) {
  const remaining = deadline - Date.now();
  if (remaining <= 0) return { status: 0, body: null };
  return request(method, baseUrl + path, body === undefined ? null : JSON.stringify(body), {
    headers: {
      Authorization: 'Bearer ' + buyer.accessToken,
      ...(body === undefined ? {} : { 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() }),
    },
    timeout: Math.min(timeoutSeconds * 1000, remaining) + 'ms',
    redirects: 0,
    responseType: 'text',
    tags: { name, phase },
  });
}

function completeOrder(orderId, seat, buyer, phase, deadline, started) {
  const paymentResponse = appRequest('POST', '/api/v1/payments', 'POST payments', buyer, phase, { orderId }, deadline);
  const payment = responseBody(paymentResponse)?.data;
  const paymentValid = paymentResponse.status === 200 && payment?.orderId === orderId && uuid.test(payment?.attemptId)
    && typeof payment.amount === 'string' && /^[1-9][0-9]{0,18}$/.test(payment.amount)
    && typeof payment.paymentUrl === 'string' && payment.paymentUrl.startsWith(mockUrl + '?')
    && !payment.paymentUrl.includes('#');
  paymentErrors.add(!paymentValid, { phase });
  purchaseApiLatency.add(Date.now() - started, { phase, success: String(paymentValid) });
  if (!paymentValid) return false;

  const remaining = deadline - Date.now();
  if (remaining <= 0) return false;
  const checkout = request('GET', payment.paymentUrl, null, {
    timeout: Math.min(timeoutSeconds * 1000, remaining) + 'ms', redirects: 0,
    tags: { name: 'GET VNPay mock checkout', phase },
  });
  if (checkout.status !== 202) return false;

  const orderPath = '/api/v1/orders/' + orderId;
  while (Date.now() < deadline) {
    const status = appRequest('GET', orderPath + '/payment', 'GET purchase payment', buyer, phase, undefined, deadline);
    const paymentView = status.status === 200 ? responseBody(status)?.data : null;
    if (status.status === 401 || status.status === 403
      || paymentView?.latestAttempt?.attemptState === 'FAILED') return false;

    if (paymentView?.acceptedChargeId) {
      const orderResponse = appRequest('GET', orderPath, 'GET purchase order', buyer, phase, undefined, deadline);
      const ticketResponse = appRequest('GET', orderPath + '/tickets', 'GET purchase tickets', buyer, phase, undefined, deadline);
      if ([orderResponse.status, ticketResponse.status].some(code => code === 401 || code === 403)) return false;
      const outcome = validateFullFlowEvidence({
        intent: { ...seat, orderId, attemptId: payment.attemptId, amount: payment.amount },
        order: orderResponse.status === 200 ? responseBody(orderResponse) : null,
        payment: paymentView,
        tickets: ticketResponse.status === 200 ? responseBody(ticketResponse) : null,
        expectedTicketCount: 1,
      });
      if (outcome.kind === 'success') return true;
      if (outcome.kind !== 'ambiguous') return false;
    }
    sleep(Math.min(pollSeconds, Math.max(0, (deadline - Date.now()) / 1000)));
  }
  return false;
}

export function bookSeat() {
  const index = exec.scenario.iterationInTest;
  const seat = seats[index];
  const buyer = buyers[index % buyers.length];
  if (!seat || !buyer || buyer.expiresAt <= Date.now()) {
    exec.test.abort('K6_BOOKING_FIXTURE_EXHAUSTED_OR_EXPIRED');
    return;
  }
  const started = Date.now();
  const phase = currentPhase();
  const tags = { phase };
  const deadline = started + journeySeconds * 1000;
  bookingStarts.add(1, tags);
  const response = appRequest('POST', '/api/v1/orders', 'POST orders', buyer, phase, {
    eventId: seat.eventId, customerEmail: buyer.email,
    selection: { mode: 'SEAT_MAP', kind: 'SEATED', sectorId: seat.sectorId, seatIds: [seat.seatId] },
  }, deadline);
  const order = classifyBooking(response.status, responseBody(response), seat);
  const accepted = order.kind === 'success';
  held.add(accepted ? 1 : 0, tags);
  const success = accepted && (!fullFlow || completeOrder(order.orderId, seat, buyer, phase, deadline, started));
  bookingErrors.add(!accepted, tags);
  if (fullFlow) {
    flowErrors.add(!success, tags);
    journeyLatency.add(Date.now() - started, tags);
    completed.add(success ? 1 : 0, { phase, finished_phase: currentPhase() });
  }
  if (order.kind === 'auth') exec.test.abort('K6_BUYER_AUTH_FAILED');
}
