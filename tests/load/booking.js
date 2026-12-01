import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter,Trend,Rate } from 'k6/metrics';
import { SharedArray } from 'k6/data';
import { workerOptions,performBooking } from './shared/actions.js';
import { performTransaction } from './shared/transaction.js';
import { completeSandboxCheckout } from './shared/vnpay-sandbox.js';
const c=JSON.parse(open(__ENV.K6_WORKER_CONFIG));
const intents=new SharedArray('booking-intents',()=>JSON.parse(open(c.manifestPath)));
// k6 bắt buộc đăng ký mọi file ở __VU=0 trước khi từng VU mở file riêng.
// Không parse/copy toàn bộ pool vào heap JS của mỗi VU.
if(__VU===0) for(let i=1;i<=c.limits.bookingVUs;i++) open(`${c.sessionsDirectory}/${i}.json`);
const session=__VU>0?JSON.parse(open(`${c.sessionsDirectory}/${__VU}.json`)):null;
export const options=workerOptions(c,'booking');
const started=new Counter('booking_started'),accepted=new Counter('booking_accepted'),latency=new Trend('booking_latency',true),errors=new Rate('booking_errors');
const journeyStarted=new Counter('journey_started'),paymentAttemptsStarted=new Counter('payment_attempts_started'),paymentsConfirmed=new Counter('payments_confirmed'),transactionsCompleted=new Counter('transactions_completed'),journeyFailed=new Counter('journey_failed'),journeyAmbiguous=new Counter('journey_ambiguous'),journeyLatency=new Trend('journey_latency',true);
export function handleSummary(data){
 console.log('K6_DROP_EVIDENCE '+JSON.stringify({runId:c.model.runId,kind:'booking',count:data.metrics.dropped_iterations?.values?.count??0}));return {};
}
export function setup(){console.log('K6_READY '+JSON.stringify({runId:c.model.runId,kind:'booking'}));}
export function bookSeat(){
 const index=exec.scenario.iterationInTest;
 if(index===0)console.log('K6_CLOCK '+JSON.stringify({kind:'booking',epoch:exec.scenario.startTime,runId:c.model.runId}));
 if(!intents[index]){exec.test.abort('SEATS_EXHAUSTED');return;}
 const intent={...intents[index],buyerIndex:exec.vu.idInTest-1};
 if(c.workload==='full-flow'){
  const result=performTransaction({config:c,intent,session,elapsedMs:Date.now()-exec.scenario.startTime,requestApp:(method,url,body,params)=>http.request(method,url,body,params),checkout:args=>{
   const jar=new http.CookieJar();
   return completeSandboxCheckout({...args,jar,request:(method,url,body,params)=>http.request(method,url,body,{...params,jar,redirects:0})});
  },emit:(event,record)=>{
   const tags={phase:record.phase,endpoint:'journey',eventBucket:String(intent.eventIndex)};
   if(event==='journey_started')journeyStarted.add(1,tags);
   if(event==='booking_started')started.add(1,{...tags,endpoint:'booking'});
   if(event==='booking_accepted')accepted.add(1,{...tags,endpoint:'booking'});
   if(event==='booking_outcome'){
    if(Number.isFinite(record.duration))latency.add(record.duration,{...tags,endpoint:'booking'});
    errors.add(!['success','business'].includes(record.outcome),{...tags,endpoint:'booking'});
   }
   if(event==='payment_attempt_started')paymentAttemptsStarted.add(1,{...tags,endpoint:'payment'});
   if(event==='payment_confirmed')paymentsConfirmed.add(1,{...tags,endpoint:'payment'});
   if(event==='transaction_completed'){transactionsCompleted.add(1,tags);journeyLatency.add(record.duration,tags);errors.add(false,tags);}
   if(event==='journey_failed'||event==='journey_ambiguous'){
    if(event==='journey_failed')journeyFailed.add(1,tags);else journeyAmbiguous.add(1,tags);
    if(Number.isFinite(record.duration))journeyLatency.add(record.duration,tags);
    errors.add(true,tags);
   }
   console.log('K6_LIFECYCLE '+JSON.stringify({type:event,runId:c.model.runId,workloadVersion:intent.workloadVersion,iterationIndex:intent.iterationIndex,buyerIndex:intent.buyerIndex,eventIndex:intent.eventIndex,eventId:intent.eventId,sectorId:intent.sectorId,ticketTypeId:intent.ticketTypeId,seatId:intent.seatId,seatLabel:intent.seatLabel,key:intent.key,paymentKey:intent.paymentKey,...record}));
  },now:Date.now,wait:ms=>sleep(ms/1000)});
  if(result.outcome.kind==='failed'&&['AUTH_FAILED','TOKEN_EXPIRED','BUYER_AUTH_FAILED'].includes(result.outcome.code))exec.test.abort('BUYER_AUTH_FAILED');
  return;
 }
 try{
  const r=performBooking({config:c,intent,session,elapsedMs:Date.now()-exec.scenario.startTime,request:(method,url,body,params)=>http.post(url,body,params),emit:(event,r)=>{
   const tags={phase:r.phase,endpoint:'booking',eventBucket:String(intent.eventIndex)};
   if(event==='started'){started.add(1,tags);console.log('K6_LIFECYCLE '+JSON.stringify({type:'sent',...intent,startedAt:r.startedAt}));return;}
   latency.add(r.duration,tags);errors.add(!['success','business'].includes(r.outcome),tags);if(r.outcome==='success')accepted.add(1,tags);
   console.log('K6_LIFECYCLE '+JSON.stringify({type:'outcome',...intent,phase:r.phase,startedAt:r.startedAt,endedAt:r.endedAt,duration:r.duration,outcome:r.outcome,orderId:r.orderId,code:r.code,status:r.status}));
  }});
  if(r.outcome.kind==='auth'||r.outcome.kind==='business')exec.test.abort('BUYER_OR_FIXTURE_REJECTED');
 }catch{exec.test.abort('BOOKING_PRECONDITION_FAILED');}
}
