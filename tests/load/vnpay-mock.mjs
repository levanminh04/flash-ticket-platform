import { createHash, createHmac, randomInt, timingSafeEqual } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { fileURLToPath } from 'node:url';
import { parseEnv } from 'node:util';
import { setTimeout as delay } from 'node:timers/promises';

const envFile = process.argv[2] ?? fileURLToPath(new URL('../../.env', import.meta.url));
let env;
try { env = parseEnv(readFileSync(envFile, 'utf8')); }
catch { throw Error('VNPAY_MOCK_ENV_FILE_INVALID'); }

function integer(name, fallback, min, max) {
  const value = Number(env[name] || fallback);
  if (!Number.isSafeInteger(value) || value < min || value > max) throw Error(name + '_INVALID');
  return value;
}

const merchant = env.VNPAY_MOCK_TMN_CODE;
const secret = env.VNPAY_MOCK_HASH_SECRET;
if (!/^[A-Za-z0-9]{4,32}$/.test(merchant || '') || !secret || Buffer.byteLength(secret, 'utf8') < 32)
  throw Error('VNPAY_MOCK_MERCHANT_CONFIG_INVALID');

const mockOrigin = new URL(env.K6_VNPAY_MOCK_URL || 'http://127.0.0.1:18091/checkout');
if (mockOrigin.origin + '/checkout' !== mockOrigin.href || mockOrigin.protocol !== 'http:'
    || mockOrigin.hostname !== '127.0.0.1' || !mockOrigin.port) throw Error('VNPAY_MOCK_ORIGIN_INVALID');

const callback = new URL('/api/v1/payments/vnpay/ipn', env.K6_BASE_URL);
const local = callback.hostname === '127.0.0.1' && callback.protocol === 'http:';
if (callback.origin !== env.K6_BASE_URL || (!local && callback.protocol !== 'https:')
    || (callback.hostname === 'flashticket.sondimid.cloud' && env.K6_ENABLE_PROD_LOAD !== 'true')
    || env.K6_ENABLE_PROD_WRITES !== 'true') throw Error('VNPAY_MOCK_CALLBACK_TARGET_INVALID');

const minMs = integer('VNPAY_MOCK_DELAY_MIN_MS', 500, 0, 120000);
const maxMs = integer('VNPAY_MOCK_DELAY_MAX_MS', 2000, minMs, 120000);
const duplicateEvery = integer('VNPAY_MOCK_DUPLICATE_EVERY', 0, 0, 100000);
const retryMs = integer('VNPAY_MOCK_RETRY_MS', 2000, 1, 300000);
const maxPending = integer('VNPAY_MOCK_MAX_PENDING', 4000, 1, 50000);
const pending = new Set();
let accepted = 0;

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const formatDate = new Intl.DateTimeFormat('en-GB', {
  timeZone: 'Asia/Ho_Chi_Minh', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
});

function signedQuery(params) {
  const encoded = new URLSearchParams();
  // Java VNPayUtil ký tham số đã sắp xếp rồi encode theo form US-ASCII.
  for (const key of Object.keys(params).sort()) {
    encoded.append(key, params[key].replace(/[^\x00-\x7F]/gu, '?'));
  }
  const body = encoded.toString();
  const signature = createHmac('sha512', secret).update(body).digest('hex');
  return [body, signature];
}

function parseCheckout(url) {
  const params = {};
  for (const [key, value] of url.searchParams) {
    if (!/^vnp_[A-Za-z]+$/.test(key) || Object.hasOwn(params, key) || !value) return null;
    params[key] = value;
  }
  const { vnp_SecureHash: supplied, ...data } = params;
  if (!/^[0-9a-f]{128}$/i.test(supplied || '') || data.vnp_TmnCode !== merchant || data.vnp_Command !== 'pay'
    || !uuid.test(data.vnp_TxnRef) || !/^[1-9][0-9]{2,17}$/.test(data.vnp_Amount || '')
    || !data.vnp_Amount.endsWith('00') || data.vnp_CurrCode !== 'VND') return null;
  const [, expected] = signedQuery(data);
  if (!timingSafeEqual(Buffer.from(supplied, 'hex'), Buffer.from(expected, 'hex'))) return null;
  return data;
}

