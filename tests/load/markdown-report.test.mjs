import {test} from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync, readFileSync, readdirSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join, dirname, basename, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {createBenchmarkReport, markdownTable, renderBenchmarkMarkdown} from './markdown-report.mjs';

test('steady rate uses steady duration; HTTP successes and errors are not reversed', () => {
  const md = renderBenchmarkMarkdown({metadata: {seconds: 10}, exitCode: 99, summary: {
    benchmark: {steadySeconds: 20}, state: {testRunDurationMs: 40000}, metrics: {
      'http_reqs{name:GET list,phase:steady}': {values: {count: 100, rate: 2.5}},
      'http_req_failed{name:GET list,phase:steady}': {values: {passes: 10, fails: 90, rate: .1}},
      'http_req_duration{name:GET list,phase:steady}': {values: {count: 100, avg: 12, 'p(95)': 30, 'p(99)': 60}},
    },
  }});
  assert.match(md, /\| GET list \| 100 \| 90 \| 10 \| 5 \| 4\.500 \| 10 \| 100 \| 12 \| 30 \| 60 \|/);
  assert.match(md, /Có lỗi hoặc không đạt threshold/);
});

test('no samples or missing counters stay N/A, including empty k6 trends', () => {
  const md = renderBenchmarkMarkdown({metadata: {seconds: 20}, summary: {metrics: {
    'http_reqs{name:GET empty,phase:steady}': {values: {count: 0}},
    'http_req_duration{name:GET empty,phase:steady}': {values: {count: 0, avg: 0, 'p(95)': 0, 'p(99)': 0}},
  }}});
  assert.match(md, /\| GET empty \| 0 \| N\/A \| N\/A \| 0 \| N\/A \| N\/A \| 0 \| N\/A \| N\/A \| N\/A \|/);
  assert.match(md, /\| GET thành công \| N\/A \| N\/A \|/);
  assert.match(md, /Không có kết quả đối soát/);
});

test('Markdown preserves tables, business and raw samples without broken fences', () => {
  assert.match(markdownTable([{name: 'GET a|b\nc', value: null}]), /GET a\\\|b<br>c \| N\/A/);
  const md = renderBenchmarkMarkdown({business: {throughput: [{metric: 'Vé', count: 12}],
    latency: [{step: 'Phát vé', 'p99 ms': 80}], backlog: {notIssuedAtSnapshot: 3}},
    resources: {diagnosticSamples: [{measuredAt: '2026-12-13T12:00:00Z', writeAwaitMs: 45}],
      diagnosticFailures: [{name: 'worker', error: 'SSH timeout'}]}, stdout: 'message ``` end'});
  assert.match(md, /notIssuedAtSnapshot/);
  assert.match(md, /writeAwaitMs/);
  assert.match(md, /SSH timeout/);
  assert.match(md, /````\nmessage ``` end\n````/);
});

test('report links the HTML dashboard while keeping missing export explicit', () => {
  const md = renderBenchmarkMarkdown({dashboard: {htmlUrl: 'file:///D:/test/dashboard.html', url: 'http://127.0.0.1:5665', status: 'Đã lưu HTML'}});
  assert.match(md, /\[Mở biểu đồ HTML của lượt test\]\(file:\/\/\/D:\/test\/dashboard.html\)/);
  const missing = renderBenchmarkMarkdown({dashboard: {status: 'Thiếu HTML'}});
  assert.match(missing, /Chưa có HTML dashboard/);
});

test('one Markdown file and a clickable absolute link, also on preflight failure', () => {
  const directory = mkdtempSync(join(tmpdir(), 'ft-md-report-'));
  try {
    const report = createBenchmarkReport({startedAt: '2026-12-13T12:00:00Z', seconds: 20}, directory);
    report.console.error('SESSION_PREPARATION_FAILED count=18');
    report.appendStderr('SSH connection failed');
    const link = report.finish(1);
    const url = link.match(/\]\((.*)\)$/)[1];
    assert.equal(readdirSync(directory).length, 1);
    assert.ok(url.startsWith('file:///'));
    const text = readFileSync(fileURLToPath(url), 'utf8');
    assert.match(text, /SESSION_PREPARATION_FAILED count=18/);
    assert.match(text, /SSH connection failed/);
    assert.equal(report.finish(1), null);
  } finally {
    assert.equal(dirname(resolve(directory)), resolve(tmpdir()));
    assert.ok(basename(directory).startsWith('ft-md-report-'));
    rmSync(directory, {recursive: true, force: true});
  }
});
