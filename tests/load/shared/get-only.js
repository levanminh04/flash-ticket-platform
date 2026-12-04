import { readSelection } from './model.js';
import { validateRead } from './contracts.js';

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
const HTTPS_ORIGIN = /^https:\/\/((?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?)(?::([1-9][0-9]{0,4}))?$/;
const PRODUCTION_HOST = 'flashticket.sondimid.cloud';
const LOOPBACK_ORIGIN = /^http:\/\/127\.0\.0\.1:([1-9][0-9]{0,4})$/;
const validId = id => typeof id === 'string' && UUID.test(id);
const unique = values => new Set(values).size === values.length;
const publicRoutes = {
  home: '/api/v1/events/home-discovery',
  list: '/api/v1/events?includeSeatMap=false&size=20',
  categories: '/api/v1/categories',
  venues: '/api/v1/venues',
};
const serviceByEndpoint = {
  home: 'event', list: 'event', detail: 'event', categories: 'event', venues: 'event',
  availability: 'booking', 'organizers-batch': 'user', 'buyer-tickets': 'ticket', 'payment-status': 'payment',
};

export function isAllowedOrigin(origin, enableProduction) {
  // k6 không có WHATWG URL; chỉ nhận origin chuẩn, không nhận URL có path/credentials.
  const https = typeof origin === 'string' ? HTTPS_ORIGIN.exec(origin) : null;
  const loopback = typeof origin === 'string' ? LOOPBACK_ORIGIN.exec(origin) : null;
  if (loopback) return Number(loopback[1]) <= 65535;
  return Boolean(https && (!https[2] || Number(https[2]) <= 65535)
    && (https[1] !== PRODUCTION_HOST || (enableProduction === true && origin === 'https://' + PRODUCTION_HOST)));
}

export function validateReadOnlyInputs(input, { allowedOrigin, now, minSessionMs, enableProductionRead = false }) {
  const origin = input?.origin;
  if (!isAllowedOrigin(origin, enableProductionRead) || origin !== allowedOrigin) throw Error('GET_ONLY_TARGET_NOT_ALLOWED');
  const invalid = () => Error('GET_ONLY_FIXTURE_INVALID');
  const { events, paidOrders } = input;
  if (!Number.isSafeInteger(now) || !Number.isSafeInteger(minSessionMs) || minSessionMs < 0
    || !Array.isArray(events) || events.length !== 10
    || events.some(event => !validId(event?.eventId) || typeof event.organizerSubject !== 'string' || !/^[A-Za-z0-9._~+@-]{1,128}$/.test(event.organizerSubject))
    || !unique(events.map(event => event.eventId))
    || !Array.isArray(paidOrders) || !paidOrders.length) throw invalid();
  for (const order of paidOrders) {
    if (!validId(order?.orderId) || typeof order.accessToken !== 'string' || !/^[A-Za-z0-9._~+\/-]+=*$/.test(order.accessToken)
      || !Number.isSafeInteger(order.expiresAt) || !Array.isArray(order.ticketIds) || !order.ticketIds.length
      || !order.ticketIds.every(validId) || !unique(order.ticketIds)) throw invalid();
    if (order.expiresAt - now <= minSessionMs) throw Error('GET_ONLY_SESSION_EXPIRED');
  }
  if (!unique(paidOrders.map(order => order.orderId))) throw invalid();
  return {
    origin,
    eventIds: events.map(event => event.eventId),
    organizerSubjects: [...new Set(events.map(event => event.organizerSubject))],
    paidOrders: paidOrders.map(({ orderId, accessToken, expiresAt, ticketIds }) => ({ orderId, accessToken, expiresAt, ticketIds: [...ticketIds] })),
  };
}

export function buildReadOnlyRequest({ input, index, now, timeoutSeconds }) {
  if (!Number.isSafeInteger(index) || index < 0 || !Number.isSafeInteger(now)
    || !Number.isFinite(timeoutSeconds) || timeoutSeconds <= 0 || timeoutSeconds > 10) throw Error('GET_ONLY_REQUEST_INVALID');
  const { name: endpoint, ordinal, eventIndex } = readSelection(index);
  const sampled = ordinal % 100 === 0;
  let path = publicRoutes[endpoint], expected, headers;
  if (endpoint === 'detail' || endpoint === 'availability') {
    expected = { eventId: input.eventIds[eventIndex] };
    path = `/api/v1/events/${expected.eventId}${endpoint === 'availability' ? '/availability' : ''}`;
  } else if (endpoint === 'organizers-batch') {
    expected = input.organizerSubjects;
    path = '/api/v1/organizers/batch?subjects=' + expected.map(encodeURIComponent).join(',');
  } else if (endpoint === 'buyer-tickets' || endpoint === 'payment-status') {
    const order = input.paidOrders[ordinal % input.paidOrders.length];
    if (order.expiresAt <= now) throw Error('GET_ONLY_SESSION_EXPIRED');
    expected = { orderId: order.orderId, ticketIds: order.ticketIds };
    path = `/api/v1/orders/${order.orderId}/${endpoint === 'buyer-tickets' ? 'tickets' : 'payment'}`;
    headers = { Authorization: `Bearer ${order.accessToken}` };
  }
  return {
    url: input.origin + path, endpoint, expected, sampled,
    params: {
      redirects: 0, timeout: `${timeoutSeconds}s`, responseType: sampled ? 'text' : 'none',
      tags: { name: `GET ${endpoint}`, endpoint, service: serviceByEndpoint[endpoint] },
      ...(headers ? { headers } : {}),
    },
  };
}

export function readOnlyOutcome({ request, status, body }) {
  if (status !== 200) return validateRead(request.endpoint, status, null);
  if (!request.sampled) return { kind: 'success' };
  let parsed;
  try { parsed = JSON.parse(body); } catch { return { kind: 'contract', code: 'INVALID_READ_BODY' }; }
  if (request.expected?.eventId && parsed?.eventId !== request.expected.eventId) return { kind: 'contract', code: 'INVALID_READ_BODY' };
  return validateRead(request.endpoint, status, parsed, request.expected);
}
