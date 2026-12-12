import { spawn } from 'node:child_process';
import { mkdir, readFile, stat, writeFile } from 'node:fs/promises';
import { createReadStream, createWriteStream as streamFile } from 'node:fs';
import { createInterface } from 'node:readline';
import { randomUUID } from 'node:crypto';
import { tmpdir } from 'node:os';
import { dirname, isAbsolute, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseEnv } from 'node:util';
import { paymentSchedule, bookingSchedule, bookingSeatBudget } from './shared/model.js';

const root = fileURLToPath(new URL('../../', import.meta.url));
const args = process.argv.slice(2);
const action = args[0] || 'run';
const envPath = args[1] ? resolve(args[1]) : resolve(root, '.env');
if (!['run', 'inspect'].includes(action) || args.length > 2) {
  console.error('Usage: node tests/load/run.mjs [run|inspect] [env-file]');
  process.exit(1);
}

function fail(message) {
  console.error(message);
  process.exit(1);
}

let config;
try { config = parseEnv(await readFile(envPath, 'utf8')); }
catch { fail('Không đọc được env-file đã chỉ định.'); }

const mode = config.K6_WORKLOAD_MODE || 'get-only';
const purchaseMode = config.K6_PURCHASE_MODE || 'SEAT_MAP';
const baseUrl = config.K6_BASE_URL || '';
const fixturePath = config.K6_FIXTURE_FILE ? resolve(root, config.K6_FIXTURE_FILE) : '';
const paymentOnly = mode === 'payment-create';
const rate = Number((paymentOnly ? config.K6_PAYMENT_RATE : config.K6_BOOKING_RATE) || 0);
const steadySeconds = Number(config.K6_STEADY_SECONDS || 30);
const isFullFlow = mode === 'full-flow';
const completionTarget = config.K6_FULL_FLOW_COMPLETION_TARGET || 'ticket';
if (!['ticket', 'payment-start'].includes(completionTarget)) fail('K6_FULL_FLOW_COMPLETION_TARGET_INVALID');
const schedule = mode === 'get-only' ? null : paymentOnly ? paymentSchedule(rate, steadySeconds) : bookingSchedule(rate, steadySeconds);
if (!['get-only', 'booking-hold', 'full-flow', 'payment-create'].includes(mode)
  || !['SEAT_MAP', 'QUANTITY'].includes(purchaseMode)
  || !/^https?:\/\//.test(baseUrl) || !fixturePath) fail('K6 target, mode hoặc fixture chưa hợp lệ.');
if (mode !== 'get-only' && config.K6_ENABLE_PROD_WRITES !== 'true') fail('Mode ghi yêu cầu K6_ENABLE_PROD_WRITES=true.');

let fixture;
try { fixture = JSON.parse(await readFile(fixturePath, 'utf8')); }
catch { fail('Không đọc được fixture đã chỉ định.'); }
if (fixture.origin !== new URL(baseUrl).origin || !Array.isArray(fixture.buyers) || !fixture.buyers.length) {
  fail('Fixture không khớp origin hoặc thiếu buyer sessions.');
}

function tokenClaims(token) {
  try { return JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString('utf8')); }
  catch { return null; }
}
const buyerExpiry = Date.now() + ((schedule?.durationSeconds || 0) + (paymentOnly ? 45 : isFullFlow ? 120 + 60 : 0)) * 1000;
if (fixture.buyers.some(buyer => !/^[A-Za-z0-9._~+/=-]{1,16384}$/.test(buyer?.accessToken || '')
  || !Number.isSafeInteger(buyer.expiresAt) || buyer.expiresAt <= buyerExpiry
  || !tokenClaims(buyer.accessToken)?.sub)) fail('Fixture có buyer token sai hoặc hết hạn trước khi kết thúc run/drain.');
