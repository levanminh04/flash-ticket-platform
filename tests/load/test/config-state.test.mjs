import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile, readFile, rm, symlink } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { readConfig, workerConfig } from '../config.mjs';
import { writePrivateJson, appendJournal, withRunLock, redact } from '../state.mjs';

test('full-flow config requires explicit sandbox enable and approved journey budgets', async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-full-config-'));
 const base='K6_BASE_URL=https://flashticket.sondimid.cloud\nK6_WORKLOAD_MODE=full-flow\nK6_RUN_ID=run\nK6_MAX_LEVEL=7\n';
 try {
  await writeFile(join(root,'.env'),base+'K6_VNPAY_SANDBOX_ENABLED=false\n');
  await assert.rejects(readConfig(root,'plan'),/FULL_FLOW_SANDBOX_REQUIRED/);
  await writeFile(join(root,'.env'),base+'K6_VNPAY_SANDBOX_ENABLED=true\nK6_JOURNEY_TIMEOUT_SECONDS=60\nK6_PAYMENT_POLL_INTERVAL_SECONDS=2\nK6_FULL_FLOW_DRAIN_SECONDS=60\n');
  await assert.rejects(readConfig(root,'plan'),/MISSING_CONFIG:.*K6_MAX_PAYMENT_POLL_ATTEMPTS/);
  const budgets={K6_JOURNEY_TIMEOUT_SECONDS:'60',K6_PAYMENT_POLL_INTERVAL_SECONDS:'2',K6_MAX_PAYMENT_POLL_ATTEMPTS:'30',K6_FULL_FLOW_DRAIN_SECONDS:'60'};
  for(const [key,value] of [['K6_JOURNEY_TIMEOUT_SECONDS','61'],['K6_PAYMENT_POLL_INTERVAL_SECONDS','3'],['K6_MAX_PAYMENT_POLL_ATTEMPTS','31'],['K6_FULL_FLOW_DRAIN_SECONDS','30']]){
   const invalid={...budgets,[key]:value};
   await writeFile(join(root,'.env'),base+'K6_VNPAY_SANDBOX_ENABLED=true\n'+Object.entries(invalid).map(([k,v])=>`${k}=${v}`).join('\n')+'\n');
   await assert.rejects(readConfig(root,'plan'),/JOURNEY_BUDGET_NOT_APPROVED/);
  }
  await writeFile(join(root,'.env'),base+'K6_VNPAY_SANDBOX_ENABLED=true\nK6_JOURNEY_TIMEOUT_SECONDS=60\nK6_PAYMENT_POLL_INTERVAL_SECONDS=2\nK6_MAX_PAYMENT_POLL_ATTEMPTS=30\nK6_FULL_FLOW_DRAIN_SECONDS=60\nK6_TEST_EMAIL_ROUTE_CONFIRMED=false\n');
  const config=await readConfig(root,'plan');
  assert.equal(config.workload,'full-flow');
  assert.deepEqual(config.journey,{deadlineSeconds:60,pollIntervalSeconds:2,maxPollAttempts:30,drainSeconds:60,emailRouteConfirmed:false});
 } finally { await rm(root,{recursive:true,force:true}); }
});
test('root env wins over ambient variables and worker projection excludes secrets', async () => {
 const root=await mkdtemp(join(tmpdir(),'k6-config-'));
 try {
  await writeFile(join(root,'.env'),'K6_BASE_URL=https://flashticket.sondimid.cloud\nK6_FIXTURE_ID=fixture\nK6_RUN_ID=run\nK6_MAX_LEVEL=9\nK6_PROVISION_CLIENT_SECRET=fixture-secret\n');
  process.env.K6_BASE_URL='https://foreign.invalid';
  const c=await readConfig(root,'plan');
  assert.equal(c.baseUrl,'https://flashticket.sondimid.cloud');
  assert.doesNotMatch(JSON.stringify(workerConfig(c,{},[],'')),/fixture-secret|PROVISION/);
  await writeFile(join(root,'.env'),'K6_BASE_URL=https://foreign.invalid\n');
  await assert.rejects(readConfig(root,'plan'),/TARGET/);
 } finally { delete process.env.K6_BASE_URL; await rm(root,{recursive:true,force:true}); }
});
test('missing operational budgets fail closed without exposing credentials', async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-missing-'));
 try {
  await writeFile(join(root,'.env'),'K6_BASE_URL=https://flashticket.sondimid.cloud\nK6_ENABLE_PROD_LOAD=true\nK6_APP_ADMIN_PASSWORD=fixture-password\n');
  await assert.rejects(readConfig(root,'run'),e=> /K6_/.test(e.message)&&!e.message.includes('fixture-password'));
 } finally { await rm(root,{recursive:true,force:true}); }
});
test('read sampling and VU counts cannot be fractional or bypass the approved sample rate',async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-limits-'));
 try {
  for(const line of ['K6_READ_CONTENT_SAMPLE_EVERY=1000','K6_READ_PREALLOCATED_VUS=1.5','K6_MAX_BUYERS=0.5']){
   await writeFile(join(root,'.env'),'K6_BASE_URL=https://flashticket.sondimid.cloud\n'+line+'\n');
   await assert.rejects(readConfig(root,'plan'),/INVALID_CONFIG|SAMPLING/);
  }
 }finally{await rm(root,{recursive:true,force:true});}
});
test('a dead launcher lock can be recovered, malformed locks stay closed',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-dead-lock-'));const path=join(dir,'run.lock');
 try{
  await writeFile(path,'2147483647');
  assert.equal(await withRunLock(path,async()=>42),42);
  await writeFile(path,'not-a-pid');
  await assert.rejects(withRunLock(path,async()=>{}),/LOCK/);
 }finally{await rm(dir,{recursive:true,force:true});}
});
test('journal is durable, secrets redacted and concurrent lock cannot steal ownership',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-state-'));
 try {
  const p=join(dir,'state.json'); await writePrivateJson(p,{value:1});
  assert.equal(JSON.parse(await readFile(p,'utf8')).value,1);
  await appendJournal(join(dir,'journal.ndjson'),{step:'sent',accessToken:'fixture-token',password:'fixture-password'});
  assert.doesNotMatch(await readFile(join(dir,'journal.ndjson'),'utf8'),/fixture-token|fixture-password/);
  await withRunLock(join(dir,'run.lock'),async()=>{
   await assert.rejects(withRunLock(join(dir,'run.lock'),async()=>{}),/LOCKED/);
  });
  assert.equal(redact({refreshToken:'x'}).refreshToken,'[REDACTED]');
 } finally {await rm(dir,{recursive:true,force:true});}
});

