import test from 'node:test';
import assert from 'node:assert/strict';
import { reconcileRun } from '../reconcile.mjs';
const id='00000000-0000-4000-8000-000000000001';
test('ambiguous cleanup never creates an order to discover its result',async()=>{
 const calls=[];
 const result=await reconcileRun({enableWrites:true,pacing:{cleanup:100,pollSeconds:0,reconcileSeconds:0}}, {workersStopped:true,intents:[{buyerIndex:0,eventId:id,seatId:id}],sessions:[{subject:'buyer',accessToken:'token'}]},async req=>{calls.push(req);return {status:200,body:{items:[],page:0,size:100,totalElements:0,totalPages:0}};},{waitImpl:async()=>{}});
 assert.equal(result.unresolved.length,1);assert.equal(result.seatReleaseVerified,false);
 assert.equal(calls.some(r=>r.method==='POST'&&r.path==='/api/v1/orders'),false);
});
test('foreign paid orders are never cancelled',async()=>{
 const calls=[];
 const result=await reconcileRun({enableWrites:true,pacing:{cleanup:10,pollSeconds:0,reconcileSeconds:0}},{workersStopped:true,intents:[{buyerIndex:0,eventId:id,seatId:id}],sessions:[{email:'b@example.invalid',accessToken:'token'}]},async req=>{calls.push(req);return {status:200,body:{items:[{orderId:id,eventId:id,state:'COMPLETED',customerEmail:'b@example.invalid',items:[{seats:[{seatId:id}]}]}],totalPages:1}};},{waitImpl:async()=>{}});
 assert.equal(result.foreignActivity,true);assert.equal(result.seatReleaseVerified,false);assert.equal(calls.some(r=>r.method==='POST'),false);
});
test('definite rejected intents require available seats, not a fabricated order',async()=>{
 const calls=[];
 const result=await reconcileRun({enableWrites:true,pacing:{cleanup:10,pollSeconds:0,reconcileSeconds:0}},{workersStopped:true,intents:[{buyerIndex:0,eventId:id,seatId:id,outcome:'auth',status:401}],sessions:[{accessToken:'token'}]},async req=>{calls.push(req);return {status:200,body:req.path.includes('availability')?{seats:[{seatId:id,state:'AVAILABLE'}]}:{items:[],totalPages:0}};},{waitImpl:async()=>{}});
 assert.equal(result.seatReleaseVerified,true);assert.equal(calls.some(r=>r.method==='POST'),false);
});
test('payment-started order is protected from automatic hold cancellation',async()=>{
 const calls=[],order={orderId:id,eventId:id,state:'PENDING_PAYMENT',customerEmail:'b@example.invalid',items:[{seats:[{seatId:id}]}]};
 const result=await reconcileRun({enableWrites:true,pacing:{cleanup:10,pollSeconds:0,reconcileSeconds:0}},
  {workersStopped:true,intents:[{workloadVersion:'full-flow-v1',paymentAttemptStarted:true,buyerIndex:0,eventId:id,seatId:id,orderId:id}],sessions:[{email:'b@example.invalid',accessToken:'token'}]},
  async req=>{calls.push(req);return {status:200,body:{items:[order],totalPages:1}};},{waitImpl:async()=>{}});
 assert.equal(result.unresolved.length,1);
 assert.equal(calls.some(r=>r.method==='POST'&&r.path.endsWith('/cancel')),false);
});
test('payment lookup timeout after a payment attempt remains unresolved',async()=>{
 const calls=[],order={orderId:id,eventId:id,state:'PENDING_PAYMENT',customerEmail:'b@example.invalid',items:[{seats:[{seatId:id}]}]};
 const result=await reconcileRun({enableWrites:true,pacing:{cleanup:10,pollSeconds:0,reconcileSeconds:0}},
  {workersStopped:true,intents:[{workloadVersion:'full-flow-v1',paymentAttemptStarted:true,buyerIndex:0,eventId:id,seatId:id,orderId:id,attemptId:'00000000-0000-4000-8000-000000000002'}],sessions:[{email:'b@example.invalid',accessToken:'token'}]},
  async req=>{calls.push(req);return req.path.endsWith('/payment')?{status:503,body:null}:{status:200,body:{items:[order],totalPages:1}};},{waitImpl:async()=>{}});
 assert.equal(result.unresolved.length,1);
 assert.equal(calls.some(r=>r.method==='POST'),false);
});
test('completed full-flow order with matching charge and issued ticket resolves as consumed seat',async()=>{
 const attemptId='00000000-0000-4000-8000-000000000002',orderItemId='00000000-0000-4000-8000-000000000003',ticketId='00000000-0000-4000-8000-000000000004';
 const order={orderId:id,eventId:id,state:'COMPLETED',customerEmail:'b@example.invalid',currency:'VND',total:'1000',items:[{orderItemId,ticketTypeId:id,sectorId:id,quantity:1,seats:[{seatId:id,seatLabel:'R1-1'}]}]};
 const payment={success:true,data:{orderId:id,acceptedChargeId:'00000000-0000-4000-8000-000000000005',latestAttempt:{attemptId,attemptState:'SUCCEEDED',amount:'1000',currency:'VND'},refunds:[]}};
 const tickets={issuanceState:'COMPLETED',tickets:[{ticketId,eventId:id,orderItemId,seatLabel:'R1-1',state:'VALID'}]};
 const calls=[];
 const result=await reconcileRun({enableWrites:true,pacing:{cleanup:10,pollSeconds:0,reconcileSeconds:1}},
  {workersStopped:true,intents:[{workloadVersion:'full-flow-v1',paymentAttemptStarted:true,buyerIndex:0,eventId:id,seatId:id,seatLabel:'R1-1',ticketTypeId:id,sectorId:id,orderId:id,attemptId,amount:'1000'}],sessions:[{email:'b@example.invalid',accessToken:'token'}]},
  async req=>{calls.push(req);if(req.path.endsWith('/payment'))return {status:200,body:payment};if(req.path.endsWith('/tickets'))return {status:200,body:tickets};return {status:200,body:{items:[order],totalPages:1}};},{waitImpl:async()=>{}});
 assert.equal(result.unresolved.length,0);
 assert.equal(result.journeyResolved,true);
 assert.equal(result.seatReleaseVerified,false);
 assert.deepEqual(result.consumedSeatIds,[id]);
 assert.equal(calls.some(r=>r.method==='POST'),false);
});
test('cleanup is forbidden while either worker can still send requests',async()=>{
 await assert.rejects(reconcileRun({enableWrites:true},{workersStopped:false},async()=>{}),/WORKERS/);
});
test('browser payment-started order stays unresolved and is never cancelled',async()=>{
 const calls=[],order={orderId:id,eventId:id,state:'PENDING_PAYMENT',customerEmail:'b@example.invalid',items:[{seats:[{seatId:id}]}]};
 const result=await reconcileRun({enableWrites:true,pacing:{cleanup:10,pollSeconds:0,reconcileSeconds:0}},
  {workersStopped:true,intents:[{workloadVersion:'full-flow-browser-v1',paymentAttemptStarted:true,buyerIndex:0,eventId:id,seatId:id,orderId:id,attemptId:'00000000-0000-4000-8000-000000000002',amount:'1000'}],sessions:[{email:'b@example.invalid',accessToken:'token'}]},
  async req=>{calls.push(req);return {status:200,body:{items:[order],totalPages:1}};},{waitImpl:async()=>{}});
 assert.equal(result.unresolved.length,1);assert.equal(calls.some(request=>request.method==='POST'),false);
});
test('cleanup only cancels exact matching seat owned by run buyer',async()=>{
 const calls=[],intent={buyerIndex:0,eventId:id,seatId:id},order={orderId:id,eventId:id,state:'PENDING_PAYMENT',customerEmail:'b@example.invalid',items:[{seats:[{seatId:id}]}]};
 const result=await reconcileRun({enableWrites:true,pacing:{cleanup:10,pollSeconds:0,reconcileSeconds:1}}, {workersStopped:true,intents:[intent],sessions:[{email:'b@example.invalid',accessToken:'token'}]},async req=>{
  calls.push(req);
  if(req.path.includes('/cancel')){order.state='CANCELLED';return {status:200,body:order};}
  if(req.path.includes('/availability'))return {status:200,body:{seats:[{seatId:id,state:'AVAILABLE'}]}};
  return {status:200,body:{items:[order],page:0,size:100,totalElements:1,totalPages:1}};
 },{waitImpl:async()=>{}});
 assert.equal(result.cancelled,1);assert.equal(result.unresolved.length,0);assert.equal(result.seatReleaseVerified,true);
 assert.equal(calls.filter(r=>r.method==='POST').length,1);
});