if (purchaseMode === 'QUANTITY' && mode !== 'get-only' && !paymentOnly) {
  const booking = fixture.booking;
  const required = bookingSeatBudget(rate, steadySeconds);
  if (booking?.mode !== 'QUANTITY' || booking.eventId !== config.K6_EVENT_ID
    || !Number.isSafeInteger(booking.requestBudget) || booking.requestBudget < required
    || !Number.isSafeInteger(booking.availableQuantity) || booking.availableQuantity < required
    || fixture.buyers.length < Math.ceil((required + 50) / booking.purchaseLimit)) {
    fail('Fixture QUANTITY không đủ stock, request budget hoặc buyer quota.');
  }
}

if (paymentOnly) {
  const rows = fixture.paymentOrders;
  const requiredUntil = Date.now() + (schedule.durationSeconds + 45) * 1000;
  if (!['fresh', 'replay'].includes(config.K6_PAYMENT_FIXTURE_MODE || 'fresh') || !Array.isArray(rows) || !rows.length
    || ((config.K6_PAYMENT_FIXTURE_MODE || 'fresh') === 'fresh' && rows.length < schedule.requestBudget)
    || rows.some(row => !fixture.buyers[row.buyerIndex] || !Number.isFinite(Date.parse(row.expiresAt)) || Date.parse(row.expiresAt) <= requiredUntil)) fail('Payment fixture is missing, expired or has insufficient order budget.');
}

if (action === 'inspect') {
  console.log(JSON.stringify({
    action, mode, purchaseMode, completionTarget, baseUrl, eventId: config.K6_EVENT_ID || null,
    bookingRate: rate || null, steadySeconds,
    schedule: schedule && {
      durationSeconds: schedule.durationSeconds,
      steadyStartSeconds: schedule.steadyStartSeconds,
      steadyEndSeconds: schedule.steadyEndSeconds,
      requestBudget: schedule.requestBudget,
      stages: schedule.stages,
    },
    fixtureBuyers: fixture.buyers.length,
    fixtureRequestBudget: fixture.booking?.requestBudget || fixture.seats?.length || null,
    fixtureStock: fixture.booking?.availableQuantity || null,
  }, null, 2));
  process.exit(0);
}

const runId = config.K6_RUN_ID || `k6-${new Date().toISOString().replaceAll(':', '').replaceAll('.', '-')}-${randomUUID()}`;
const configuredOutput = config.K6_OUTPUT_DIR;
const outputRoot = configuredOutput
  ? (isAbsolute(configuredOutput) ? configuredOutput : resolve(root, configuredOutput))
  : join(tmpdir(), 'flash-ticket-k6');
const outputDir = join(outputRoot, runId);
const metricsFile = config.K6_METRICS_FILE
  ? (isAbsolute(config.K6_METRICS_FILE) ? config.K6_METRICS_FILE : resolve(root, config.K6_METRICS_FILE))
  : join(outputDir, 'metrics.jsonl');
const journalFile = config.K6_JOURNAL_FILE
  ? (isAbsolute(config.K6_JOURNAL_FILE) ? config.K6_JOURNAL_FILE : resolve(root, config.K6_JOURNAL_FILE))
  : join(outputDir, 'journal.jsonl');
const summaryFile = config.K6_SUMMARY_FILE
  ? (isAbsolute(config.K6_SUMMARY_FILE) ? config.K6_SUMMARY_FILE : resolve(root, config.K6_SUMMARY_FILE))
  : join(outputDir, 'summary.json');
const maxBytes = Math.max(1, Number(config.K6_MAX_PRIVATE_OUTPUT_MIB || 256)) * 1024 * 1024;
await Promise.all([mkdir(outputDir, { recursive: true }), mkdir(dirname(metricsFile), { recursive: true }),
  mkdir(dirname(journalFile), { recursive: true }), mkdir(dirname(summaryFile), { recursive: true })]);
