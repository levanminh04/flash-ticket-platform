import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs, parseEnv } from 'node:util';

const root = fileURLToPath(new URL('../../', import.meta.url));
const { values, positionals } = parseArgs({
  options: { 'env-file': { type: 'string', default: '.env' } },
  allowPositionals: true,
});
const action = positionals[0] ?? 'run';
if (!['run', 'inspect'].includes(action) || positionals.length > 1) {
  console.error('Usage: node tests/load/run.mjs [run|inspect] [--env-file path]');
  process.exit(1);
}
const envPath = resolve(root, values['env-file']);

let config;
try {
  config = parseEnv(readFileSync(envPath, 'utf8'));
} catch {
  console.error('Không đọc được file cấu hình tải đã chọn.');
  process.exit(1);
}
if (!config.K6_FIXTURE_FILE) {
  console.error('Thiếu K6_FIXTURE_FILE trong .env.');
  process.exit(1);
}
config.K6_FIXTURE_FILE = resolve(root, config.K6_FIXTURE_FILE).replaceAll('\\', '/');
const keys = [
  'K6_BASE_URL', 'K6_FIXTURE_FILE', 'K6_WORKLOAD_MODE', 'K6_ENABLE_PROD_LOAD', 'K6_ENABLE_PROD_WRITES',
  'K6_VNPAY_MOCK_URL', 'K6_READ_RATE', 'K6_BOOKING_RATE', 'K6_STEADY_SECONDS',
  'K6_READ_PREALLOCATED_VUS', 'K6_BOOKING_PREALLOCATED_VUS', 'K6_READ_MAX_VUS', 'K6_BOOKING_MAX_VUS', 'K6_REQUEST_TIMEOUT_SECONDS',
  'K6_JOURNEY_TIMEOUT_SECONDS', 'K6_PAYMENT_POLL_INTERVAL_SECONDS',
];
const runEnv = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^K6_/i.test(key)));
// Chỉ forward tùy chọn dashboard khi run; inspect không mở cổng hoặc xuất HTML.
if (action === 'run') {
  for (const key of ['K6_WEB_DASHBOARD', 'K6_WEB_DASHBOARD_HOST', 'K6_WEB_DASHBOARD_PORT',
    'K6_WEB_DASHBOARD_PERIOD', 'K6_WEB_DASHBOARD_OPEN', 'K6_WEB_DASHBOARD_EXPORT']) {
    if (Object.hasOwn(process.env, key)) runEnv[key] = process.env[key];
  }
}
for (const key of keys) {
  if (Object.hasOwn(config, key)) runEnv[key] = config[key];
}
if (action === 'run' && config.K6_METRICS_FILE) {
  runEnv.K6_OUT = 'json=' + resolve(root, config.K6_METRICS_FILE);
}
const inspectFlags = action === 'inspect' ? ['--include-system-env-vars'] : [];
const result = spawnSync('k6', [action, ...inspectFlags, 'tests/load/load.js'], {
  cwd: root, env: runEnv, stdio: 'inherit', windowsHide: true,
});
if (result.error) console.error('Không chạy được k6. Kiểm tra k6 trong PATH.');
if (result.signal === 'SIGINT') process.exit(130);
process.exit(result.status ?? 1);
