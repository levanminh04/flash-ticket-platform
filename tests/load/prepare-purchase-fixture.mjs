import { readFile, writeFile } from 'node:fs/promises';
import { parseArgs, parseEnv } from 'node:util';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { validateReadOnlyInputs } from './shared/get-only.js';
import { bookingSeatBudget } from './shared/model.js';

const root = fileURLToPath(new URL('../../', import.meta.url));
const { values, positionals } = parseArgs({
  options: { 'env-file': { type: 'string' }, 'read-fixture': { type: 'string' } },
  allowPositionals: true,
});
const config = values['env-file'] ? parseEnv(await readFile(resolve(root, values['env-file']), 'utf8')) : {};
const origin = config.K6_BASE_URL || 'https://flashticket.sondimid.cloud';
const eventId = config.K6_EVENT_ID || '70fe3b1e-ab30-4e85-b967-5e4ba34e3e7a';
const rate = Number(config.K6_BOOKING_RATE || 100);
const steadySeconds = Number(config.K6_STEADY_SECONDS || 30);
const purchaseLimit = Number(config.K6_PURCHASE_LIMIT || 6);
const journeySeconds = Number(config.K6_JOURNEY_TIMEOUT_SECONDS || 60);
const readRate = Number(config.K6_READ_RATE || 0);
if (!Number.isSafeInteger(rate) || rate < 1 || rate > 500
  || !Number.isSafeInteger(steadySeconds) || steadySeconds < 1 || steadySeconds > 300
  || !Number.isSafeInteger(purchaseLimit) || purchaseLimit < 1
  || !Number.isSafeInteger(journeySeconds) || journeySeconds < 5 || journeySeconds > 120
  || !Number.isSafeInteger(readRate) || readRate < 0 || readRate > 5000) throw Error('K6_FIXTURE_CONFIG_INVALID');
const requiredSeats = bookingSeatBudget(rate, steadySeconds);
const [sessionsPath, fixturePath] = positionals;
if (!sessionsPath || !fixturePath || positionals.length !== 2) {
  throw Error('Usage: node tests/load/prepare-purchase-fixture.mjs <buyer-sessions.json> <fixture.json> [--env-file path] [--read-fixture path]');
}
if (readRate > 0 && !values['read-fixture']) throw Error('K6_MIXED_READ_FIXTURE_REQUIRED');
const minSessionMs = (20 + 60 + steadySeconds + 30 + journeySeconds) * 1000;
let readFixture = {};
if (values['read-fixture']) {
  const input = JSON.parse(await readFile(resolve(root, values['read-fixture']), 'utf8'));
  validateReadOnlyInputs(input, {
    allowedOrigin: origin, now: Date.now(), minSessionMs,
    enableProductionRead: config.K6_ENABLE_PROD_LOAD === 'true',
  });
  readFixture = { events: input.events, paidOrders: input.paidOrders };
}

// Use distinct test buyers with no previous purchases on this event.
const { buyers } = JSON.parse(await readFile(sessionsPath, 'utf8'));
const requiredBuyers = Math.ceil(requiredSeats / purchaseLimit);
if (!Array.isArray(buyers) || buyers.length < requiredBuyers) {
  throw Error(`Need at least ${requiredBuyers} distinct buyer sessions for ${requiredSeats} seats`);
}
const sessions = buyers.slice(0, requiredBuyers);
const subjects = new Set();
const minExpiresAt = Date.now() + minSessionMs;
for (const buyer of sessions) {
  const claim = JSON.parse(Buffer.from(buyer.accessToken.split('.')[1], 'base64url').toString('utf8'));
  if (!claim.sub || subjects.has(claim.sub) || !claim.preferred_username?.startsWith('k6-')
    || !buyer.email?.endsWith('@example.invalid')
    || !Number.isSafeInteger(buyer.expiresAt) || buyer.expiresAt <= minExpiresAt) {
    throw Error('Buyer sessions must be fresh and belong to distinct k6 test buyers');
  }
  subjects.add(claim.sub);
}

async function get(path) {
  const response = await fetch(origin + path, { redirect: 'error', signal: AbortSignal.timeout(20000) });
  if (!response.ok) throw Error(`Event preflight returned HTTP ${response.status}`);
  return response.json();
}

const eventPath = '/api/v1/events/' + eventId;
const [event, availability] = await Promise.all([get(eventPath), get(eventPath + '/availability')]);
if (event.eventId !== eventId || availability.eventId !== eventId
  || event.mode !== 'SEAT_MAP' || !event.title.startsWith('[Test]')) {
  throw Error('Unexpected event or seat map');
}
const availableIds = new Set(availability.seats.filter(seat => seat.state === 'AVAILABLE').map(seat => seat.seatId));
const seats = event.seatMap.sectors.flatMap(sector => sector.seats
  .filter(seat => availableIds.has(seat.seatId) && !seat.isHidden && seat.ticketTypeId && seat.seatLabel)
  .map(({ seatId, seatLabel, ticketTypeId }) => ({ eventId, sectorId: sector.sectorId, seatId, seatLabel, ticketTypeId })));
if (new Set(seats.map(seat => seat.seatId)).size !== seats.length || seats.length < requiredSeats) {
  throw Error(`Need ${requiredSeats} unique bookable seats, found ${seats.length}`);
}

await writeFile(fixturePath, JSON.stringify({ ...readFixture, origin, seats: seats.slice(0, requiredSeats), buyers: sessions }), { flag: 'wx', mode: 0o600 });
console.log(`Fixture ready with ${requiredSeats} seats and ${requiredBuyers} test buyers`);