const manifest = {
  runId, startedAt: new Date().toISOString(), mode, purchaseMode, completionTarget,
  baseUrl, eventId: config.K6_EVENT_ID || fixture.booking?.eventId || fixture.seats?.[0]?.eventId || null,
  systemTags: config.K6_SYSTEM_TAGS || 'k6 defaults',
  bookingRate: rate || null, steadySeconds,
  schedule: schedule && {
    durationSeconds: schedule.durationSeconds,
    steadyStartSeconds: schedule.steadyStartSeconds,
    steadyEndSeconds: schedule.steadyEndSeconds,
    requestBudget: schedule.requestBudget,
    stages: schedule.stages,
  },
  bookingPreallocatedVUs: Number(config.K6_BOOKING_PREALLOCATED_VUS || 0),
  bookingMaxVUs: Number(config.K6_BOOKING_MAX_VUS || config.K6_BOOKING_PREALLOCATED_VUS || 0),
  fixtureBuyers: fixture.buyers.length,
  metricsFile, journalFile, summaryFile,
};
await writeFile(join(outputDir, 'manifest.json'), JSON.stringify(manifest, null, 2), { flag: 'wx', mode: 0o600 });
const journalStream = streamFile(journalFile, { flags: 'wx', mode: 0o600 });
let journalBytes = 0;
let journalTruncated = false;
let malformedJournalLines = 0;
let childOutputBytes = 0;
const runEnv = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^K6_/i.test(key)));
const allowedKeys = [
  'K6_FULL_FLOW_COMPLETION_TARGET',
  'K6_PAYMENT_RATE', 'K6_PAYMENT_FIXTURE_MODE', 'K6_PAYMENT_PREALLOCATED_VUS', 'K6_PAYMENT_MAX_VUS', 'K6_PAYMENT_REQUEST_TIMEOUT_SECONDS',
  'K6_BASE_URL', 'K6_FIXTURE_FILE', 'K6_WORKLOAD_MODE', 'K6_PURCHASE_MODE', 'K6_EVENT_ID',
  'K6_ENABLE_PROD_LOAD', 'K6_ENABLE_PROD_WRITES', 'K6_VNPAY_MOCK_URL', 'K6_READ_RATE',
  'K6_BOOKING_RATE', 'K6_STEADY_SECONDS', 'K6_READ_PREALLOCATED_VUS', 'K6_BOOKING_PREALLOCATED_VUS', 'K6_BOOKING_MAX_VUS',
  'K6_REQUEST_TIMEOUT_SECONDS', 'K6_JOURNEY_TIMEOUT_SECONDS', 'K6_PAYMENT_POLL_INTERVAL_SECONDS',
  'K6_RUN_ID', 'K6_OUTPUT_DIR', 'K6_METRICS_FILE', 'K6_JOURNAL_FILE', 'K6_SUMMARY_FILE', 'K6_SYSTEM_TAGS',
];
for (const key of allowedKeys) if (Object.hasOwn(config, key)) runEnv[key] = config[key];
runEnv.K6_RUN_ID = runId;
runEnv.K6_FIXTURE_FILE = fixturePath.replaceAll('\\', '/');
runEnv.K6_OUT = `json=${metricsFile}`;
runEnv.K6_JOURNAL_FILE = journalFile;

