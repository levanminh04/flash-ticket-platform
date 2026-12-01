import http from 'k6/http';
import exec from 'k6/execution';
import { SharedArray } from 'k6/data';
import { Counter,Rate,Trend } from 'k6/metrics';
import { sleep } from 'k6';
import { workerOptions } from './shared/actions.js';
import { startTransaction,finishTransaction } from './shared/transaction.js';
import { completeBrokerCheckout } from './shared/broker-checkout.js';

const c=JSON.parse(open(__ENV.K6_WORKER_CONFIG));
const intents=new SharedArray('browser-intents',()=>JSON.parse(open(c.manifestPath)));
const sessions=new SharedArray('browser-sessions',()=>Array.from({length:c.limits.bookingVUs},(_,index)=>JSON.parse(open(`${c.sessionsDirectory}/${index+1}.json`))));
export const options=workerOptions(c,'booking');

const journeyStarted=new Counter('browser_journey_started');
const bookingStarted=new Counter('booking_started');
const bookingAccepted=new Counter('booking_accepted');
const bookingLatency=new Trend('booking_latency',true);
const bookingErrors=new Rate('booking_errors');
const paymentAttemptsStarted=new Counter('payment_attempts_started');
const paymentsConfirmed=new Counter('payments_confirmed');
const transactionsCompleted=new Counter('browser_journey_completed');
const journeyFailed=new Counter('browser_journey_failed');
const journeyAmbiguous=new Counter('browser_journey_ambiguous');
const browserUiStarted=new Counter('browser_ui_started');
const browserUiCompleted=new Counter('browser_ui_finished');
const journeyLatency=new Trend('browser_journey_latency',true);
const browserUiLatency=new Trend('browser_ui_latency',true);
const journeyErrors=new Rate('browser_journey_errors');

export function handleSummary(data){
 console.log('K6_DROP_EVIDENCE '+JSON.stringify({runId:c.model.runId,kind:'booking',count:data.metrics.dropped_iterations?.values?.count??0}));return {};
}
export function setup(){
 console.log('K6_READY '+JSON.stringify({runId:c.model.runId,kind:'booking'}));
}

export async function browserJourney(){
 const index=exec.scenario.iterationInTest;
 if(index===0)console.log('K6_CLOCK '+JSON.stringify({kind:'booking',epoch:exec.scenario.startTime,runId:c.model.runId}));
 const sourceIntent=intents[index];
 if(!sourceIntent){exec.test.abort('SEATS_EXHAUSTED');return;}
 const intent={...sourceIntent,buyerIndex:exec.vu.idInTest-1};
 const session=sessions[intent.buyerIndex];
 const elapsedMs=Date.now()-exec.scenario.startTime;
 const tagsFor=record=>({phase:record.phase||'journey',lane:'browser',endpoint:'journey',eventBucket:String(intent.eventIndex)});
 const emit=(event,record={})=>{
  const tags=tagsFor(record);
  if(event==='journey_started')journeyStarted.add(1,tags);
  if(event==='booking_started')bookingStarted.add(1,{...tags,lane:'api',endpoint:'booking'});
  if(event==='booking_outcome'){
   const apiTags={...tags,lane:'api',endpoint:'booking'};
   if(Number.isFinite(record.duration))bookingLatency.add(record.duration,apiTags);
   bookingErrors.add(record.outcome!=='success',apiTags);
  }
  if(event==='booking_accepted')bookingAccepted.add(1,{...tags,lane:'api',endpoint:'booking'});
  if(event==='payment_attempt_started')paymentAttemptsStarted.add(1,{...tags,lane:'api',endpoint:'payment'});
  if(event==='payment_confirmed')paymentsConfirmed.add(1,{...tags,lane:'api',endpoint:'payment'});
  if(event==='transaction_completed'){
   transactionsCompleted.add(1,tags);journeyErrors.add(false,tags);
   if(Number.isFinite(record.duration))journeyLatency.add(record.duration,tags);
  }
  if(event==='journey_failed'||event==='journey_ambiguous'){
   if(event==='journey_failed')journeyFailed.add(1,tags);else journeyAmbiguous.add(1,tags);
   journeyErrors.add(true,tags);
   if(Number.isFinite(record.duration))journeyLatency.add(record.duration,tags);
  }
  if(event==='browser_ui_started')browserUiStarted.add(1,{...tags,endpoint:'provider-ui'});
  if(event==='browser_ui_finished'){
   browserUiCompleted.add(1,{...tags,endpoint:'provider-ui'});
   if(Number.isFinite(record.endedAt)&&Number.isFinite(record.startedAt))browserUiLatency.add(record.endedAt-record.startedAt,{...tags,endpoint:'provider-ui'});
  }
  const safeRecord={};
  for(const key of ['phase','startedAt','endedAt','duration','status','outcome','orderId','attemptId','amount','code','observedAt']){
   const value=record[key];if(value===null||['string','number','boolean'].includes(typeof value))safeRecord[key]=value;
  }
  console.log('K6_LIFECYCLE '+JSON.stringify({type:event,lane:'browser',runId:c.model.runId,workloadVersion:intent.workloadVersion,iterationIndex:intent.iterationIndex,buyerIndex:intent.buyerIndex,eventIndex:intent.eventIndex,eventId:intent.eventId,sectorId:intent.sectorId,ticketTypeId:intent.ticketTypeId,seatId:intent.seatId,seatLabel:intent.seatLabel,key:intent.key,paymentKey:intent.paymentKey,...safeRecord}));
 };
 const requestApp=(method,url,body,params)=>http.request(method,url,body,params);
 const started=startTransaction({config:c,intent,session,elapsedMs,requestApp,emit,now:Date.now});
 if(started.state==='terminal')return;
 const checkoutResult=completeBrokerCheckout({context:started.context,broker:c.broker,request:requestApp,now:Date.now});
 if(Number.isFinite(checkoutResult.uiStartedAt))emit('browser_ui_started',{phase:started.context.phase,startedAt:checkoutResult.uiStartedAt});
 if(Number.isFinite(checkoutResult.uiEndedAt))emit('browser_ui_finished',{phase:started.context.phase,startedAt:checkoutResult.uiStartedAt,endedAt:checkoutResult.uiEndedAt,outcome:checkoutResult.outcome});
 const result=finishTransaction({context:started.context,checkoutResult,requestApp,emit,now:Date.now,wait:milliseconds=>sleep(milliseconds/1000)});
 if(result.outcome.kind==='failed'&&['AUTH_FAILED','TOKEN_EXPIRED','BUYER_AUTH_FAILED'].includes(result.outcome.code))exec.test.abort('BUYER_AUTH_FAILED');
}
