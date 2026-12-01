import test from 'node:test';
import assert from 'node:assert/strict';
import { performTransaction } from '../shared/transaction.js';
import * as transactionApi from '../shared/transaction.js';
import { workerOptions } from '../shared/actions.js';

const id='00000000-0000-4000-8000-000000000001';
const orderItemId='00000000-0000-4000-8000-000000000002';
const attemptId='00000000-0000-4000-8000-000000000003';
const chargeId='00000000-0000-4000-8000-000000000004';
const ticketId='00000000-0000-4000-8000-000000000005';
const intent={runId:'run-ff-l1',iterationIndex:0,buyerIndex:0,eventIndex:0,eventId:id,sectorId:id,ticketTypeId:id,seatId:id,seatLabel:'R1-1',key:'00000000-0000-4000-8000-000000000006',paymentKey:'00000000-0000-4000-8000-000000000007'};
const raw=value=>JSON.stringify(value);
const session={email:'buyer@example.invalid',accessToken:'secret-bearer',expiresAt:99_000};
const config={baseUrl:'https://flashticket.sondimid.cloud',requestTimeoutSeconds:10,workload:'full-flow',sandboxEnabled:true,journey:{deadlineSeconds:60,pollIntervalSeconds:2,maxPollAttempts:30,drainSeconds:60}};
const createdOrder={orderId:id,eventId:id,state:'PENDING_PAYMENT',expiresAt:'2030-01-01T00:00:00Z',items:[{orderItemId,ticketTypeId:id,sectorId:id,quantity:1,seats:[{seatId:id,seatLabel:'R1-1'}]}]};
const paymentStart={success:true,data:{orderId:id,attemptId,attemptState:'PENDING',amount:'1000',currency:'VND',paymentUrl:'https://sandbox.vnpayment.vn/payment?token=private-url',expiresAt:'2030-01-01T00:00:00Z'}};
const completedOrder={...createdOrder,state:'COMPLETED',currency:'VND',total:'1000'};
const confirmedPayment={orderId:id,acceptedChargeId:chargeId,latestAttempt:{orderId:id,attemptId,attemptState:'SUCCEEDED',amount:'1000',currency:'VND'},refunds:[]};
const issuedTickets={issuanceState:'COMPLETED',tickets:[{ticketId,eventId:id,orderItemId,seatLabel:'R1-1',state:'VALID'}]};
function makeRun({orderResult={status:201,body:raw(createdOrder)},paymentResult={status:200,body:raw(paymentStart)},pollResults=[
 {status:200,body:raw(completedOrder)},{status:200,body:raw({success:true,data:confirmedPayment})},{status:200,body:raw(issuedTickets)},
]}={}){
 let clock=1000,pollIndex=0;
 const calls=[],events=[],waits=[];
 const requestApp=(method,url,body,params)=>{
  calls.push({method,url,body,params,at:clock});
  if(url.endsWith('/api/v1/orders')&&method==='POST')return orderResult;
  if(url.endsWith('/api/v1/payments')&&method==='POST')return paymentResult;
  const current=pollResults[pollIndex++]??{status:503,body:{}};
  return current;
 };
 const result=performTransaction({config,intent,session,elapsedMs:85_000,requestApp,checkout:()=>({outcome:'success'}),emit:(type,record)=>events.push({type,record}),now:()=>clock,wait:ms=>{waits.push(ms);clock+=ms;}});
 return {result,calls,events,waits,get pollIndex(){return pollIndex;}};
}

test('k6 worker refuses full-flow starts while sandbox checkout protocol is unverified',()=>{
  assert.throws(()=>workerOptions({
    baseUrl:config.baseUrl,model:{readRate:100,bookingRate:5,startRate:0,stagesRead:[],stagesBooking:[],graceSeconds:60},
    limits:{bookingVUs:1,readVUs:1},workload:'full-flow',checkoutProtocolVerified:false,
  },'booking'),/CHECKOUT_PROTOCOL_UNVERIFIED/);
});
test('orders before payment, uses different idempotency keys and completes one verified journey',()=>{
 const run=makeRun();
 assert.equal(run.result.outcome.kind,'success',JSON.stringify({result:run.result,events:run.events,calls:run.calls.map(c=>({method:c.method,url:c.url}))}));
 const mutations=run.calls.filter(c=>c.method==='POST');
 assert.deepEqual(mutations.map(c=>c.url.split('/').at(-1)),['orders','payments']);
 const orderKey=mutations[0].params.headers['Idempotency-Key'];
 const paymentKey=mutations[1].params.headers['Idempotency-Key'];
 assert.equal(orderKey,intent.key);
 assert.equal(paymentKey,intent.paymentKey);
 assert.notEqual(orderKey,paymentKey);
 assert.equal(run.events.filter(e=>e.type==='transaction_completed').length,1);
});