const ipnFailures = new Map();
setInterval(() => {
  if (ipnFailures.size === 0) return;
  console.error('VNPAY_MOCK_IPN_FAILURES', JSON.stringify(Object.fromEntries(ipnFailures)));
  ipnFailures.clear();
}, 10000).unref();

async function sendIpn(url) {
  try {
    const response = await fetch(url, { redirect: 'error', signal: AbortSignal.timeout(5000) });
    if (!response.ok) {
      const code = `HTTP_${response.status}`;
      ipnFailures.set(code, (ipnFailures.get(code) || 0) + 1);
      await response.body?.cancel();
      return false;
    }
    const { RspCode } = await response.json();
    if (RspCode !== '00' && RspCode !== '02') {
      const code = `RSP_${String(RspCode).slice(0, 8)}`;
      ipnFailures.set(code, (ipnFailures.get(code) || 0) + 1);
    }
    return RspCode === '00' || RspCode === '02';
  } catch (error) {
    const code = error.name || 'UNKNOWN_ERROR';
    ipnFailures.set(code, (ipnFailures.get(code) || 0) + 1);
    return false;
  }
}

async function confirmPayment(checkout, repeat) {
  try {
    await delay(randomInt(minMs, maxMs + 1));
    const date = Object.fromEntries(formatDate.formatToParts(new Date()).map(({ type, value }) => [type, value]));
    const fingerprint = createHash('sha256').update(merchant + ':' + checkout.vnp_TxnRef).digest('hex');
    // Mỗi attempt giữ cùng mã giao dịch khi mock gửi lại IPN.
    const transactionNumber = 100000000000000n + (BigInt('0x' + fingerprint) % 900000000000000n);
    const [query, signature] = signedQuery({
      vnp_Amount: checkout.vnp_Amount,
      vnp_PayDate: date.year + date.month + date.day + date.hour + date.minute + date.second,
      vnp_ResponseCode: '00',
      vnp_TmnCode: merchant,
      vnp_TransactionNo: transactionNumber.toString(),
      vnp_TransactionStatus: '00',
      vnp_TxnRef: checkout.vnp_TxnRef,
    });
    const ipn = callback.href + '?' + query + '&vnp_SecureHash=' + signature;
    for (let attempt = 0; attempt < 3; attempt++) {
      if (await sendIpn(ipn)) {
        if (repeat) {
          await delay(retryMs);
          await sendIpn(ipn);
        }
        return;
      }
      if (attempt < 2) await delay(retryMs);
    }
    console.error('VNPAY_MOCK_IPN_NOT_ACKNOWLEDGED');
  } finally {
    pending.delete(checkout.vnp_TxnRef);
  }
}

const server = createServer((request, response) => {
  let url;
  try { url = new URL(request.url, mockOrigin.origin); }
  catch { response.writeHead(400).end(); return; }
  if (request.method !== 'GET' || url.pathname !== '/checkout' || url.origin !== mockOrigin.origin) {
    response.writeHead(404).end();
    return;
  }
  const checkout = parseCheckout(url);
  if (!checkout) { response.writeHead(400).end(); return; }
  if (pending.has(checkout.vnp_TxnRef)) { response.writeHead(202).end(); return; }
  if (pending.size >= maxPending) { response.writeHead(503).end(); return; }

  pending.add(checkout.vnp_TxnRef);
  accepted++;
  const repeat = duplicateEvery > 0 && accepted % duplicateEvery === 0;
  response.writeHead(202).end();
  void confirmPayment(checkout, repeat).catch(() => console.error('VNPAY_MOCK_IPN_FAILED'));
});
server.listen(Number(mockOrigin.port), '127.0.0.1', () => console.log('VNPay mock: ' + mockOrigin.origin));