console.log(`Run ${runId}: ${mode}/${purchaseMode} → ${baseUrl}`);
const child = spawn('k6', ['run', '--log-format=raw', 'tests/load/load.js'], {
  cwd: root, env: runEnv, stdio: ['inherit', 'pipe', 'pipe'], windowsHide: true,
});
const readOutput = (stream, destination) => {
  const lines = createInterface({ input: stream, crlfDelay: Infinity });
  lines.on('line', line => {
    const marker = line.indexOf('K6_JOURNAL ');
    if (marker >= 0) {
      const serialized = line.slice(marker + 'K6_JOURNAL '.length).trim();
      try {
        let entry;
        try { entry = JSON.parse(serialized); }
        catch {
          const start = serialized.indexOf('{');
          const end = serialized.lastIndexOf('}');
          if (start < 0 || end < start) throw new Error('JOURNAL_JSON_NOT_FOUND');
          const candidate = serialized.slice(start, end + 1);
          try { entry = JSON.parse(candidate); }
          catch { entry = JSON.parse(candidate.replace(/\\"/g, '"')); }
        }
        if (typeof entry === 'string') entry = JSON.parse(entry);
        if (!entry || typeof entry !== 'object' || typeof entry.event !== 'string') throw new Error('JOURNAL_RECORD_INVALID');
        const record = JSON.stringify(entry) + '\n';
        journalBytes += Buffer.byteLength(record);
        if (journalBytes <= maxBytes) journalStream.write(record);
        else { journalTruncated = true; child.kill('SIGINT'); }
      } catch { malformedJournalLines++; }
      return;
    }
    childOutputBytes += Buffer.byteLength(line) + 1;
    if (childOutputBytes < 256 * 1024) destination.write(line + '\n');
  });
};
readOutput(child.stdout, process.stdout);
readOutput(child.stderr, process.stderr);
let outputLimitExceeded = false;
const outputMonitor = setInterval(async () => {
  const size = await stat(metricsFile).catch(() => null);
  if (size?.size > maxBytes) { outputLimitExceeded = true; child.kill('SIGINT'); }
}, 3000);
for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, () => child.kill(signal));
const exitCode = await new Promise(resolveExit => {
  child.once('error', error => { console.error(`Cannot start k6: ${error.code}`); resolveExit(1); });
  child.once('close', (code, signal) => resolveExit(code ?? (signal ? 1 : 0)));
});
const endedAt = Date.now();
clearInterval(outputMonitor);
journalStream.end();
await new Promise((resolveClose, rejectClose) => {
  journalStream.once('close', resolveClose);
  journalStream.once('error', rejectClose);
});

function percentile(values, fraction) {
  if (!values.length) return null;
  const sorted = [...values].sort((a, b) => a - b);
  return sorted[Math.max(0, Math.ceil(sorted.length * fraction) - 1)];
}

export async function summarizeFullFlowRun({ metricsPath, journalPath, summaryPath }) {
  const starts = new Map();
  const finishes = new Map();
  const orders = new Map();
  let journalInvalid = false;
  let lineBuffer = '';
  const journalText = await readFile(journalPath, 'utf8');
  for (const line of journalText.split('\n')) {
    if (!line) continue;
    let entry;
    try { entry = JSON.parse(line); }
    catch { journalInvalid = true; continue; }
    if (!entry.journeyId || typeof entry.time !== 'number' || entry.runId !== runId) { journalInvalid = true; continue; }
    if (entry.event === 'start') starts.set(entry.journeyId, entry);
    else if (entry.event === 'order') orders.set(entry.journeyId, entry);
    else if (entry.event === 'finish') finishes.set(entry.journeyId, entry);
    else journalInvalid = true;
  }
  const steadyStarts = [...starts.values()].filter(entry => entry.cohort === 'steady');
  const steadyFinishes = steadyStarts.map(entry => finishes.get(entry.journeyId)).filter(Boolean);
  const unfinished = steadyStarts.filter(entry => !finishes.has(entry.journeyId));
  const errors = steadyFinishes.filter(entry => entry.outcome !== 'success');
  const allDurations = steadyFinishes.map(entry => entry.durationMs).filter(Number.isFinite);
  const stageCounts = {};
  for (const entry of steadyFinishes.filter(item => item.outcome !== 'success')) {
    stageCounts[entry.stage || 'unknown'] = (stageCounts[entry.stage || 'unknown'] || 0) + 1;
  }
  const metricTotals = { droppedIterations: 0, stageLatencyMs: {}, requests: {} };
  const metricsPresent = await stat(metricsPath).catch(() => null);
  let metricsInvalid = false;
  if (metricsPresent) for await (const chunk of createReadStream(metricsPath)) {
    lineBuffer += chunk.toString('utf8');
    let newline;
    while ((newline = lineBuffer.indexOf('\n')) >= 0) {
      const line = lineBuffer.slice(0, newline);
      lineBuffer = lineBuffer.slice(newline + 1);
      if (!line) continue;
      let point;
      try { point = JSON.parse(line); } catch { metricsInvalid = true; continue; }
      const metric = point.metric || point.metric_name;
      const data = point.data || point;
      const value = Number(data.value);
      if (metric === 'dropped_iterations' && Number.isFinite(value)) metricTotals.droppedIterations += value;
      if (point.type === 'Point' && metric === 'http_reqs' && data.tags?.stage && Number.isFinite(value)) {
        const key = `${data.tags.phase || 'unknown'}:${data.tags.stage}`;
        const counts = metricTotals.requests[key] ||= { sent: 0, httpErrors: 0, timeouts: 0 };
        counts.sent += value;
        const status = Number(data.tags.status || 0);
        if (status === 0 || status >= 400) counts.httpErrors += value;
        if (Number(data.tags.error_code) === 1050 || [408, 504].includes(status)) counts.timeouts += value;
      }
      if (metric === 'full_flow_stage_latency' && Number.isFinite(value)) {
        const stage = data.tags?.stage || 'unknown';
        (metricTotals.stageLatencyMs[stage] ||= []).push(value);
      }
    }
  }
  if (lineBuffer.trim()) {
    try {
      const point = JSON.parse(lineBuffer);
      if ((point.metric || point.metric_name) === 'dropped_iterations') metricTotals.droppedIterations += Number(point.data?.value || 0);
    } catch { metricsInvalid = true; }
  }
  const startAt = [...starts.values()][0]?.scenarioStartTime || (manifest.startedAt ? Date.parse(manifest.startedAt) : 0);
  const steadyStart = startAt + schedule.steadyStartSeconds * 1000;
  const steadyEnd = startAt + schedule.steadyEndSeconds * 1000;
  const measuredSteadySeconds = Math.max(0, Math.min(endedAt, steadyEnd) - steadyStart) / 1000;
  const incomplete = ![0, 99].includes(exitCode) || journalTruncated || malformedJournalLines > 0
    || journalInvalid || !metricsPresent || metricsInvalid || outputLimitExceeded
    || measuredSteadySeconds < steadySeconds || unfinished.length > 0;
  const windows = [];
  for (let start = steadyStart; start < steadyEnd; start += 10000) {
    const end = Math.min(start + 10000, steadyEnd);
    const startsInWindow = steadyStarts.filter(entry => entry.time >= start && entry.time < end).length;
    const finishesInWindow = steadyFinishes.filter(entry => entry.time >= start && entry.time < end).length;
    const backlog = steadyStarts.filter(entry => entry.time < end)
      .filter(entry => !finishes.has(entry.journeyId) || finishes.get(entry.journeyId).time >= end).length;
    windows.push({ startSeconds: (start - startAt) / 1000, starts: startsInWindow,
      finishes: finishesInWindow, backlog, startsPerSecond: startsInWindow / ((end - start) / 1000) });
  }
  const startsPerSecond = measuredSteadySeconds > 0 ? steadyStarts.length / measuredSteadySeconds : 0;
  const errorRate = steadyStarts.length ? (errors.length + unfinished.length) / steadyStarts.length : 1;
  const firstBacklogs = windows.slice(0, 4).map(window => window.backlog);
  const lastBacklogs = windows.slice(-4).map(window => window.backlog);
  const average = values => values.reduce((sum, value) => sum + value, 0) / values.length;
  const backlogGrowing = firstBacklogs.length === 4 && lastBacklogs.length === 4
    && average(lastBacklogs) > average(firstBacklogs) + Math.max(5, rate);
  const vuSaturated = Number.isSafeInteger(manifest.bookingMaxVUs) && manifest.bookingMaxVUs > 0
    && lastBacklogs.filter(value => value >= manifest.bookingMaxVUs * 0.9).length >= 3;
  const p95 = percentile(allDurations, 0.95);
  const paymentFailures = errors.filter(entry => entry.stage === 'payment_create').length;
  const paymentRequests = metricTotals.requests['steady:payment_create'] || { sent: 0, httpErrors: 0, timeouts: 0 };
  const paymentTimeouts = paymentRequests.timeouts;
  const pass = !incomplete
    && steadyStarts.length > 0 && startsPerSecond >= rate * 0.99 && startsPerSecond <= rate * 1.01
    && errorRate <= 0.01 && p95 != null
    && (completionTarget === 'payment-start' ? paymentFailures === 0 && paymentTimeouts === 0 : p95 <= 10000)
    && unfinished.length === 0 && metricTotals.droppedIterations === 0 && !backlogGrowing;
  const stageLatency = Object.fromEntries(Object.entries(metricTotals.stageLatencyMs).map(([stage, values]) => [stage, {
    samples: values.length, p95Ms: percentile(values, 0.95), averageMs: Math.round(values.reduce((sum, value) => sum + value, 0) / values.length),
  }]));
  const summary = {
    runId, pass, incomplete, exitCode, completionTarget, asyncVerified: completionTarget === 'ticket' && pass,
    started: starts.size, finished: finishes.size,
    orderReferences: [...starts.values()].map(start => ({
      journeyId: start.journeyId, orderRequestKey: start.orderRequestKey,
      orderId: orders.get(start.journeyId)?.orderId || null, cohort: start.cohort,
    })),
    steady: { configuredSeconds: steadySeconds, measuredSeconds: measuredSteadySeconds,
      starts: steadyStarts.length, completed: steadyFinishes.length, errors: errors.length,
      unfinished: unfinished.length, errorRate, startsPerSecond, p95JourneyMs: p95,
      paymentRequests, paymentFailures, paymentTimeouts, droppedIterations: metricTotals.droppedIterations, vuSaturated },
    errorsByStage: stageCounts, stageLatency, requestsByPhaseAndStage: metricTotals.requests,
    windows, backlogGrowing, vuSaturated,
    journal: { bytes: journalBytes, truncated: journalTruncated, malformedLines: malformedJournalLines, invalid: journalInvalid },
    artifacts: { metricsPath, journalPath, summaryPath },
  };
  await writeFile(summaryPath, JSON.stringify(summary, null, 2), { flag: 'wx', mode: 0o600 });
  return summary;
}

let summary = null;
if (paymentOnly) {
  const latencies = [];
  const starts = new Map(), finishes = new Map(), statuses = {};
  const windows = new Map();
  let scenarioStart = null;
  let total = 0, success = 0, steady = 0, steadySuccess = 0, timeouts = 0;
  const orders = new Set(), attempts = new Set();
  for await (const line of createInterface({ input: createReadStream(journalFile), crlfDelay: Infinity })) {
    if (!line.trim()) continue;
    let row;
    try { row = JSON.parse(line); } catch { malformedJournalLines++; continue; }
    if (row.runId !== runId || !Number.isSafeInteger(row.iteration)
      || !Number.isFinite(row.time) || !['payment_start', 'payment_finish'].includes(row.event)) {
      malformedJournalLines++; continue;
    }
    if (row.event === 'payment_start') {
      starts.set(row.iteration, row);
      if (Number.isFinite(row.scenarioStartTime)) scenarioStart ??= row.scenarioStartTime;
      continue;
    }
    finishes.set(row.iteration, row);
    total++; orders.add(row.orderId);
    if (row.attemptId) attempts.add(row.attemptId);
    if (row.outcome === 'success') success++;
    if (row.cohort !== 'steady') continue;
    steady++; steadySuccess += row.outcome === 'success' ? 1 : 0;
    statuses[row.status] = (statuses[row.status] || 0) + 1;
    timeouts += row.errorCode === 1050 ? 1 : 0;
    latencies.push(row.durationMs);
  }
  let started = 0, dropped = 0;
  let malformedMetrics = 0;
  const metricsPresent = await stat(metricsFile).catch(() => null);
  if (metricsPresent) for await (const line of createInterface({ input: createReadStream(metricsFile), crlfDelay: Infinity })) {
    if (!line.trim()) continue;
    try {
      const row = JSON.parse(line);
      if (row.type !== 'Point') continue;
      if (row.metric === 'dropped_iterations') dropped += row.data.value;
      if (row.metric === 'payment_started' && row.data.tags?.phase === 'steady') started += row.data.value;
    } catch { malformedMetrics++; }
  }
  const steadyStarts = [...starts.values()].filter(row => row.cohort === 'steady');
  const interrupted = steadyStarts.filter(row => !finishes.has(row.iteration)).length;
  if (scenarioStart != null) for (let offset = 90; offset < 90 + steadySeconds; offset += 10) {
    const from = scenarioStart + offset * 1000;
    const until = scenarioStart + Math.min(offset + 10, 90 + steadySeconds) * 1000;
    const cohort = steadyStarts.filter(row => row.time >= from && row.time < until);
    const completed = cohort.map(row => finishes.get(row.iteration)).filter(Boolean);
    windows.set(offset, { startSeconds: offset, seconds: (until - from) / 1000,
      started: cohort.length, completed: completed.length,
      success: completed.filter(row => row.outcome === 'success').length,
      completedInWindow: [...finishes.values()].filter(row => row.cohort === 'steady' && row.time >= from && row.time < until).length });
  }
  // k6 exit99 = threshold failed; evidence can still cover the entire schedule.
  const complete = (exitCode === 0 || exitCode === 99) && !outputLimitExceeded && !journalTruncated
    && metricsPresent != null && malformedJournalLines === 0 && malformedMetrics === 0
    && steady === started && steadyStarts.length === started && interrupted === 0;
  const startRate = started / steadySeconds;
  const errorRate = started ? (started - steadySuccess) / started : 1;
  const pass = complete && dropped === 0 && Math.abs(startRate - rate) <= rate * 0.01
    && errorRate <= 0.01 && timeouts === 0;
  summary = { pass, incomplete: !complete, workload: config.K6_PAYMENT_FIXTURE_MODE || 'fresh',
    configuredRate: rate, steadySeconds, total, success, uniqueOrders: orders.size, uniqueAttempts: attempts.size,
    steady: { started, completed: steady, success: steadySuccess, startRate,
      successRate: steadySuccess / steadySeconds, errorRate, timeouts, dropped,
      interrupted, statuses, httpErrors: Object.entries(statuses).reduce((sum, [status, count]) => sum + (Number(status) === 0 || Number(status) >= 400 ? count : 0), 0),
      p50Ms: percentile(latencies, 0.5), p95Ms: percentile(latencies, 0.95), p99Ms: percentile(latencies, 0.99),
      maxMs: latencies.length ? latencies.reduce((max, value) => Math.max(max, value), 0) : null },
    startWindows: [...windows.values()],
    artifacts: { metricsFile, journalFile } };
  await writeFile(summaryFile, JSON.stringify(summary, null, 2), { flag: 'wx', mode: 0o600 });
  console.log(JSON.stringify(summary, null, 2));
}
if (isFullFlow) {
  summary = await summarizeFullFlowRun({ metricsPath: metricsFile, journalPath: journalFile, summaryPath: summaryFile });
  console.log(JSON.stringify({ pass: summary.pass, steady: summary.steady,
    errorsByStage: summary.errorsByStage, backlogGrowing: summary.backlogGrowing, vuSaturated: summary.vuSaturated,
    summaryPath: summaryFile }, null, 2));
}
const metricsStat = await stat(metricsFile).catch(() => null);
if (metricsStat?.size > maxBytes) {
  console.error('Metric artifact exceeded the configured private output limit.');
  process.exit(1);
}
if (outputLimitExceeded || journalTruncated || malformedJournalLines || (summary && !summary.pass) || exitCode !== 0) process.exit(1);
process.exit(0);
