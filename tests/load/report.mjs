import { join } from 'node:path';
import { writeFile } from 'node:fs/promises';
import { writePrivateJson,privateDirectory,redact } from './state.mjs';
const percentile=(values,p)=>{if(!values.length)return null;const a=[...values].sort((x,y)=>x-y);return a[Math.max(0,Math.ceil(p*a.length)-1)];};
export function aggregateRun(model,metricBuckets,lifecycle,observations,epochs={}) {
 const buckets=Array.from(metricBuckets instanceof Map?metricBuckets.values():metricBuckets),reasons=[];
 const browserHybrid=model.workloadVersion==='full-flow-browser-v1';
 const smoke=model.level===0;
 const browserSmoke=browserHybrid&&smoke;
 const start=Math.max(epochs.read??Infinity,epochs.booking??Infinity)+(smoke?0:80000),end=browserSmoke?Math.max(start+1000,...lifecycle.map(record=>record.endedAt??record.startedAt??start),...buckets.map(bucket=>(bucket.second+1)*1000)):Math.min(epochs.read??-Infinity,epochs.booking??-Infinity)+(smoke?model.totalSeconds*1000:110000);
 const seconds=(end-start)/1000;
 if(!Number.isFinite(seconds)||seconds<(browserSmoke?0:smoke?model.totalSeconds-.25:29.75))reasons.push('WORKER_CLOCK_OR_OVERLAP_INVALID');
 if(Math.abs((epochs.read??Infinity)-(epochs.booking??-Infinity))>250)reasons.push('WORKER_START_SKEW');
 const steady=buckets.filter(b=>(smoke||b.phase==='steady')&&b.second*1000>=start&&b.second*1000+1000<=end);
 const measuredSeconds=Number.isFinite(seconds)&&seconds>0?Math.max(0,Math.floor(end/1000)-Math.ceil(start/1000)):0;
 const kinds={};
 for(const kind of ['read','booking']){
  const group=steady.filter(b=>b.kind===kind&&(!browserHybrid||b.lane!=='browser')),journeyStarts=group.filter(b=>b.endpoint==='journey');
  const latencies=group.flatMap(b=>b.latencies),started=model.workloadVersion==='full-flow-v1'&&kind==='booking'?journeyStarts.reduce((n,b)=>n+b.started,0):group.reduce((n,b)=>n+b.started,0),succeeded=group.reduce((n,b)=>n+b.succeeded,0),errors=group.reduce((n,b)=>n+b.errors,0),samples=group.reduce((n,b)=>n+b.errorSamples,0);
  const p95=percentile(latencies,.95),p99=percentile(latencies,.99);
  kinds[kind]={started,succeeded,measuredSeconds,startedPerSecond:measuredSeconds?started/measuredSeconds:0,succeededPerSecond:measuredSeconds?succeeded/measuredSeconds:0,p95,p99,errorRate:samples?errors/samples:null,samples,contentSamples:group.reduce((n,b)=>n+b.sampled,0)};
  if(!measuredSeconds||p95===null||!samples)reasons.push(`${kind.toUpperCase()}_MISSING_SAMPLES`);
  if(p95!==null&&(p95>=(kind==='read'?1000:2000)||p99>=(kind==='read'?2000:4000)))reasons.push(`${kind.toUpperCase()}_LATENCY`);
  if(samples&&errors/samples>=.01)reasons.push(`${kind.toUpperCase()}_ERROR_RATE`);
  if(!smoke&&measuredSeconds&&!(browserHybrid&&kind==='booking')&&started/measuredSeconds<(kind==='read'?model.readRate:model.bookingRate)*.99)reasons.push(`${kind.toUpperCase()}_RATE_NOT_REACHED`);
  if(kind==='read'&&group.reduce((n,b)=>n+b.sampled,0)===0)reasons.push('READ_CONTENT_NOT_SAMPLED');
 }
 const seenOrders=new Set(),seenSeats=new Set();let completed=0,cohort=0,accepted=0,attempts=0,fullFlow,browser;
 if(model.workloadVersion==='full-flow-v1'){
  const starts=new Map(),terminal=new Map(),completedOrders=new Set(),completedSeats=new Set();
  const keyOf=r=>`${r.runId??model.runId}:${r.iterationIndex??r.orderId??'unknown'}`;
  const count=type=>lifecycle.filter(r=>r.type===type).length;
  for(const r of lifecycle){
   const key=keyOf(r);
   if(r.type==='journey_started'){
    if(starts.has(key))reasons.push('DUPLICATE_FULL_FLOW_START');
    else starts.set(key,r);
   }
   if(['transaction_completed','journey_failed','journey_ambiguous'].includes(r.type)){
    if(terminal.has(key))reasons.push('DUPLICATE_FULL_FLOW_OUTCOME');
    else terminal.set(key,r);
   }
   if(r.type==='transaction_completed'){
    if(!r.orderId||completedOrders.has(r.orderId)||(r.seatId&&completedSeats.has(r.seatId))){reasons.push('DUPLICATE_FULL_FLOW_COMPLETION');continue;}
    completedOrders.add(r.orderId);if(r.seatId)completedSeats.add(r.seatId);
    if(r.endedAt>=start&&r.endedAt<end)completed++;
   }
  }
  const steadyStarts=[...starts].filter(([,r])=>r.startedAt>=start&&r.startedAt<end);
  const cohortResults=steadyStarts.map(([key])=>terminal.get(key)).filter(Boolean);
  const completedLatencies=lifecycle.filter(r=>r.type==='transaction_completed'&&completedOrders.has(r.orderId)&&Number.isFinite(r.duration)).map(r=>r.duration);
  const startedInWindow=steadyStarts.length;
  fullFlow={workloadVersion:model.workloadVersion,starts:starts.size,startsPerSecond:measuredSeconds?startedInWindow/measuredSeconds:0,
   bookingAccepted:count('booking_accepted'),paymentAttemptsStarted:count('payment_attempt_started'),paymentsConfirmed:count('payment_confirmed'),
   completed:completedOrders.size,completedSteady:completed,completedSteadyPerSecond:measuredSeconds?completed/measuredSeconds:0,
   failed:count('journey_failed'),ambiguous:count('journey_ambiguous'),backlog:Math.max(0,starts.size-terminal.size),
   steadyStartCohort:{started:startedInWindow,completed:cohortResults.filter(r=>r.type==='transaction_completed').length,failed:cohortResults.filter(r=>r.type==='journey_failed').length,ambiguous:cohortResults.filter(r=>r.type==='journey_ambiguous').length,unresolved:startedInWindow-cohortResults.length},
   p95JourneyLatency:percentile(completedLatencies,.95),p99JourneyLatency:percentile(completedLatencies,.99)};
  if(!starts.size)reasons.push('FULL_FLOW_LIFECYCLE_MISSING');
  if(!terminal.size)reasons.push('FULL_FLOW_OUTCOMES_MISSING');
  if(!measuredSeconds)reasons.push('FULL_FLOW_STEADY_WINDOW_MISSING');
 }else if(browserHybrid){
  const browserLifecycle=lifecycle.filter(r=>r.workloadVersion==='full-flow-browser-v1'),starts=new Map(),terminal=new Map(),completedOrders=new Set(),completedSeats=new Set(),completedAttempts=new Set();
  const keyOf=r=>`${r.runId??model.runId}:${r.iterationIndex??'unknown'}`;
  for(const r of browserLifecycle){
   const key=keyOf(r);
   if(r.type==='journey_started'){
    if(starts.has(key))reasons.push('DUPLICATE_BROWSER_START');else starts.set(key,r);
   }
   if(['transaction_completed','journey_failed','journey_ambiguous'].includes(r.type)){
    if(terminal.has(key))reasons.push('DUPLICATE_BROWSER_TERMINAL');else terminal.set(key,r);
   }
   if(r.type==='transaction_completed'){
    if(!r.orderId||!r.attemptId||!Number.isFinite(r.endedAt)||!Number.isFinite(r.duration)){reasons.push('BROWSER_COMPLETION_EVIDENCE_INVALID');continue;}
    if(completedOrders.has(r.orderId)||completedAttempts.has(r.attemptId)||(r.seatId&&completedSeats.has(r.seatId))){reasons.push('DUPLICATE_BROWSER_COMPLETION');continue;}
    completedAttempts.add(r.attemptId);completedOrders.add(r.orderId);if(r.seatId)completedSeats.add(r.seatId);
    if(r.endedAt>=start&&r.endedAt<end)completed++;
   }
  }
  const steadyStarts=[...starts].filter(([,r])=>r.startedAt>=start&&r.startedAt<end),cohortResults=steadyStarts.map(([key])=>terminal.get(key)).filter(Boolean);
  const uiLatencies=browserLifecycle.filter(r=>r.type==='browser_ui_finished'&&Number.isFinite(r.startedAt)&&Number.isFinite(r.endedAt)).map(r=>r.endedAt-r.startedAt);
  const browserBuckets=buckets.filter(b=>b.kind==='booking'&&b.lane==='browser'),browserDropsKnown=browserBuckets.length>0&&browserBuckets.every(b=>Number.isFinite(b.drops)&&b.drops>=0);
  const browserStarts=starts.size,browserTerminals=terminal.size,steadyCompleted=completed;
  const measuredStarts=steadyStarts.length;
  browser={workloadVersion:model.workloadVersion,offeredRate:model.bookingRate,vus:model.browserVUs,starts:browserStarts,startsPerSecond:measuredSeconds?measuredStarts/measuredSeconds:0,completed:completedOrders.size,failed:browserLifecycle.filter(r=>r.type==='journey_failed').length,ambiguous:browserLifecycle.filter(r=>r.type==='journey_ambiguous').length,backlog:Math.max(0,browserStarts-browserTerminals),drops:browserDropsKnown?browserBuckets.reduce((n,b)=>n+b.drops,0):null,completedSteady:steadyCompleted,completedSteadyPerSecond:measuredSeconds?steadyCompleted/measuredSeconds:0,steadyStartCohort:{started:measuredStarts,completed:cohortResults.filter(r=>r.type==='transaction_completed').length,failed:cohortResults.filter(r=>r.type==='journey_failed').length,ambiguous:cohortResults.filter(r=>r.type==='journey_ambiguous').length,unresolved:measuredStarts-cohortResults.length},p95JourneyLatency:percentile([...completedOrders].flatMap(orderId=>browserLifecycle.filter(r=>r.type==='transaction_completed'&&r.orderId===orderId&&Number.isFinite(r.duration)).map(r=>r.duration)),.95),p99JourneyLatency:percentile([...completedOrders].flatMap(orderId=>browserLifecycle.filter(r=>r.type==='transaction_completed'&&r.orderId===orderId&&Number.isFinite(r.duration)).map(r=>r.duration)),.99),p95UiLatency:percentile(uiLatencies,.95),p99UiLatency:percentile(uiLatencies,.99)};
  cohort=measuredStarts;
  if(!browserStarts)reasons.push('BROWSER_LIFECYCLE_MISSING');
  if(!browserTerminals)reasons.push('BROWSER_OUTCOMES_MISSING');
  if(!measuredSeconds)reasons.push('BROWSER_STEADY_WINDOW_MISSING');
  if(!smoke&&measuredSeconds&&Number.isFinite(model.bookingRate)&&browser.startsPerSecond<model.bookingRate*.99)reasons.push('BROWSER_RATE_NOT_REACHED');
  if(browserBuckets.length&&browserBuckets.reduce((n,b)=>n+b.started,0)!==browserStarts)reasons.push('BROWSER_METRIC_LIFECYCLE_MISMATCH');
  if(browserSmoke){
   browser.completedSteadyPerSecond=null;
   if(browserStarts!==3||completedOrders.size!==3||terminal.size!==3)reasons.push('BROWSER_SMOKE_INCOMPLETE');
  }
 }else{
  for(const r of lifecycle.filter(x=>x.type==='outcome')){
   attempts++;
   if(r.outcome!=='success')continue;
   if(seenOrders.has(r.orderId)||seenSeats.has(r.seatId)){reasons.push('DUPLICATE_HOLD');continue;}
   seenOrders.add(r.orderId);seenSeats.add(r.seatId);accepted++;
   if(r.endedAt>=start&&r.endedAt<end)completed++;
   if(r.startedAt>=start&&r.startedAt<end)cohort++;
  }
  if(!attempts||accepted/attempts<.99)reasons.push('BOOKING_SUCCESS_RATE');
 }
 const dropsKnown=buckets.length>0&&buckets.every(b=>Number.isFinite(b.drops)&&b.drops>=0);
 const drops=dropsKnown?buckets.reduce((n,b)=>n+b.drops,0):null;
 if(!dropsKnown)reasons.push('DROPS_UNKNOWN');else if(drops)reasons.push('DROPPED_ITERATIONS');
 const observationValid=observations.length>0&&observations.every(sample=>sample?.healthy===true);
 if(!observations.length)reasons.push('OBSERVATIONS_MISSING');else if(!observationValid)reasons.push('OBSERVATION_INVALID');
 const invalid=reasons.some(r=>/MISSING|SKEW|OVERLAP|NOT_SAMPLED|DROPPED|DUPLICATE_FULL_FLOW|DUPLICATE_BROWSER|BROWSER_COMPLETION_EVIDENCE|BROWSER_METRIC_LIFECYCLE|OBSERVATION/.test(r));
 return {runId:model.runId,workloadVersion:model.workloadVersion??'booking-hold-v1',level:model.level,status:reasons.length?(invalid?'INVALID':'FAIL'):'PASS',reasons:[...new Set(reasons)],target:{read:model.readRate,booking:model.bookingRate},phaseStats:kinds,overlapSeconds:Number.isFinite(seconds)?seconds:0,...(fullFlow?{fullFlow}:{}),...(browser?{protocol:'api-first-browser-hybrid',browser}:{}),completedSteady:{booking:completed,bookingPerSecond:seconds>0&&Number.isFinite(seconds)?completed/seconds:0},cohortSteady:{booking:cohort},drops,observationValid,observations:observations.map(redact),limits:['30-second steady stage; not sustained capacity','Distinct-seat baseline; not same-seat contention','Read content is sampled, not validated for every response'],readContentSampleEvery:100};
}
export async function writeReport(config,result){
 const dir=join(config.paths.fixture,'runs',result.runId);await privateDirectory(dir);
 const jsonPath=join(dir,'report.json'),markdownPath=join(dir,'report.md');
 await writePrivateJson(jsonPath,redact(result));
 const text=`# k6 ${result.runId}\n\nStatus: **${result.status}**\n\n${(result.reasons??[]).map(x=>`- ${x}`).join('\n')}\n\n## Actual measured rates\n\n${Object.entries(result.phaseStats??{}).map(([k,v])=>`- ${k}: starts/s=${v.startedPerSecond}, success/s=${v.succeededPerSecond}, p95=${v.p95}ms, p99=${v.p99}ms`).join('\n')}\n\n- Unique booking completions in shared steady window: ${result.completedSteady?.booking??0}\n- Dropped iterations: ${result.drops??'unknown'}\n\n${result.browser?`## Browser-assisted journeys\n\n- Protocol: ${result.protocol}\n- Offered starts/s: ${result.browser.offeredRate}; browser VUs: ${result.browser.vus}\n- Starts: ${result.browser.starts}; API-verified completed: ${result.browser.completed}; steady completed/s: ${result.browser.completedSteadyPerSecond}\n- Failed: ${result.browser.failed}; ambiguous: ${result.browser.ambiguous}; backlog: ${result.browser.backlog}; browser drops: ${result.browser.drops??'unknown'}\n- p95 journey: ${result.browser.p95JourneyLatency??'unknown'}ms; p95 provider UI: ${result.browser.p95UiLatency??'unknown'}ms\n`:''}${result.fullFlow?`## Full-flow journeys\n\n- Workload: ${result.workloadVersion}\n- Started: ${result.fullFlow.starts}; completed: ${result.fullFlow.completed}; steady completed/s: ${result.fullFlow.completedSteadyPerSecond}\n- Failed: ${result.fullFlow.failed}; ambiguous: ${result.fullFlow.ambiguous}; backlog: ${result.fullFlow.backlog}\n- p95 buyer-visible journey: ${result.fullFlow.p95JourneyLatency??'unknown'}ms\n`:''}${(result.limits??[]).map(x=>`- ${x}`).join('\n')}\n\nCleanup: ${result.cleanup?.seatReleaseVerified?'verified released':result.cleanup?.journeyResolved?'journey resolved; purchased seats consumed':'not verified'}\n`;
 await writeFile(markdownPath,text,{mode:0o600});return {jsonPath,markdownPath};
}
