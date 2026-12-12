import { readFile, writeFile, stat, appendFile } from 'node:fs/promises';
import { parseEnv } from 'node:util';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { randomUUID } from 'node:crypto';
import { paymentSchedule, bookingSchedule, bookingSeatBudget } from './shared/model.js';

const root = fileURLToPath(new URL('../../', import.meta.url));
const [sessionsPath, fixturePath, envPath = resolve(root, '.env')] = process.argv.slice(2);
if (!sessionsPath || !fixturePath || process.argv.length < 4 || process.argv.length > 5) {
  throw Error('Usage: node tests/load/prepare-purchase-fixture.mjs <buyer-sessions.json> <fixture.json> [env-file]');
}

const config = parseEnv(await readFile(envPath, 'utf8'));
const origin = new URL(config.K6_BASE_URL || '').origin;
const bookingOrigin = new URL(config.K6_FIXTURE_BASE_URL || origin).origin;
const paymentOnly = config.K6_WORKLOAD_MODE === 'payment-create';
const paymentFixtureMode = config.K6_PAYMENT_FIXTURE_MODE || 'fresh';
const eventId = config.K6_EVENT_ID || '';
const purchaseMode = config.K6_PURCHASE_MODE || 'SEAT_MAP';
const rate = Number(paymentOnly ? config.K6_PAYMENT_RATE : config.K6_BOOKING_RATE);
const steadySeconds = Number(config.K6_STEADY_SECONDS || 30);
if (!origin || !eventId || !['QUANTITY', 'SEAT_MAP'].includes(purchaseMode)
  || !Number.isSafeInteger(rate) || rate < 1 || !Number.isSafeInteger(steadySeconds)) {
  throw Error('K6_LOCAL_PURCHASE_SETTINGS_INVALID');
}

if (paymentOnly && (!['fresh', 'replay'].includes(paymentFixtureMode) || purchaseMode !== 'QUANTITY'))
  throw Error('Payment fixture preparation requires QUANTITY and fresh/replay mode');
const schedule = paymentOnly ? paymentSchedule(rate, steadySeconds) : bookingSchedule(rate, steadySeconds);
const requestBudget = paymentOnly ? schedule.requestBudget : bookingSeatBudget(rate, steadySeconds);
const warmupOrders = paymentOnly ? 0 : 50;
const requiredOrders = paymentOnly && paymentFixtureMode === 'replay' ? Math.min(requestBudget, 100) : requestBudget + warmupOrders;
const buyerPath = resolve(sessionsPath);
const outputPath = resolve(fixturePath);
if (await stat(outputPath).catch(() => null)) throw Error('Fixture output already exists; choose a new path');
if (paymentOnly && (config.K6_ENABLE_PROD_WRITES !== 'true'
  || ![origin, bookingOrigin].every(value => new URL(value).hostname === '127.0.0.1'))) {
  throw Error('Payment fixture seeding requires explicit writes and local targets');
}
const { buyers } = JSON.parse(await readFile(buyerPath, 'utf8'));
if (!Array.isArray(buyers)) throw Error('BUYER_SESSIONS_INVALID');

function parseClaims(token) {
  try { return JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString('utf8')); }
  catch { return null; }
}

