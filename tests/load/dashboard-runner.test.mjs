import {test} from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync, readFileSync, writeFileSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join, resolve, dirname, basename} from 'node:path';
import {spawnSync} from 'node:child_process';
import {fileURLToPath, pathToFileURL} from 'node:url';

// Chạy CLI thật nhưng thay riêng spawnSync('k6') bằng bộ ghi env, không phát request.
for (const action of ['run', 'inspect']) test(`dashboard environment boundary: ${action}`, () => {
  const directory = mkdtempSync(join(tmpdir(), 'ft-dashboard-env-'));
  try {
    const config = join(directory, 'fixture.env'), output = join(directory, 'observed.json'), preload = join(directory, 'preload.mjs');
    writeFileSync(config, 'K6_FIXTURE_FILE=private/fake-fixture.json\n');
    writeFileSync(preload, `import cp from 'node:child_process';
import {writeFileSync} from 'node:fs';
import {syncBuiltinESMExports} from 'node:module';
cp.spawnSync=(cmd,args,options)=>{
 if(cmd!=='k6')throw Error('Unexpected process');
 writeFileSync(process.env.DASHBOARD_TEST_OUTPUT,JSON.stringify({args,env:Object.fromEntries(Object.entries(options.env).filter(([k])=>k.startsWith('K6_')))}));
 return {status:0};
};
syncBuiltinESMExports();
`);
    const runner = fileURLToPath(new URL('./run.mjs', import.meta.url));
    const result = spawnSync(process.execPath, ['--import', pathToFileURL(preload).href, runner, action, '--env-file', config], {
      env: {...process.env, DASHBOARD_TEST_OUTPUT: output, K6_WEB_DASHBOARD: 'true', K6_WEB_DASHBOARD_PORT: '5665',
        K6_WEB_DASHBOARD_EXPORT: '/tmp/report.html', K6_UNAPPROVED_TEST_OPTION: 'must-not-leak'}, encoding: 'utf8',
    });
    assert.equal(result.status, 0, result.stderr);
    const seen = JSON.parse(readFileSync(output, 'utf8'));
    assert.equal(seen.args[0], action);
    assert.equal(seen.env.K6_UNAPPROVED_TEST_OPTION, undefined);
    assert.equal(seen.env.K6_WEB_DASHBOARD, action === 'run' ? 'true' : undefined);
    assert.equal(seen.env.K6_WEB_DASHBOARD_EXPORT, action === 'run' ? '/tmp/report.html' : undefined);
  } finally {
    assert.equal(dirname(resolve(directory)), resolve(tmpdir()));
    assert.ok(basename(directory).startsWith('ft-dashboard-env-'));
    rmSync(directory, {recursive: true, force: true});
  }
});