test('payment lifecycle provides finite timestamps and recoverable identity without URL',()=>{
 const {events}=makeRun();
 assert.ok(events.every(({record})=>Number.isFinite(record.startedAt)));
 const created=events.find(({type})=>type==='payment_attempt_created');
 assert.equal(created?.record.attemptId,attemptId);
 assert.equal(created?.record.amount,'1000');
 assert.doesNotMatch(JSON.stringify(created),/paymentUrl|private-url/);
});

test('records journey start before its first mutation',()=>{
 const orderResult={status:0,body:null};
 const events=[];let firstMutationAt;
 const result=performTransaction({config,intent,session,elapsedMs:0,requestApp:(method,url)=>{firstMutationAt=events.length;return orderResult;},checkout:()=>({outcome:'success'}),emit:(type)=>events.push(type),now:()=>1000,wait:()=>{}});
 assert.equal(events[0],'journey_started');
 assert.equal(firstMutationAt,2);
 assert.equal(events[1],'booking_started');
 assert.equal(result.outcome.kind,'ambiguous');
});

test('payment 200 or hosted Return alone cannot complete without all buyer-visible evidence',()=>{
 const run=makeRun({pollResults:[
  {status:200,body:raw({...completedOrder,state:'ISSUING'})},
  {status:200,body:raw({success:true,data:{...confirmedPayment,acceptedChargeId:null}})},
  {status:200,body:raw({issuanceState:'PENDING',tickets:[]})},
  {status:200,body:raw({...completedOrder,state:'ISSUING'})},
  {status:200,body:raw({success:true,data:{...confirmedPayment,acceptedChargeId:null}})},
  {status:200,body:raw({issuanceState:'PENDING',tickets:[]})},
 ]});
 assert.equal(run.result.outcome.kind,'ambiguous');
 assert.equal(run.events.filter(e=>e.type==='transaction_completed').length,0);
});

test('does not retry a timed-out payment mutation',()=>{
 const run=makeRun({paymentResult:{status:0,body:null}});
 assert.equal(run.result.outcome.kind,'ambiguous');
 assert.equal(run.calls.filter(c=>c.method==='POST'&&c.url.endsWith('/api/v1/payments')).length,1);
 assert.equal(run.calls.some(c=>c.url.includes('/api/v1/orders/')&&c.method==='GET'),false);
});

test('a timed-out order creation is ambiguous and is not replayed',()=>{
 const run=makeRun({orderResult:{status:0,body:null}});
 assert.equal(run.result.outcome.kind,'ambiguous');
 assert.equal(run.calls.filter(c=>c.method==='POST'&&c.url.endsWith('/api/v1/orders')).length,1);
 assert.equal(run.calls.filter(c=>c.method==='POST'&&c.url.endsWith('/api/v1/payments')).length,0);
});

test('stops polling at the configured deadline and maximum poll count',()=>{
 const run=makeRun({pollResults:Array.from({length:90},()=>({status:503,body:{}}))});
 assert.equal(run.result.outcome.kind,'ambiguous');
 assert.ok(run.pollIndex<=90);
 assert.ok(run.waits.every(ms=>ms===2000));
 assert.ok(run.result.endedAt-run.result.startedAt<=60_000);
});

test('emits no buyer token, card data or signed checkout URL in lifecycle events',()=>{
 const run=makeRun();
 const serialized=JSON.stringify(run.events);
 assert.doesNotMatch(serialized,/secret-bearer|private-url|buyer@example\.invalid/);
});