async function fetchJson(path, { token, method = 'GET', body, requestKey } = {}) {
  const response = await fetch(bookingOrigin + path, {
    method,
    headers: {
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...(body ? { 'Content-Type': 'application/json' } : {}),
      ...(requestKey ? { 'Idempotency-Key': requestKey } : {}),
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
    redirect: 'error',
    signal: AbortSignal.timeout(20000),
  });
  if (!response.ok) throw Error(`Local API preflight failed with HTTP ${response.status}`);
  return response.json();
}

async function organizerToken() {
  const issuer = new URL(config.K6_OIDC_ISSUER || '');
  const realmPath = issuer.pathname.includes('/realms/')
    ? issuer.pathname.replace(/\/$/, '')
    : `${issuer.pathname.replace(/\/$/, '')}/realms/flash-ticket`;
  const response = await fetch(`${issuer.origin}${realmPath}/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'password',
      client_id: config.K6_OIDC_CLIENT_ID || '',
      username: config.K6_ORGANIZER_USERNAME || '',
      password: config.K6_ORGANIZER_PASSWORD || '',
    }),
    signal: AbortSignal.timeout(20000),
  });
  if (!response.ok) throw Error('Local organizer authentication failed');
  return (await response.json()).access_token;
}

const eventPath = `/api/v1/events/${eventId}`;
const [publicEvent, availability, owner] = await Promise.all([
  fetchJson(eventPath),
  fetchJson(`${eventPath}/availability`),
  fetchJson(`/api/v1/organizer/events/${eventId}`, { token: await organizerToken() }),
]);
if (publicEvent.eventId !== eventId || availability.eventId !== eventId
  || owner.eventId !== eventId || owner.status !== 'PUBLISHED' || publicEvent.status === 'DRAFT'
  || !publicEvent.title?.startsWith('[Test]') || publicEvent.mode !== purchaseMode
  || owner.mode !== purchaseMode) {
  throw Error('Local purchase event is not the requested published [Test] event');
}

const saleEnd = Date.parse(owner.saleEndsAt);
const requiredUntil = Date.now() + (schedule.durationSeconds + 120 + 60) * 1000;
const purchaseLimit = owner.purchaseLimit;
if (!Number.isSafeInteger(purchaseLimit) || purchaseLimit < 1
  || Date.parse(owner.saleStartsAt) > Date.now() || !Number.isFinite(saleEnd) || saleEnd < requiredUntil) {
  throw Error('Local event sale window or purchase limit is insufficient for the run');
}
const requiredBuyers = Math.ceil(requiredOrders / purchaseLimit);
const selectedBuyers = buyers.slice(0, requiredBuyers);
const subjects = new Set();
for (const buyer of selectedBuyers) {
  const claim = parseClaims(buyer?.accessToken || '');
  if (!claim?.sub || subjects.has(claim.sub) || !claim.preferred_username?.startsWith('k6-')
    || !buyer.email?.endsWith('@example.invalid') || !Number.isSafeInteger(buyer.expiresAt)
    || buyer.expiresAt <= requiredUntil) {
    throw Error('Buyer sessions must be fresh, distinct k6 test buyers valid through run and drain');
  }
  subjects.add(claim.sub);
}
if (selectedBuyers.length < requiredBuyers) {
  throw Error(`Need ${requiredBuyers} test buyer sessions; received ${buyers.length}`);
}

let fixture;
let manifest;
if (purchaseMode === 'QUANTITY') {
  const [ticketType] = publicEvent.ticketTypes || [];
  const [availableType] = availability.ticketTypes || [];
  const configuredQuantity = Number(ticketType?.configuredQuantity);
  const availableQuantity = Number(availableType?.available);
  if (publicEvent.ticketTypes?.length !== 1 || ticketType.ticketTypeId !== availableType?.ticketTypeId
    || ticketType.currency !== 'VND' || !/^[1-9][0-9]{0,18}$/.test(ticketType.unitPrice || '')
    || !Number.isSafeInteger(configuredQuantity) || !Number.isSafeInteger(availableQuantity)
    || configuredQuantity < requiredOrders || availableQuantity < requiredOrders) {
    throw Error(`Quantity inventory must have at least ${requiredOrders} tickets for this isolated run`);
  }
  fixture = {
    origin,
    booking: {
      mode: 'QUANTITY', eventId, ticketTypeId: ticketType.ticketTypeId,
      quantity: 1, unitPrice: ticketType.unitPrice, currency: ticketType.currency,
      requestBudget, availableQuantity, purchaseLimit,
    },
    buyers: selectedBuyers,
  };
  manifest = {
    origin, eventId, mode: purchaseMode, ticketTypeId: ticketType.ticketTypeId,
    unitPrice: ticketType.unitPrice, currency: ticketType.currency,
    configuredQuantity, availableQuantity, purchaseLimit, requestBudget,
    warmupOrders, requiredOrders, requiredBuyers, schedule,
  };
} else {
  const availableIds = new Set((availability.seats || [])
    .filter(seat => seat.state === 'AVAILABLE').map(seat => seat.seatId));
  const seats = (publicEvent.seatMap?.sectors || []).flatMap(sector => sector.seats
    .filter(seat => availableIds.has(seat.seatId) && !seat.isHidden && seat.ticketTypeId && seat.seatLabel)
    .map(({ seatId, seatLabel, ticketTypeId }) => ({
      eventId, sectorId: sector.sectorId, seatId, seatLabel, ticketTypeId,
      unitPrice: publicEvent.ticketTypes.find(type => type.ticketTypeId === ticketTypeId)?.unitPrice,
    })));
  if (new Set(seats.map(seat => seat.seatId)).size !== seats.length || seats.length < requiredOrders) {
    throw Error(`Need ${requiredOrders} unique available seats; found ${seats.length}`);
  }
  fixture = { origin, seats: seats.slice(0, requestBudget), buyers: selectedBuyers };
  manifest = { origin, eventId, mode: purchaseMode, purchaseLimit, requestBudget, warmupOrders, requiredOrders, requiredBuyers, schedule };
}

if (paymentOnly) {
  const paymentOrders = [];
  const seedJournal = `${outputPath}.orders.jsonl`;
  await writeFile(seedJournal, '', { flag: 'wx', mode: 0o600 });
  for (let index = 0; index < requiredOrders; index++) {
    const buyerIndex = index % selectedBuyers.length;
    const buyer = selectedBuyers[buyerIndex];
    const created = await fetchJson('/api/v1/orders', { token: buyer.accessToken,
      method: 'POST', requestKey: randomUUID(), body: {
        eventId, customerEmail: buyer.email,
        selection: { mode: 'QUANTITY', items: [{ ticketTypeId: fixture.booking.ticketTypeId, quantity: 1 }] },
      } });
    const order = created.data || created;
    if (!order.orderId || !Number.isFinite(Date.parse(order.expiresAt))) throw Error('PAYMENT_SEED_ORDER_INVALID');
    const seeded = { orderId: order.orderId, buyerIndex, requestKey: randomUUID(),
      expiresAt: order.expiresAt, amount: fixture.booking.unitPrice };
    paymentOrders.push(seeded);
    // Giữ tham chiếu nếu seed dở dang; không tự xóa order đã tạo.
    await appendFile(seedJournal, JSON.stringify(seeded) + '\n');
    if ((index + 1) % 100 === 0) console.log(`Seeded ${index + 1}/${requiredOrders} orders`);
  }
  const validUntil = Date.now() + (schedule.durationSeconds + 45) * 1000;
  if (paymentOrders.some(order => Date.parse(order.expiresAt) <= validUntil)
    || selectedBuyers.some(buyer => buyer.expiresAt <= validUntil)) {
    throw Error('Seeded orders or sessions expire too early; shorten the run or prepare faster');
  }
  fixture = { origin, buyers: selectedBuyers, paymentOrders };
  manifest = { ...manifest, workload: paymentFixtureMode, seededOrders: paymentOrders.length };
}

await writeFile(outputPath, JSON.stringify(fixture), { flag: 'wx', mode: 0o600 });
await writeFile(`${outputPath}.manifest.json`, JSON.stringify(manifest, null, 2), { flag: 'wx', mode: 0o600 });
console.log(`Fixture ready: ${purchaseMode}, ${requiredOrders} orders budget, ${requiredBuyers} test buyers`);
