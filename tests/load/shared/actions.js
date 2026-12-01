import { phaseAt,readSelection } from './model.js';
import { classifyBooking,validateRead } from './contracts.js';
export function assertWorkerTarget(c) {
 // k6 không có WHATWG URL global; chỉ cho exact prod origin hoặc loopback mock.
 const local=/^http:\/\/127\.0\.0\.1(?::([1-9][0-9]{0,4}))?$/.exec(c.baseUrl);
 if(c.baseUrl!=='https://flashticket.sondimid.cloud'&&!(c.offline===true&&local&&(!local[1]||Number(local[1])<=65535)))throw Error('TARGET_NOT_ALLOWED');
 if(c.model.readRate>10000||c.model.bookingRate>1000||c.model.startRate!==0)throw Error('LOAD_CAP_EXCEEDED');
}
export function workerOptions(c,kind) {
 assertWorkerTarget(c);
 const browserHybrid=c.workload==='full-flow-browser'&&c.model.workloadVersion==='full-flow-browser-v1';
 if(c.workload==='full-flow'&&c.checkoutProtocolVerified!==true)throw Error('CHECKOUT_PROTOCOL_UNVERIFIED');
 if(c.workload==='full-flow-browser'&&(!browserHybrid||c.browser?.enabled!==true))throw Error('BROWSER_LANE_DISABLED');
 if(browserHybrid&&c.offline!==true)throw Error('BROWSER_NETWORK_CONTAINMENT_UNVERIFIED');
 const vus=kind==='read'?c.limits.readVUs:c.limits.bookingVUs;
 if(!Number.isInteger(vus)||vus<1)throw Error('VU_BUDGET_REQUIRED');
 const browserSmoke=browserHybrid&&c.model.level===0&&c.model.maxJourneys===3;
 if(browserHybrid&&!browserSmoke&&kind==='booking'&&(vus!==c.browser.vus||c.model.bookingRate!==c.browser.rate))throw Error('BROWSER_BUDGET_MISMATCH');
 if(browserSmoke)return {discardResponseBodies:true,systemTags:['status','method','name','scenario','error_code','expected_response'],scenarios:{[kind==='booking'?'browser':'read']:{executor:'shared-iterations',exec:kind==='booking'?'browserJourney':'readRequest',vus:1,iterations:3,maxDuration:'180s',gracefulStop:'60s'}},thresholds:{[kind==='booking'?'browser_journey_errors':'read_errors']:[{threshold:'rate<0.05',abortOnFail:true,delayAbortEval:'10s'}]}};
 const scenario=browserHybrid&&kind==='booking'?'browser':kind;
 const options={discardResponseBodies:true,systemTags:['status','method','name','scenario','error_code','expected_response'],
  scenarios:{[scenario]:{executor:'ramping-arrival-rate',exec:scenario==='browser'?'browserJourney':kind==='read'?'readRequest':'bookSeat',startRate:0,timeUnit:'1s',preAllocatedVUs:vus,maxVUs:vus,stages:kind==='read'?c.model.stagesRead:c.model.stagesBooking,gracefulStop:`${c.model.graceSeconds}s`}},
  thresholds:{[browserHybrid&&kind==='booking'?'browser_journey_errors':`${kind}_errors`]:[{threshold:'rate<0.05',abortOnFail:true,delayAbortEval:'10s'}]},summaryTrendStats:['avg','p(95)','p(99)','count']};
 return options;
}
const parseBody=r=>{try{return JSON.parse(r.body);}catch{return null;}};
export function performBooking({config:c,intent,session,elapsedMs,request,emit,now=Date.now}) {
 if(!session||session.expiresAt<=now()+1000)throw Error('TOKEN_EXPIRED');
 const phase=phaseAt(elapsedMs),startedAt=now(),tags={phase,endpoint:'booking',eventBucket:String(intent.eventIndex)};
 emit('started',{...intent,phase,startedAt});
 const body={eventId:intent.eventId,customerEmail:session.email,selection:{mode:'SEAT_MAP',kind:'SEATED',sectorId:intent.sectorId,seatIds:[intent.seatId]}};
 const r=request('POST',c.baseUrl+'/api/v1/orders',JSON.stringify(body),{headers:{Authorization:`Bearer ${session.accessToken}`,'Content-Type':'application/json','Idempotency-Key':intent.key},timeout:`${c.requestTimeoutSeconds}s`,redirects:0,responseType:'text',tags:{...tags,name:'POST /api/v1/orders'}});
 const outcome=classifyBooking(r.status,parseBody(r),intent),endedAt=now(),duration=r.timings?.duration??endedAt-startedAt;
 const result={phase,startedAt,endedAt,duration,outcome,tags,status:r.status};emit('finished',{...intent,...result,outcome:outcome.kind,orderId:outcome.orderId,code:outcome.code});return result;
}
export function performRead({config:c,index,fixtures,elapsedMs,request,emit,now=Date.now}) {
 const s=readSelection(index),e=fixtures[s.eventIndex];
 const path=s.name==='home'?'/api/v1/events/home-discovery':s.name==='list'?'/api/v1/events?includeSeatMap=false&size=20':s.name==='detail'?`/api/v1/events/${e.eventId}`:s.name==='availability'?`/api/v1/events/${e.eventId}/availability`:`/api/v1/${s.name}`;
 const phase=phaseAt(elapsedMs),sampled=s.ordinal%c.sampleEvery===0,startedAt=now();
 const tags={phase,endpoint:s.name,eventBucket:['detail','availability'].includes(s.name)?String(s.eventIndex):'all'};
 emit('started',{phase,startedAt,tags});
 const r=request('GET',c.baseUrl+path,null,{redirects:0,timeout:`${c.requestTimeoutSeconds}s`,responseType:sampled?'text':'none',tags:{...tags,name:`GET ${s.name}`}});
 const outcome=sampled?validateRead(s.name,r.status,parseBody(r)):(r.status===200?{kind:'success'}:{kind:r.status===401||r.status===403?'auth':'system',code:`HTTP_${r.status}`});
 const result={phase,startedAt,endedAt:now(),duration:r.timings?.duration??now()-startedAt,outcome,sampled,tags,status:r.status};emit('finished',result);return result;
}