test('late completion is recorded once after the final poll',()=>{
 const run=makeRun({pollResults:[
  {status:200,body:raw(completedOrder)},{status:200,body:raw({success:true,data:{...confirmedPayment,acceptedChargeId:null}})},{status:200,body:raw({issuanceState:'PENDING',tickets:[]})},
  {status:200,body:raw(completedOrder)},{status:200,body:raw({success:true,data:confirmedPayment})},{status:200,body:raw(issuedTickets)},
 ]});
 assert.equal(run.result.outcome.kind,'success');
 assert.equal(run.events.filter(e=>e.type==='transaction_completed').length,1);
});

test('API-first start creates order and payment before handing payment URL to browser',()=>{
 const calls=[],events=[];let clock=1000;
 const started=transactionApi.startTransaction({config,intent,session,elapsedMs:85_000,requestApp:(method,url,body,params)=>{
  calls.push({method,url,body,params});
  if(url.endsWith('/api/v1/orders'))return {status:201,body:raw(createdOrder)};
  if(url.endsWith('/api/v1/payments'))return {status:200,body:raw(paymentStart)};
  throw Error('unexpected endpoint');
 },emit:(type,record)=>events.push({type,record}),now:()=>clock});
 assert.equal(started.state,'ready');
 assert.equal(calls.length,2);
 assert.deepEqual(calls.map(call=>call.url),[`${config.baseUrl}/api/v1/orders`,`${config.baseUrl}/api/v1/payments`]);
 assert.deepEqual(JSON.parse(calls[1].body),{orderId:id});
 assert.equal(calls[0].params.headers.Authorization,`Bearer ${session.accessToken}`);
 assert.equal(calls[1].params.headers.Authorization,`Bearer ${session.accessToken}`);
 assert.equal(calls[0].params.headers['Idempotency-Key'],intent.key);
 assert.equal(calls[1].params.headers['Idempotency-Key'],intent.paymentKey);
 assert.notEqual(calls[0].params.headers['Idempotency-Key'],calls[1].params.headers['Idempotency-Key']);
 assert.equal(started.context.paymentUrl,paymentStart.data.paymentUrl);
 assert.equal(started.context.attemptId,attemptId);
 assert.doesNotMatch(JSON.stringify(events),/secret-bearer|private-url/);
});

test('API-first payment timeout is ambiguous and never retries a mutation',()=>{
 const calls=[],events=[];
 const started=transactionApi.startTransaction({config,intent,session,elapsedMs:0,requestApp:(method,url)=>{
  calls.push({method,url});return url.endsWith('/api/v1/orders')?{status:201,body:raw(createdOrder)}:{status:0,body:null};
 },emit:(type,record)=>events.push({type,record}),now:()=>1000});
 assert.equal(started.state,'terminal');
 assert.equal(started.result.outcome.kind,'ambiguous');
 assert.equal(calls.filter(call=>call.method==='POST').length,2);
 assert.equal(events.filter(event=>event.type==='journey_ambiguous').length,1);
});

test('API finish does not treat VNPay Return or incomplete backend evidence as completion',()=>{
 const events=[],responses=[
  {status:200,body:raw({...completedOrder,state:'ISSUING'})},
  {status:200,body:raw({success:true,data:{...confirmedPayment,acceptedChargeId:null}})},
  {status:200,body:raw({issuanceState:'PENDING',tickets:[]})},
 ];
 const result=transactionApi.finishTransaction({context:{config:{...config,journey:{...config.journey,maxPollAttempts:1}},intent,session,phase:'steady',startedAt:1000,deadline:61000,orderId:id,attemptId,amount:'1000'},checkoutResult:{outcome:'success'},requestApp:()=>responses.shift(),emit:(type,record)=>events.push({type,record}),now:()=>2000});
 assert.equal(result.outcome.kind,'ambiguous');
 assert.equal(events.filter(event=>event.type==='transaction_completed').length,0);
});

test('API finish keeps the original deadline after provider UI returns',()=>{
 const calls=[],events=[];
 const result=transactionApi.finishTransaction({context:{config,intent,session,phase:'steady',startedAt:1000,deadline:61000,orderId:id,attemptId,amount:'1000'},checkoutResult:{outcome:'success'},requestApp:(...args)=>{calls.push(args);return {status:200,body:raw(completedOrder)};},emit:(type,record)=>events.push({type,record}),now:()=>61000});
 assert.equal(result.outcome.kind,'ambiguous');
 assert.equal(calls.length,0);
 assert.equal(events.filter(event=>event.type==='journey_ambiguous').length,1);
});
