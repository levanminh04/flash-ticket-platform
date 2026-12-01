import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp,writeFile,rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { main } from '../cli.mjs';
import * as cli from '../cli.mjs';
test('measured browser run uses configured workload and preserves unconfirmed stop',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-measured-')),stops=[];
 try{
  let resolveDone;const done=new Promise(resolve=>{resolveDone=resolve;});
  const accumulator={buckets:new Map(),epochs:{},observations:[],lifecycle:[{type:'booking_outcome',duration:1}]};
  const pair={done,accumulator,releasedAt:Date.now(),workers:[{closed:true}]};
  const result=await cli.runMeasured({workload:'full-flow-browser',limits:{maxOutputMiB:20},observation:{intervalSeconds:1}},{dir},{runId:'r',totalSeconds:140,graceSeconds:60},{},{
   start:async()=>pair,stop:async(p,reason)=>{stops.push(reason);},observe:async()=>{resolveDone({accumulator,workersStopped:false,browserProcessesStopped:false});return {};},observationGate:()=>({allowed:true}),waitImpl:async()=>{},
  });
  assert.deepEqual(stops,[]);assert.equal(result.workersStopped,false);
 }finally{await rm(dir,{recursive:true,force:true});}
});
import { smokeModel } from '../cli.mjs';
import {writePrivateJson} from '../state.mjs';
import {readFile} from 'node:fs/promises';
test('browser cleanup cannot trust k6 exit or saved workersStopped without Chromium proof',async()=>{
 const fixture=await mkdtemp(join(tmpdir(),'k6-cleanup-browser-'));const dir=join(fixture,'runs','r');
 try{
  await writePrivateJson(join(dir,'booking-config.json'),{model:{runId:'r',workloadVersion:'full-flow-browser-v1'}});
  await assert.rejects(cli.cleanupState({paths:{fixture}},'r',{workersStopped:true}),/BROWSER_PROCESSES_NOT_CONFIRMED_STOPPED/);
 }finally{await rm(fixture,{recursive:true,force:true});}
});
test('report reconstructs a crash checkpoint and never calls it a successful run',async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-crash-report-'));const output=[];
 try{
  await writeFile(join(root,'.env'),'K6_FIXTURE_ID=f\nK6_RUN_ID=r\nK6_MAX_LEVEL=1\nK6_RECOVERY_RUN=smoke\n');
  const dir=join(root,'test-results/k6/f/runs/r-smoke');
  await writePrivateJson(join(dir,'checkpoint.json'),{buckets:[],epochs:{},observations:[],aborted:true,reason:'INCOMPLETE_CRASH_CHECKPOINT'});
  await writeFile(join(dir,'lifecycle.ndjson'),'');
  await main(['report'],{root,print:s=>output.push(s)});
  const paths=JSON.parse(output[0]);const report=JSON.parse(await readFile(paths.jsonPath,'utf8'));
  assert.equal(report.status,'ABORTED');assert.ok(report.reasons.includes('INCOMPLETE_CRASH_CHECKPOINT'));
 }finally{await rm(root,{recursive:true,force:true});}
});
test('smoke stays at one request per second with finite intent budget',()=>{
 const model=smokeModel({runId:'campaign'});
 assert.equal(model.readRate,1);assert.equal(model.bookingRate,1);assert.equal(model.startRate,0);
 assert.equal(model.totalSeconds,6);assert.equal(model.bookingIntentBound,4);
 assert.ok(model.stagesBooking.every(s=>s.target<=1));assert.equal(model.runId,'campaign-smoke');
});
test('full-flow plan selects a distinct profile and keeps mutation gates closed',async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-full-plan-')),output=[];
 try{
  await writeFile(join(root,'.env'),'K6_FIXTURE_ID=f\nK6_RUN_ID=r\nK6_MAX_LEVEL=7\nK6_WORKLOAD_MODE=full-flow\nK6_VNPAY_SANDBOX_ENABLED=true\nK6_JOURNEY_TIMEOUT_SECONDS=60\nK6_PAYMENT_POLL_INTERVAL_SECONDS=2\nK6_MAX_PAYMENT_POLL_ATTEMPTS=30\nK6_FULL_FLOW_DRAIN_SECONDS=60\nK6_ENABLE_PROD_LOAD=false\nK6_ENABLE_PROD_WRITES=false\n');
  await main(['plan'],{root,print:s=>output.push(s)});
  const plan=JSON.parse(output[0]);assert.equal(plan.workloadVersion,'full-flow-v1');assert.equal(plan.levels[6].bookingRate,500);
  assert.equal(plan.loadEnabled,false);assert.equal(plan.writesEnabled,false);
 }finally{await rm(root,{recursive:true,force:true});}
});
test('browser CLI plan is API-first offline with separate offered browser rate',async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-browser-plan-')),output=[];
 try{
  await writeFile(join(root,'.env'),'K6_FIXTURE_ID=f\nK6_RUN_ID=r\nK6_MAX_LEVEL=7\nK6_WORKLOAD_MODE=full-flow-browser\nK6_VNPAY_SANDBOX_ENABLED=true\nK6_TEST_EMAIL_ROUTE_CONFIRMED=true\nK6_JOURNEY_TIMEOUT_SECONDS=60\nK6_PAYMENT_POLL_INTERVAL_SECONDS=2\nK6_MAX_PAYMENT_POLL_ATTEMPTS=30\nK6_FULL_FLOW_DRAIN_SECONDS=60\nK6_BROWSER_ENABLED=true\nK6_BROWSER_PREALLOCATED_VUS=1\nK6_BROWSER_JOURNEY_RATE=2\nK6_BOOKING_PREALLOCATED_VUS=2\nK6_MAX_BUYERS=2\n');
  await main(['plan'],{root,print:s=>output.push(s)});
  const plan=JSON.parse(output[0]);assert.equal(plan.workloadVersion,'full-flow-browser-v1');assert.equal(plan.protocol,'api-first-browser-hybrid');
  assert.equal(plan.levels[6].readRate,5000);assert.equal(plan.levels[6].bookingRate,2);assert.equal(plan.levels[6].browserVUs,1);
  assert.equal(plan.smoke.bookingIntentBound,3);assert.equal(plan.smoke.workloadVersion,'full-flow-browser-v1');
 }finally{await rm(root,{recursive:true,force:true});}
});
test('plan is offline and never prints secret values',async()=>{
 const root=await mkdtemp(join(tmpdir(),'k6-cli-'));const output=[];
 try{
  await writeFile(join(root,'.env'),'K6_BASE_URL=https://flashticket.sondimid.cloud\nK6_MAX_LEVEL=9\nK6_RUN_ID=run\nK6_APP_ADMIN_PASSWORD=fixture-admin-secret\n');
  await main(['plan'],{root,print:s=>output.push(s)});
  assert.match(output.join('\n'),/75225/);assert.doesNotMatch(output.join('\n'),/fixture-admin-secret/);
  await assert.rejects(main(['run','--rate=100000'],{root}),/CLI_ARGUMENTS/);
 }finally{await rm(root,{recursive:true,force:true});}
});
