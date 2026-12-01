import test from 'node:test';
import assert from 'node:assert/strict';
import { performBooking,performRead,workerOptions } from '../shared/actions.js';
import { buildRunModel,buildFullFlowModel,buildBrowserHybridModel } from '../shared/model.js';
const id='00000000-0000-4000-8000-000000000001';
const intent={runId:'run-l1',iterationIndex:0,eventIndex:0,eventId:id,sectorId:id,ticketTypeId:id,seatId:id,key:id};
const session={subject:'buyer',email:'buyer@example.invalid',accessToken:'token',expiresAt:Date.now()+600000};
const c={baseUrl:'https://flashticket.sondimid.cloud',requestTimeoutSeconds:10,sampleEvery:100,model:buildRunModel({runId:'run',maxLevel:9},1),limits:{readVUs:2,bookingVUs:2}};
test('browser smoke options use exactly three shared iterations and one VU per engine',()=>{
 const model={workloadVersion:'full-flow-browser-v1',runId:'r-fb-smoke',level:0,startRate:0,maxJourneys:3,readRate:null,bookingRate:null,totalSeconds:180,graceSeconds:60};
 const config={...c,offline:true,baseUrl:'http://127.0.0.1:18090',workload:'full-flow-browser',model,browser:{enabled:true,vus:2,rate:2},limits:{readVUs:2,bookingVUs:2}};
 for(const kind of ['read','booking']){
  const option=Object.values(workerOptions(config,kind).scenarios)[0];
  assert.equal(option.executor,'shared-iterations');assert.equal(option.vus,1);assert.equal(option.iterations,3);assert.equal(option.maxDuration,'180s');assert.equal(option.gracefulStop,'60s');
  assert.equal(option.preAllocatedVUs,undefined);assert.equal(option.stages,undefined);
 }
});
test('one booking iteration sends only one hold POST and preserves key',()=>{
 const calls=[],events=[];
 const r=performBooking({config:c,intent,session,elapsedMs:80000,emit:(...e)=>events.push(e),request:(method,url,body,params)=>{
  calls.push({method,url,body:JSON.parse(body),params});return {status:201,body:JSON.stringify({orderId:id,eventId:id,state:'PENDING_PAYMENT',expiresAt:'2030-01-01T00:00:00Z',items:[{sectorId:id,ticketTypeId:id,quantity:1,seats:[{seatId:id}]}]}),timings:{duration:20}};
 }});
 assert.equal(calls.length,1);assert.equal(calls[0].method,'POST');assert.equal(calls[0].url,c.baseUrl+'/api/v1/orders');
 assert.deepEqual(calls[0].body.selection.seatIds,[id]);assert.equal(calls[0].params.headers['Idempotency-Key'],id);
 assert.equal(r.outcome.kind,'success');assert.equal(events[0][0],'started');assert.equal(events.at(-1)[0],'finished');
});
test('expired buyer fails before sending an order',()=>{
 assert.throws(()=>performBooking({config:c,intent,session:{...session,expiresAt:0},elapsedMs:0,request:()=>{throw Error('should not call');},emit:()=>{}}),/TOKEN/);
});
test('arrival options ramp both workers and cannot dynamically grow VUs',()=>{
 const o=workerOptions(c,'booking');assert.equal(o.scenarios.booking.executor,'ramping-arrival-rate');
 assert.equal(o.scenarios.booking.startRate,0);assert.equal(o.scenarios.booking.maxVUs,2);assert.equal(o.scenarios.booking.preAllocatedVUs,2);
 assert.equal(o.scenarios.booking.stages.at(-1).target,0);
});
test('full-flow schedules no new journeys after ramp-down and allows at most 60s drain',()=>{
 const model=buildFullFlowModel({runId:'run',maxLevel:7},7),config={...c,workload:'full-flow',checkoutProtocolVerified:true,model,limits:{readVUs:2,bookingVUs:2}};
 const options=workerOptions(config,'booking').scenarios.booking;
 assert.equal(options.gracefulStop,'60s');
 assert.equal(options.stages.at(-1).target,0);
 assert.equal(options.stages.reduce((seconds,stage)=>seconds+Number(stage.duration.slice(0,-1)),0),140);
});
test('production browser profile cannot launch before full network containment is verified',()=>{
 const model=buildBrowserHybridModel({runId:'r',maxLevel:1,browser:{rate:1,vus:1}},1);
 assert.throws(()=>workerOptions({...c,workload:'full-flow-browser',model,browser:{enabled:true,vus:1,rate:1},limits:{readVUs:1,bookingVUs:1}},'booking'),/BROWSER_NETWORK_CONTAINMENT_UNVERIFIED/);
});
test('browser hybrid selects a bounded Chromium scenario without changing the legacy full-flow guard',()=>{
 const model=buildBrowserHybridModel({runId:'run',maxLevel:7,browser:{rate:2}},1);
 const config={...c,offline:true,baseUrl:'http://127.0.0.1:18090',workload:'full-flow-browser',model,browser:{enabled:true,vus:1,rate:2},limits:{readVUs:2,bookingVUs:1}};
 const options=workerOptions(config,'booking');
 assert.deepEqual(Object.keys(options.scenarios),['browser']);
 assert.equal(options.scenarios.browser.executor,'ramping-arrival-rate');
 assert.equal(options.scenarios.browser.exec,'browserJourney');
 assert.equal(options.scenarios.browser.preAllocatedVUs,1);
 assert.equal(options.scenarios.browser.maxVUs,1);
 assert.equal(options.scenarios.browser.options,undefined);
 assert.equal(options.browser,undefined);
 assert.equal(options.scenarios.browser.gracefulStop,'60s');
 assert.throws(()=>workerOptions({...config,workload:'full-flow',checkoutProtocolVerified:false},'booking'),/CHECKOUT_PROTOCOL_UNVERIFIED/);
});

test('read iteration makes one GET with finite response sampling',()=>{
 const calls=[];const result=performRead({config:c,index:0,fixtures:Array.from({length:10},()=>({eventId:id})),elapsedMs:80000,emit:()=>{},request:(method,url,body,p)=>{calls.push({method,url,p});return {status:200,body:'{}',timings:{duration:4}};}});
 assert.equal(calls.length,1);assert.equal(calls[0].method,'GET');assert.equal(calls[0].p.redirects,0);assert.equal(typeof result.sampled,'boolean');
});
