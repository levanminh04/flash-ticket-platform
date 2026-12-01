import test from 'node:test';
import {buildBrowserHybridSmokeModel} from '../shared/model.js';
test('hybrid smoke scores actual full-run evidence without campaign steady rate gates',()=>{
 const model=buildBrowserHybridSmokeModel({runId:'r'}),epoch=100000;
 const lifecycle=Array.from({length:3},(_,iterationIndex)=>[
 {type:'journey_started',workloadVersion:model.workloadVersion,iterationIndex,startedAt:epoch+iterationIndex*1000},
 {type:'transaction_completed',workloadVersion:model.workloadVersion,iterationIndex,orderId:`o${iterationIndex}`,attemptId:`a${iterationIndex}`,seatId:`s${iterationIndex}`,startedAt:epoch+iterationIndex*1000,endedAt:epoch+iterationIndex*1000+500,duration:500},
 ]).flat();
 const buckets=['read','booking'].map(kind=>({kind,lane:kind==='read'?'protocol':'api',phase:'ramp_initial',second:100,endpoint:kind,started:3,succeeded:3,errors:0,errorSamples:3,sampled:3,drops:0,latencies:[10]}));
 const result=aggregateRun(model,buckets,lifecycle,[{healthy:true}],{read:epoch,booking:epoch});
 assert.equal(result.status,'PASS',JSON.stringify(result.reasons));assert.equal(result.browser.completed,3);assert.equal(result.browser.offeredRate,null);
 assert.equal(result.browser.completedSteadyPerSecond,null);
});
import assert from 'node:assert/strict';
import { aggregateRun } from '../report.mjs';
import { buildRunModel,buildFullFlowModel,buildBrowserHybridModel } from '../shared/model.js';
import {selectedRunModel} from '../recovery.mjs';
test('smoke report uses its six-second interval instead of capacity steady timestamps',()=>{
 const model=selectedRunModel({runId:'r',recoveryRun:'smoke'}),epoch=Date.parse('2030-01-01T00:00:00Z');
 const bucket={kind:'read',second:epoch/1000+2,phase:'ramp_initial',endpoint:'list',started:1,succeeded:1,errors:0,errorSamples:1,sampled:1,drops:0,latencies:[1]};
 const result=aggregateRun(model,[bucket],[],[],{read:epoch,booking:epoch});
 assert.equal(result.overlapSeconds,6);assert.equal(result.phaseStats.read.started,1);assert.equal(result.phaseStats.read.measuredSeconds,6);
 assert.ok(!result.reasons.includes('WORKER_CLOCK_OR_OVERLAP_INVALID'));
 assert.ok(!result.reasons.includes('READ_RATE_NOT_REACHED'));
});
test('late completion remains in cohort but is excluded from steady completed throughput',()=>{
 const model=buildRunModel({runId:'r',maxLevel:9},9),epoch=Date.parse('2030-01-01T00:00:00Z');
 const lifecycle=[{type:'outcome',runId:model.runId,startedAt:epoch+80000,endedAt:epoch+145000,outcome:'success',orderId:'order',seatId:'seat'}];
 const result=aggregateRun(model,[],lifecycle,[],{read:epoch,booking:epoch});
 assert.equal(result.completedSteady.booking,0);assert.equal(result.cohortSteady.booking,1);assert.notEqual(result.status,'PASS');
});
test('one populated second cannot stand in for the entire steady window',()=>{
 const model=buildRunModel({runId:'r',maxLevel:9},9),epoch=Date.parse('2030-01-01T00:00:00Z');
 const bucket={kind:'read',second:epoch/1000+81,phase:'steady',endpoint:'list',started:10000,succeeded:10000,errors:0,errorSamples:10000,sampled:100,drops:0,latencies:[1]};
 const r=aggregateRun(model,[bucket],[],[{healthy:true}],{read:epoch,booking:epoch});
 assert.equal(r.phaseStats.read.measuredSeconds,30);
 assert.equal(r.phaseStats.read.startedPerSecond,10000/30);
 assert.ok(r.reasons.includes('READ_RATE_NOT_REACHED'));
});
test('full-flow report separates starts, milestones, completion time and steady-start cohort',()=>{
 const model=buildFullFlowModel({runId:'r',maxLevel:7},7),epoch=Date.parse('2030-01-01T00:00:00Z');
 const lifecycle=[
  {type:'journey_started',runId:model.runId,workloadVersion:'full-flow-v1',iterationIndex:0,startedAt:epoch+81000},
  {type:'booking_accepted',runId:model.runId,workloadVersion:'full-flow-v1',iterationIndex:0,orderId:'order-1',startedAt:epoch+82000},
  {type:'payment_attempt_started',runId:model.runId,workloadVersion:'full-flow-v1',iterationIndex:0,orderId:'order-1',startedAt:epoch+83000},
  {type:'payment_confirmed',runId:model.runId,workloadVersion:'full-flow-v1',iterationIndex:0,orderId:'order-1',startedAt:epoch+130000},
  {type:'transaction_completed',runId:model.runId,workloadVersion:'full-flow-v1',iterationIndex:0,orderId:'order-1',startedAt:epoch+81000,endedAt:epoch+145000,duration:64000},
 ];
 const result=aggregateRun(model,[],lifecycle,[{healthy:true}],{read:epoch,booking:epoch});
 assert.equal(result.workloadVersion,'full-flow-v1');
 assert.equal(result.fullFlow.starts,1);assert.equal(result.fullFlow.bookingAccepted,1);
 assert.equal(result.fullFlow.paymentAttemptsStarted,1);assert.equal(result.fullFlow.paymentsConfirmed,1);
 assert.equal(result.fullFlow.completed,1);assert.equal(result.fullFlow.completedSteady,0);
 assert.equal(result.fullFlow.steadyStartCohort.started,1);assert.equal(result.fullFlow.steadyStartCohort.completed,1);
 assert.equal(result.fullFlow.backlog,0);assert.equal(result.fullFlow.p95JourneyLatency,64000);
});
test('full-flow duplicate order completion is invalid and not extra throughput',()=>{
 const model=buildFullFlowModel({runId:'r',maxLevel:7},1),epoch=Date.parse('2030-01-01T00:00:00Z');
 const record={type:'transaction_completed',runId:model.runId,workloadVersion:'full-flow-v1',iterationIndex:0,orderId:'same',seatId:'same',startedAt:epoch+81000,endedAt:epoch+82000,duration:1000};
 const result=aggregateRun(model,[],[{...record},{...record,iterationIndex:1}],[{healthy:true}],{read:epoch,booking:epoch});
 assert.equal(result.fullFlow.completed,1);assert.ok(result.reasons.includes('DUPLICATE_FULL_FLOW_COMPLETION'));
 assert.notEqual(result.status,'PASS');
});
test('unknown drop counters invalidate a run instead of becoming zero or NaN',()=>{
 const model=buildRunModel({runId:'r',maxLevel:9},9),epoch=Date.parse('2030-01-01T00:00:00Z');
 const buckets=['read','booking'].map(kind=>({kind,second:epoch/1000+85,phase:'steady',endpoint:kind==='read'?'list':'booking',started:model[kind==='read'?'readRate':'bookingRate']*30,succeeded:model[kind==='read'?'readRate':'bookingRate']*30,errors:0,errorSamples:1,sampled:kind==='read'?1:0,latencies:[1]}));
 const outcome={type:'outcome',runId:model.runId,startedAt:epoch+81000,endedAt:epoch+82000,outcome:'success',orderId:'order',seatId:'seat'};
 const result=aggregateRun(model,buckets,[outcome],[{healthy:true}],{read:epoch,booking:epoch});
 assert.ok(result.reasons.includes('DROPS_UNKNOWN'));assert.equal(result.drops,null);assert.notEqual(result.status,'PASS');
});
test('unhealthy or incomplete observation evidence makes report invalid',()=>{
 const model=buildRunModel({runId:'r',maxLevel:9},9),epoch=Date.parse('2030-01-01T00:00:00Z');
 const result=aggregateRun(model,[],[{type:'outcome',runId:model.runId,startedAt:epoch+81000,endedAt:epoch+82000,outcome:'success',orderId:'order',seatId:'seat'}],[{healthy:false}],{read:epoch,booking:epoch});
 assert.equal(result.observationValid,false);assert.ok(result.reasons.includes('OBSERVATION_INVALID'));assert.notEqual(result.status,'PASS');
});
test('duplicate accepted order or seat is an invariant failure, not extra throughput',()=>{
 const model=buildRunModel({runId:'r',maxLevel:9},9),epoch=Date.now();
 const record={type:'outcome',runId:model.runId,startedAt:epoch+81000,endedAt:epoch+82000,outcome:'success',orderId:'same',seatId:'same'};
 const result=aggregateRun(model,[],[record,{...record,iterationIndex:2}],[],{read:epoch,booking:epoch});
 assert.ok(result.reasons.includes('DUPLICATE_HOLD'));assert.notEqual(result.status,'PASS');
});
test('browser report separates journey starts, UI milestones, verified completion and drain',()=>{
 const model=buildBrowserHybridModel({runId:'r',maxLevel:7,browser:{rate:2,vus:1}},1),epoch=Date.parse('2030-01-01T00:00:00Z');
 const lifecycle=[
  {type:'journey_started',lane:'browser',runId:model.runId,workloadVersion:'full-flow-browser-v1',iterationIndex:0,buyerIndex:0,startedAt:epoch+81000},
  {type:'booking_started',lane:'api',runId:model.runId,workloadVersion:'full-flow-browser-v1',iterationIndex:0,buyerIndex:0,startedAt:epoch+82000},
  {type:'browser_ui_started',lane:'browser',runId:model.runId,workloadVersion:'full-flow-browser-v1',iterationIndex:0,buyerIndex:0,startedAt:epoch+83000},
  {type:'browser_ui_finished',lane:'browser',runId:model.runId,workloadVersion:'full-flow-browser-v1',iterationIndex:0,buyerIndex:0,startedAt:epoch+83000,endedAt:epoch+84000},
  {type:'transaction_completed',lane:'browser',runId:model.runId,workloadVersion:'full-flow-browser-v1',iterationIndex:0,buyerIndex:0,orderId:'order-1',attemptId:'attempt-1',seatId:'seat-1',startedAt:epoch+81000,endedAt:epoch+145000,duration:64000},
  {type:'journey_started',lane:'browser',runId:model.runId,workloadVersion:'full-flow-browser-v1',iterationIndex:1,buyerIndex:0,startedAt:epoch+171000},
  {type:'journey_ambiguous',lane:'browser',runId:model.runId,workloadVersion:'full-flow-browser-v1',iterationIndex:1,buyerIndex:0,orderId:'order-2',attemptId:'attempt-2',startedAt:epoch+171000,endedAt:epoch+181000,duration:10000},
 ];
 const result=aggregateRun(model,[],lifecycle,[{healthy:true}],{read:epoch,booking:epoch});
 assert.equal(result.protocol,'api-first-browser-hybrid');assert.equal(result.browser.offeredRate,2);assert.equal(result.browser.vus,1);
 assert.equal(result.browser.starts,2);assert.equal(result.browser.completed,1);assert.equal(result.browser.ambiguous,1);
 assert.equal(result.browser.completedSteadyPerSecond,0);assert.equal(result.browser.steadyStartCohort.started,1);
 assert.equal(result.browser.steadyStartCohort.completed,1);assert.equal(result.browser.steadyStartCohort.unresolved,0);
 assert.equal(result.browser.p95UiLatency,1000);assert.equal(result.browser.p95JourneyLatency,64000);
 assert.equal(result.browser.backlog,0);
});
test('browser return and UI finish are not payment completion',()=>{
 const model=buildBrowserHybridModel({runId:'r-ui-only',maxLevel:7,browser:{rate:1,vus:1}},1),epoch=Date.parse('2030-01-01T00:00:00Z');
 const lifecycle=[
  {type:'journey_started',lane:'browser',runId:model.runId,workloadVersion:'full-flow-browser-v1',iterationIndex:0,buyerIndex:0,startedAt:epoch+81000},
  {type:'browser_ui_finished',lane:'browser',runId:model.runId,workloadVersion:'full-flow-browser-v1',iterationIndex:0,buyerIndex:0,startedAt:epoch+82000,endedAt:epoch+83000},
 ];
 const result=aggregateRun(model,[],lifecycle,[{healthy:true}],{read:epoch,booking:epoch});
 assert.equal(result.browser.completed,0);assert.equal(result.browser.backlog,1);
 assert.equal(result.browser.steadyStartCohort.completed,0);assert.equal(result.browser.steadyStartCohort.unresolved,1);
});
test('different browser orders cannot count the same payment attempt twice',()=>{
 const model=buildBrowserHybridModel({runId:'r',maxLevel:1,browser:{rate:1,vus:1}},1),epoch=100000;
 const records=[0,1].flatMap(iterationIndex=>[{type:'journey_started',workloadVersion:model.workloadVersion,iterationIndex,startedAt:epoch+81000},{type:'transaction_completed',workloadVersion:model.workloadVersion,iterationIndex,orderId:`order-${iterationIndex}`,seatId:`seat-${iterationIndex}`,attemptId:'same-attempt',startedAt:epoch+81000,endedAt:epoch+82000,duration:1000}]);
 const result=aggregateRun(model,[],records,[{healthy:true}],{read:epoch,booking:epoch});
 assert.equal(result.browser.completed,1);assert.ok(result.reasons.includes('DUPLICATE_BROWSER_COMPLETION'));assert.equal(result.status,'INVALID');
});
test('duplicate browser terminal identity is an invariant failure',()=>{
 const model=buildBrowserHybridModel({runId:'r-duplicate',maxLevel:7,browser:{rate:1,vus:1}},1),epoch=Date.parse('2030-01-01T00:00:00Z');
 const started={type:'journey_started',lane:'browser',runId:model.runId,workloadVersion:'full-flow-browser-v1',iterationIndex:0,buyerIndex:0,startedAt:epoch+81000};
 const completed={type:'transaction_completed',lane:'browser',runId:model.runId,workloadVersion:'full-flow-browser-v1',iterationIndex:0,buyerIndex:0,orderId:'order-1',attemptId:'attempt-1',seatId:'seat-1',startedAt:epoch+81000,endedAt:epoch+82000,duration:1000};
 const result=aggregateRun(model,[],[started,{...started},{...completed},{...completed,iterationIndex:1}],[{healthy:true}],{read:epoch,booking:epoch});
 assert.ok(result.reasons.includes('DUPLICATE_BROWSER_START'));
 assert.ok(result.reasons.includes('DUPLICATE_BROWSER_COMPLETION'));
 assert.notEqual(result.status,'PASS');
});
