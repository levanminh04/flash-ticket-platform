import test from 'node:test';
import assert from 'node:assert/strict';
import {recoverIntents,selectedRunModel} from '../recovery.mjs';
const intent={runId:'run-smoke',iterationIndex:0,key:'key',eventId:'event',seatId:'seat',sectorId:'sector',ticketTypeId:'type',buyerIndex:null};
const sent={...intent,type:'sent',buyerIndex:0,startedAt:100};
test('recovery selects smoke and validates exact journal ownership',()=>{
 assert.equal(selectedRunModel({runId:'run',maxLevel:1,recoveryRun:'smoke'}).runId,'run-smoke');
 assert.deepEqual(recoverIntents([intent],JSON.stringify(sent)+'\n','run-smoke',1),[sent]);
 assert.throws(()=>recoverIntents([intent],JSON.stringify({...sent,seatId:'foreign'})+'\n','run-smoke',1),/MISMATCH/);
});
test('full-flow recovery selects the versioned full-flow level model',()=>{
 const model=selectedRunModel({runId:'run-full',workload:'full-flow',maxLevel:7,recoveryRun:'full-flow-level-3'});
 assert.equal(model.workloadVersion,'full-flow-v1');assert.equal(model.runId,'run-full-ff-l3');assert.equal(model.bookingRate,25);
});
test('full-flow recovery reconstructs payment-started state without replaying mutations',()=>{
 const fullIntent={...intent,runId:'run-full',workloadVersion:'full-flow-v1',paymentKey:'payment-key',seatLabel:'R1-1'};
 const base={runId:'run-full',iterationIndex:0,key:'key',paymentKey:'payment-key',eventId:'event',seatId:'seat',seatLabel:'R1-1',sectorId:'sector',ticketTypeId:'type',buyerIndex:0};
 const records=[
  {...base,type:'journey_started',startedAt:100},
  {...base,type:'payment_attempt_started',orderId:'order-1',startedAt:200},
  {...base,type:'journey_ambiguous',orderId:'order-1',attemptId:'attempt-1',code:'PAYMENT_UNKNOWN',startedAt:200,endedAt:500},
 ];
 const recovered=recoverIntents([fullIntent],records.map(JSON.stringify).join('\n')+'\n','run-full',1);
 assert.equal(recovered.length,1);
 assert.equal(recovered[0].paymentAttemptStarted,true);
 assert.equal(recovered[0].orderId,'order-1');
 assert.equal(recovered[0].attemptId,'attempt-1');
 assert.equal(recovered[0].outcome,'ambiguous');
});
test('duplicate full-flow lifecycle stages fail closed',()=>{
 const fullIntent={...intent,runId:'run-full',workloadVersion:'full-flow-v1',paymentKey:'payment-key',seatLabel:'R1-1'};
 const base={runId:'run-full',iterationIndex:0,key:'key',paymentKey:'payment-key',eventId:'event',seatId:'seat',seatLabel:'R1-1',sectorId:'sector',ticketTypeId:'type',buyerIndex:0};
 const started={...base,type:'journey_started',startedAt:100};
 const duplicate={...base,type:'booking_started',startedAt:110};
 assert.throws(()=>recoverIntents([fullIntent],[started,duplicate,duplicate].map(JSON.stringify).join('\n')+'\n','run-full',1),/CONFLICT/);
});
test('truncated full-flow journal remains invalid and does not infer payment outcome',()=>{
 const fullIntent={...intent,runId:'run-full',workloadVersion:'full-flow-v1',paymentKey:'payment-key'};
 const partial={runId:'run-full',iterationIndex:0,type:'payment_attempt_started',key:'key',paymentKey:'payment-key',eventId:'event',seatId:'seat',sectorId:'sector',ticketTypeId:'type',buyerIndex:0,orderId:'order-1'};
 assert.throws(()=>recoverIntents([fullIntent],JSON.stringify(partial),'run-full',1),/TRUNCATED/);
});
test('browser recovery refuses order attempt or amount changing within a journey',()=>{
 const manifest={...intent,workloadVersion:'full-flow-browser-v1',paymentKey:'payment-key',seatLabel:'R1-1'};
 const base={...manifest,buyerIndex:0,lane:'browser',startedAt:100};
 for(const changed of [{orderId:'foreign-order'},{attemptId:'foreign-attempt'},{amount:'2000'}]){
  const records=[{...base,type:'journey_started'},{...base,type:'payment_attempt_created',orderId:'order-1',attemptId:'attempt-1',amount:'1000'},{...base,type:'journey_ambiguous',orderId:'order-1',attemptId:'attempt-1',amount:'1000',...changed}];
  assert.throws(()=>recoverIntents([manifest],records.map(JSON.stringify).join('\n')+'\n',intent.runId,1),/RECOVERY_PAYMENT_IDENTITY_CONFLICT/);
 }
});
test('truncated or contradictory journals fail closed',()=>{
 assert.throws(()=>recoverIntents([intent],JSON.stringify(sent),'run-smoke',1),/TRUNCATED/);
 assert.throws(()=>recoverIntents([intent],[sent,{...sent,buyerIndex:1}].map(JSON.stringify).join('\n')+'\n','run-smoke',2),/CONFLICT/);
 assert.throws(()=>recoverIntents([intent],JSON.stringify({...sent,buyerIndex:2})+'\n','run-smoke',1),/BUYER/);
});
test('browser recovery selects hybrid model and retains payment identity without replay',()=>{
 const model=selectedRunModel({runId:'run-browser',workload:'full-flow-browser',maxLevel:7,recoveryRun:'full-flow-browser-level-2',browser:{rate:2,vus:1}});
 assert.equal(model.workloadVersion,'full-flow-browser-v1');
 const browserIntent={...intent,runId:model.runId,workloadVersion:'full-flow-browser-v1',paymentKey:'payment-key',seatLabel:'R1-1'};
 const base={runId:model.runId,workloadVersion:'full-flow-browser-v1',lane:'browser',iterationIndex:0,key:'key',paymentKey:'payment-key',eventId:'event',seatId:'seat',seatLabel:'R1-1',sectorId:'sector',ticketTypeId:'type',buyerIndex:0};
 const records=[
  {...base,type:'journey_started',startedAt:100,lane:'browser'},
  {...base,type:'payment_attempt_started',orderId:'order-1',startedAt:200},
  {...base,type:'payment_attempt_created',orderId:'order-1',attemptId:'attempt-1',amount:'1000',startedAt:300},
  {...base,type:'journey_ambiguous',orderId:'order-1',attemptId:'attempt-1',amount:'1000',code:'PAYMENT_UNKNOWN',startedAt:200,endedAt:500},
 ];
 const recovered=recoverIntents([browserIntent],records.map(JSON.stringify).join('\n')+'\n',model.runId,1);
 assert.equal(recovered.length,1);assert.equal(recovered[0].paymentAttemptStarted,true);
 assert.equal(recovered[0].orderId,'order-1');assert.equal(recovered[0].attemptId,'attempt-1');assert.equal(recovered[0].amount,'1000');
});
test('full-flow recovery rejects conflicting terminal outcomes for one journey',()=>{
 const fullIntent={...intent,runId:'run-full',workloadVersion:'full-flow-v1',paymentKey:'payment-key',seatLabel:'R1-1'};
 const base={runId:'run-full',iterationIndex:0,key:'key',paymentKey:'payment-key',eventId:'event',seatId:'seat',seatLabel:'R1-1',sectorId:'sector',ticketTypeId:'type',buyerIndex:0,startedAt:100};
 const records=[{...base,type:'journey_started'},{...base,type:'transaction_completed',orderId:'order-1',attemptId:'attempt-1'},{...base,type:'journey_ambiguous',orderId:'order-1',attemptId:'attempt-1'}];
 assert.throws(()=>recoverIntents([fullIntent],records.map(JSON.stringify).join('\n')+'\n','run-full',1),/RECOVERY_TERMINAL_OUTCOME_CONFLICT/);
});
