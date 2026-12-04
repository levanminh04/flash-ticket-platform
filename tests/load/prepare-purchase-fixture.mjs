import { readFile, writeFile } from 'node:fs/promises';
import { bookingSeatBudget } from './shared/model.js';

const origin = 'https://flashticket.sondimid.cloud';
const eventId = '70fe3b1e-ab30-4e85-b967-5e4ba34e3e7a';
const rate = 100;
const steadySeconds = 30;
const purchaseLimit = 6;
const requiredSeats = bookingSeatBudget(rate, steadySeconds);
const [sessionsPath, fixturePath] = process.argv.slice(2);
if (!sessionsPath || !fixturePath || process.argv.length !== 4) {
  throw Error('Usage: node tests/load/prepare-purchase-fixture.mjs <buyer-sessions.json> <fixture.json>');
}

// Use distinct test buyers with no previous purchases on this event.
const { buyers } = JSON.parse(await readFile(sessionsPath, 'utf8'));
const requiredBuyers = Math.ceil(requiredSeats / purchaseLimit);
if (!Array.isArray(buyers) || buyers.length < requiredBuyers) {
  throw Error(`Need at least ${requiredBuyers} distinct buyer sessions for ${requiredSeats} seats`);
}
const sessions = buyers.slice(0, requiredBuyers);
const subjects = new Set();
const minExpiresAt = Date.now() + (20 + 60 + steadySeconds + 30 + 60) * 1000;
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

await writeFile(fixturePath, JSON.stringify({ origin, seats: seats.slice(0, requiredSeats), buyers: sessions }), { flag: 'wx', mode: 0o600 });
console.log(`Fixture ready with ${requiredSeats} seats and ${requiredBuyers} test buyers`);
