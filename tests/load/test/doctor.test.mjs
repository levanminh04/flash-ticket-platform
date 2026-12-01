import test from 'node:test';
import {createHash} from 'node:crypto';
import {writePrivateJson} from '../state.mjs';
test('doctor validates UI proof against configured app origin while containment remains blocked',async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-doctor-ui-')),origin='https://flashticket.sondimid.cloud',sandboxOrigin='https://sandbox.vnpayment.vn';
 try{
  const values={K6_BASE_URL:origin,K6_WORKLOAD_MODE:'full-flow-browser',K6_FIXTURE_ID:'f',K6_MAX_LEVEL:'1',K6_BROWSER_ENABLED:'true',K6_BROWSER_PREALLOCATED_VUS:'1',K6_BROWSER_JOURNEY_RATE:'1',K6_BOOKING_PREALLOCATED_VUS:'1',K6_MAX_BUYERS:'1',K6_VNPAY_SANDBOX_ENABLED:'true',K6_TEST_EMAIL_ROUTE_CONFIRMED:'true',K6_JOURNEY_TIMEOUT_SECONDS:'60',K6_PAYMENT_POLL_INTERVAL_SECONDS:'2',K6_MAX_PAYMENT_POLL_ATTEMPTS:'30',K6_FULL_FLOW_DRAIN_SECONDS:'60'};
  await writeFile(join(root,'.env'),Object.entries(values).map(([key,value])=>`${key}=${value}`).join('\n'));
  const fixture=join(root,'test-results/k6/f'),contract={version:'test-v1',sandboxOrigin,appOrigin:origin,returnPath:'/api/v1/payments/vnpay/return',allowedOrigins:[sandboxOrigin],cardNumber:'#card',cardholder:'#holder',issueDate:'#issue',next:'#next',confirm:'#confirm'};
  await writePrivateJson(join(fixture,'vnpay-ui-contract.json'),contract);
  const contractHash=createHash('sha256').update(JSON.stringify(contract,null,2)).digest('hex');
  await writeFile(join(fixture,'evidence.md'),'local test data only');
  await writePrivateJson(join(fixture,'vnpay-ui-proof.json'),{scope:'vnpay-sandbox-ui',at:Date.now(),contractHash,contractVersion:contract.version,sandboxOrigin,appOrigin:origin,evidencePath:'evidence.md'});
  const result=await doctor(root,{exec:async()=>{throw Error('not needed');}});
  assert.equal(result.checks.includes('BROWSER_UI_UNVERIFIED'),false);assert.ok(result.checks.includes('BROWSER_NETWORK_CONTAINMENT_UNVERIFIED'));assert.equal(result.ready,false);
 }finally{await rm(root,{recursive:true,force:true});}
});
import assert from 'node:assert/strict';
import {mkdtemp,writeFile,rm} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {main} from '../cli.mjs';
import {doctor} from '../doctor.mjs';
test('doctor names full-flow protocol, email, generator and fixture blockers offline',async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-doctor-full-flow-')),output=[];
 try{
  await writeFile(join(root,'.env'),'K6_WORKLOAD_MODE=full-flow\nK6_VNPAY_SANDBOX_ENABLED=true\nK6_TEST_EMAIL_ROUTE_CONFIRMED=false\nK6_APP_ADMIN_PASSWORD=do-not-print-me\n');
  await main(['doctor'],{root,print:s=>output.push(s)});
  const report=JSON.parse(output[0]);assert.equal(report.ready,false);
  assert.ok(report.checks.includes('CHECKOUT_PROTOCOL_UNVERIFIED'));
  assert.ok(report.checks.includes('TEST_EMAIL_ROUTE_UNCONFIRMED'));
  assert.ok(report.checks.includes('GENERATOR_CALIBRATION_REQUIRED'));
  assert.ok(report.checks.includes('FULL_FLOW_FIXTURE_CAPACITY_UNVERIFIED'));
  assert.doesNotMatch(output.join(''),/do-not-print-me/);
 }finally{await rm(root,{recursive:true,force:true});}
});
test('full-flow doctor exits before k6, kubeconfig or observation checks while gates remain blocked',async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-doctor-offline-full-flow-'));let calls=0;
 try{
  const values={K6_FIXTURE_ID:'f',K6_RUN_ID:'r',K6_READ_PREALLOCATED_VUS:'2',K6_BOOKING_PREALLOCATED_VUS:'2',K6_MAX_TOTAL_SEATS:'1000',K6_MAX_BUYERS:'2',K6_MAX_PRIVATE_OUTPUT_MIB:'20',K6_KUBECONFIG_FILE:'not-a-real-kubeconfig',K6_KUBE_CONTEXT:'fixture',K6_NETWORK_ADAPTER:'fixture',K6_OIDC_ISSUER:'https://identity.example/realms/test',K6_OIDC_REDIRECT_URI:'https://flashticket.sondimid.cloud/callback',K6_VENUE_ID:'venue',K6_APPROVAL_FEE_RATE:'0.1',K6_SALE_STARTS_AT:'2030-01-01T00:00:00Z',K6_SALE_ENDS_AT:'2030-01-02T00:00:00Z',K6_EVENT_STARTS_AT:'2030-01-03T00:00:00Z',K6_EVENT_ENDS_AT:'2030-01-04T00:00:00Z',K6_PROVISION_CLIENT_ID:'client',K6_PROVISION_CLIENT_SECRET:'not-used',K6_ORGANIZER_USERNAME:'organizer',K6_ORGANIZER_PASSWORD:'not-used',K6_APP_ADMIN_USERNAME:'admin',K6_APP_ADMIN_PASSWORD:'not-used',K6_WORKLOAD_MODE:'full-flow',K6_VNPAY_SANDBOX_ENABLED:'true',K6_TEST_EMAIL_ROUTE_CONFIRMED:'true',K6_MAX_LEVEL:'7',K6_JOURNEY_TIMEOUT_SECONDS:'60',K6_PAYMENT_POLL_INTERVAL_SECONDS:'2',K6_MAX_PAYMENT_POLL_ATTEMPTS:'30',K6_FULL_FLOW_DRAIN_SECONDS:'60'};
  await writeFile(join(root,'.env'),Object.entries(values).map(([key,value])=>`${key}=${value}`).join('\n')+'\n');
  const result=await doctor(root,{exec:async()=>{calls++;return {stdout:'k6 v1.7.1'};},observe:async()=>{calls++;return {healthy:true};}});
  assert.equal(calls,0);assert.equal(result.ready,false);assert.ok(result.checks.includes('CHECKOUT_PROTOCOL_UNVERIFIED'));
 }finally{await rm(root,{recursive:true,force:true});}
});
test('browser doctor names runtime UI and calibration blockers without app calls',async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-doctor-browser-'));let observed=0;
 try{
  await writeFile(join(root,'.env'),'K6_WORKLOAD_MODE=full-flow-browser\nK6_VNPAY_SANDBOX_ENABLED=true\nK6_BROWSER_ENABLED=true\nK6_TEST_EMAIL_ROUTE_CONFIRMED=true\nK6_VNPAY_TEST_OTP=SECRET_SENTINEL\n');
  const result=await doctor(root,{exec:async()=>{throw Error('missing binary');},observe:async()=>{observed++;}});
  assert.equal(result.workloadVersion,'full-flow-browser-v1');assert.equal(result.ready,false);assert.equal(observed,0);
  for(const blocker of ['BROWSER_RUNTIME_UNAVAILABLE','BROWSER_UI_UNVERIFIED','BROWSER_CALIBRATION_REQUIRED'])assert.ok(result.checks.includes(blocker),blocker);
  assert.doesNotMatch(JSON.stringify(result),/SECRET_SENTINEL/);
 }finally{await rm(root,{recursive:true,force:true});}
});
test('doctor reports missing keys without network or revealing secret values',async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-doctor-'));const output=[];
 try{
  await writeFile(join(root,'.env'),'K6_APP_ADMIN_PASSWORD=do-not-print-me\n');
  await main(['doctor'],{root,print:s=>output.push(s)});
  const report=JSON.parse(output[0]);assert.equal(report.ready,false);
  assert.ok(report.missing.includes('K6_NETWORK_ADAPTER'));
  assert.doesNotMatch(output.join(''),/do-not-print-me/);
 }finally{await rm(root,{recursive:true,force:true});}
});