test('redaction removes provider URL card and OTP values recursively',()=>{
 const safe=redact({paymentUrl:'SIGNED_SENTINEL',nested:{cardNumber:'CARD_SENTINEL',cardholder:'HOLDER_SENTINEL',issueDate:'DATE_SENTINEL',otp:'OTP_SENTINEL'},amount:'1000'});
 assert.doesNotMatch(JSON.stringify(safe),/SIGNED_SENTINEL|CARD_SENTINEL|HOLDER_SENTINEL|DATE_SENTINEL|OTP_SENTINEL/);
 assert.equal(safe.amount,'1000');
});

test('browser hybrid requires explicit sandbox, email and bounded browser budgets',async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-browser-config-'));
 const base={K6_BASE_URL:'https://flashticket.sondimid.cloud',K6_RUN_ID:'run',K6_MAX_LEVEL:'7',K6_WORKLOAD_MODE:'full-flow-browser',K6_VNPAY_SANDBOX_ENABLED:'true',K6_JOURNEY_TIMEOUT_SECONDS:'60',K6_PAYMENT_POLL_INTERVAL_SECONDS:'2',K6_MAX_PAYMENT_POLL_ATTEMPTS:'30',K6_FULL_FLOW_DRAIN_SECONDS:'60',K6_TEST_EMAIL_ROUTE_CONFIRMED:'true',K6_BROWSER_ENABLED:'true',K6_BROWSER_PREALLOCATED_VUS:'1',K6_BROWSER_JOURNEY_RATE:'2',K6_BOOKING_PREALLOCATED_VUS:'2',K6_MAX_BUYERS:'2',K6_VNPAY_TEST_CARD_NUMBER:'SENTINEL_CARD',K6_VNPAY_TEST_CARDHOLDER:'SENTINEL_HOLDER',K6_VNPAY_TEST_ISSUE_DATE:'SENTINEL_DATE',K6_VNPAY_TEST_OTP:'SENTINEL_OTP'};
 const text=values=>Object.entries(values).map(([key,value])=>`${key}=${value}`).join('\n')+'\n';
 try{
  const missingBrowser={...base};delete missingBrowser.K6_BROWSER_PREALLOCATED_VUS;delete missingBrowser.K6_BROWSER_JOURNEY_RATE;
  await writeFile(join(root,'.env'),text(missingBrowser));
  await assert.rejects(readConfig(root,'plan'),/MISSING_CONFIG:.*K6_BROWSER_PREALLOCATED_VUS.*K6_BROWSER_JOURNEY_RATE/);
  for(const [patch,expected] of [
   [{K6_VNPAY_SANDBOX_ENABLED:'false'},/FULL_FLOW_SANDBOX_REQUIRED/],
   [{K6_TEST_EMAIL_ROUTE_CONFIRMED:'false'},/TEST_EMAIL_ROUTE_UNCONFIRMED/],
   [{K6_BROWSER_PREALLOCATED_VUS:'1.5'},/BROWSER_VU_BUDGET_INVALID/],
   [{K6_BROWSER_PREALLOCATED_VUS:'3'},/BROWSER_VU_BUDGET_INVALID/],
   [{K6_BROWSER_JOURNEY_RATE:'0'},/BROWSER_RATE_INVALID/],
   [{K6_BROWSER_JOURNEY_RATE:'1.5'},/BROWSER_RATE_INVALID/],
   [{K6_BROWSER_JOURNEY_RATE:'501'},/BROWSER_RATE_INVALID/],
   [{K6_BROWSER_ENABLED:'false'},/BROWSER_LANE_DISABLED/],
  ]){
   await writeFile(join(root,'.env'),text({...base,...patch}));
   await assert.rejects(readConfig(root,'plan'),error=>expected.test(error.message)&&!error.message.includes('SENTINEL_'));
  }
  await writeFile(join(root,'.env'),text(base));
  const config=await readConfig(root,'plan');
  assert.deepEqual(config.browser,{enabled:true,vus:1,rate:2,executablePath:undefined});
  assert.deepEqual(config.providerInput,{cardNumber:'SENTINEL_CARD',cardholder:'SENTINEL_HOLDER',issueDate:'SENTINEL_DATE',otp:'SENTINEL_OTP'});
  assert.doesNotMatch(JSON.stringify(workerConfig(config,{},[],'')),/SENTINEL_/);
 }finally{await rm(root,{recursive:true,force:true});}
});
