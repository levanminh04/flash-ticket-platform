import {mkdirSync, writeFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {format} from 'node:util';
import {pathToFileURL} from 'node:url';

const number = value => typeof value === 'number' && Number.isFinite(value) ? value : null;
const cell = value => value == null || (typeof value === 'number' && !Number.isFinite(value))
  ? 'N/A' : String(typeof value === 'number' && !Number.isInteger(value) ? value.toFixed(3) : value)
    .replaceAll('|', '\\|').replace(/\r?\n/g, '<br>');
const clean = value => String(value).replace(/\x1b\[[0-?]*[ -/]*[@-~]/g, '').replaceAll('\r', '\n');
const fence = (value, language = '') => {
  const text = clean(value);
  const ticks = '`'.repeat(Math.max(3, ...[...text.matchAll(/`+/g)].map(m => m[0].length + 1)));
  return `${ticks}${language}\n${text}\n${ticks}\n`;
};
export function markdownTable(rows) {
  if (!rows?.length) return '*Không có mẫu; không coi là 0.*\n';
  const keys = [...new Set(rows.flatMap(row => Object.keys(row)))];
  return `| ${keys.map(cell).join(' | ')} |\n| ${keys.map(() => '---').join(' | ')} |\n`
    + rows.map(row => `| ${keys.map(key => cell(row[key])).join(' | ')} |`).join('\n') + '\n';
}

function apiRows(summary, steady, seconds) {
  const metrics = summary?.metrics || {};
  const rows = [];
  for (const [key, metric] of Object.entries(metrics)) {
    if (!key.startsWith('http_reqs{')) continue;
    const name = key.match(/(?:\{|,)name:([^,}]+)/)?.[1];
    const phase = key.match(/(?:\{|,)phase:([^,}]+)/)?.[1];
    if (!name || (steady ? phase !== 'steady' : phase != null)) continue;
    const suffix = key.slice('http_reqs'.length);
    const duration = metrics['http_req_duration' + suffix]?.values;
    const failed = metrics['http_req_failed' + suffix]?.values;
    const count = number(metric.values?.count);
    // http_req_failed là Rate: passes đếm true (lỗi), fails đếm false (thành công).
    const success = number(failed?.fails), errors = number(failed?.passes);
    const interval = steady ? seconds : number(summary?.state?.testRunDurationMs) / 1000;
    const hasLatency = number(duration?.count) > 0;
    rows.push({API: name, 'Request': count, 'HTTP thành công': success, 'HTTP lỗi': errors,
      'Request/s': interval > 0 && count != null ? count / interval : null,
      'HTTP thành công/s': interval > 0 && success != null ? success / interval : null,
      'Lỗi %': number(failed?.rate) != null ? failed.rate * 100 : null,
      'Latency mẫu': number(duration?.count),
      'Avg ms': hasLatency ? number(duration?.avg) : null,
      'p95 ms': hasLatency ? number(duration?.['p(95)']) : null,
      'p99 ms': hasLatency ? number(duration?.['p(99)']) : null});
  }
  return rows.sort((a, b) => a.API.localeCompare(b.API));
}

export function renderBenchmarkMarkdown(data) {
  const {metadata = {}, summary, business, resources, dashboard, sections = [], stdout = '', stderr = '', exitCode, finishedAt} = data;
  const seconds = number(summary?.benchmark?.steadySeconds) ?? number(metadata.seconds);
  const lines = ['# Kết quả benchmark Flash Ticket', '', markdownTable([{
    'Bắt đầu UTC': metadata.startedAt, 'Kết thúc UTC': finishedAt,
    'GET/s mục tiêu': metadata.reads, 'Lượt mua/s mục tiêu': metadata.buys,
    'Giữ tải (s)': seconds, 'Máy k6': metadata.loadHost, 'Exit code': exitCode,
    'Trạng thái': metadata.preflightOnly ? 'Chỉ preflight, chưa benchmark' : exitCode === 0 ? 'Hoàn tất, xem threshold và độ đầy đủ bên dưới' : 'Có lỗi hoặc không đạt threshold; xem log',
  }]), '## Tổng quan k6', '', markdownTable([{
    'Tổng HTTP request': number(summary?.metrics?.http_reqs?.values?.count),
    'HTTP lỗi': number(summary?.metrics?.http_req_failed?.values?.passes),
    'HTTP thành công': number(summary?.metrics?.http_req_failed?.values?.fails),
    'Dropped iterations': number(summary?.metrics?.dropped_iterations?.values?.count),
    'Thời gian toàn lượt (ms)': number(summary?.state?.testRunDurationMs),
  }]), '## Request và latency từng API — steady', '', markdownTable(apiRows(summary, true, seconds)),
  'HTTP thành công dựa trên `http_req_failed`, không đồng nghĩa đơn đã thanh toán/phát vé. Latency API gồm các response có mẫu, không chỉ response thành công. Request/s steady = số request / thời gian steady.', '',
  '## Request và latency từng API — toàn lượt', '', markdownTable(apiRows(summary, false, seconds)),
  'Số liệu toàn lượt có thể gồm ramp và thời gian chờ kết thúc; không so trực tiếp rate toàn lượt với mục tiêu steady.', '',
  '## GET, tạo đơn và chấp nhận checkout', ''];
  const counters = [
    ['GET thành công', 'read_ok{phase:steady}'],
    ['Đơn tạo thành công', 'booking_accepted{phase:steady}'],
    ['Checkout được chấp nhận', 'checkout_accepted{phase:steady}'],
  ].map(([step, key]) => {
    const count = number(summary?.metrics?.[key]?.values?.count);
    return {Bước: step, 'Thành công trong steady': count, 'Thành công/s': seconds > 0 && count != null ? count / seconds : null};
  });
  lines.push(markdownTable(counters));
  if (dashboard) lines.push('## Dashboard k6', '', dashboard.htmlUrl ? `[Mở biểu đồ HTML của lượt test](${dashboard.htmlUrl})` : '*Chưa có HTML dashboard.*', '',
    markdownTable([{status: dashboard.status, 'URL live (chỉ khi đang chạy)': dashboard.url, 'HTML remote nếu tải lỗi': dashboard.remoteHtml}]), '');
  lines.push('## Đối soát nghiệp vụ trên DB', '');
  if (business) {
    lines.push(markdownTable(business.throughput), markdownTable(business.latency),
      markdownTable([business.backlog]), markdownTable([{
        'Booking order tìm thấy': business.bookingOrdersFound,
        'Steady bắt đầu UTC': business.steadyStart, 'Steady kết thúc UTC': business.steadyEnd,
      }]));
  } else lines.push('*Không có kết quả đối soát. Xem lỗi/preflight bên dưới; các số thiếu là N/A.*', '');
  lines.push('Latency nghiệp vụ chỉ tính giao dịch thành công có timestamp; backlog chưa hoàn tất không được tính vào p95/p99. Số vé lấy theo ID trong DB, không suy từ số đơn.', '',
    '## CPU / RAM', '', markdownTable(resources?.summary),
    'CPU host = user + system, I/O wait tách riêng. CPU container 100% = 1 vCPU; CPU node từ metrics-server. Đỉnh chỉ là đỉnh các mẫu đo.', '',
    '## Redis latency / disk I/O / CPU worker', '', markdownTable(resources?.diagnosticSummary),
    'Redis PING đo tại broker qua loopback; TCP đo bắt tay worker → Redis, không phải latency lệnh Redis từ ứng dụng. CPU/I/O đo cửa sổ 1 giây mỗi vòng (~15 giây cộng thời gian thu thập). await: ms/I/O; util không phải % giới hạn EBS. Percentile probe chỉ tính mẫu thành công; lỗi ghi riêng. Dùng measuredAt/at/observedAt để đối chiếu thời gian.', '',
    '## Độ đầy đủ và lỗi thu thập', '', markdownTable(resources?.diagnosticFailures),
    fence(JSON.stringify(resources?.failures ?? {}, null, 2), 'json'),
    'Mẫu thiếu không coi là 0. Không có summary k6 hoặc không có đối soát DB thì không kết luận bài test thành công.', '',
    '## Metric và threshold k6 đầy đủ', '');
  const metrics = Object.entries(summary?.metrics || {}).map(([metric, info]) => ({metric, type: info.type,
    ...info.values, thresholds: info.thresholds ? JSON.stringify(info.thresholds) : null}));
  lines.push('<details><summary>Tất cả metric k6</summary>\n', markdownTable(metrics), '</details>', '',
    '## Nhật ký và bảng kết quả trong script', '');
  for (const section of sections) lines.push(section, '');
  lines.push('<details><summary>Output k6 / remote stdout</summary>\n', fence(stdout), '</details>', '',
    '<details><summary>Remote stderr</summary>\n', fence(stderr), '</details>', '',
    '<details><summary>Dữ liệu đầy đủ để đối chiếu, gồm từng mẫu tài nguyên</summary>\n',
    fence(JSON.stringify({summary: summary ?? null, business: business ?? null, resources: resources ?? null}, null, 2), 'json'), '</details>', '');
  return lines.join('\n');
}

export function createBenchmarkReport(metadata, directory = 'test-results/k6') {
  mkdirSync(directory, {recursive: true});
  const file = resolve(directory, `benchmark-${metadata.startedAt.replaceAll(':', '-')}-${process.pid}.md`);
  const data = {metadata, sections: [], stdout: '', stderr: ''};
  let finished = false;
  const report = {
    console: {
      log: (...args) => data.sections.push(fence(format(...args))),
      error: (...args) => data.sections.push('**Lỗi:**\n\n' + fence(format(...args))),
      table: rows => data.sections.push(markdownTable(rows)),
    },
    appendStdout: chunk => { data.stdout += chunk.toString(); },
    appendStderr: chunk => { data.stderr += chunk.toString(); },
    setSummary: summary => { data.summary = summary; },
    setBusiness: business => { data.business = business; },
    setResources: resources => { data.resources = resources; },
    setDashboard: dashboard => { data.dashboard = dashboard; },
    finish: code => {
      if (finished) return null;
      data.finishedAt = new Date().toISOString();
      data.exitCode = code;
      writeFileSync(file, renderBenchmarkMarkdown(data), 'utf8');
      finished = true;
      return `[Báo cáo benchmark](${pathToFileURL(file).href})`;
    },
  };
  return report;
}
