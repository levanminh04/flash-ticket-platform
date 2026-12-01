import http from 'k6/http';
import exec from 'k6/execution';
import { Counter,Trend,Rate } from 'k6/metrics';
import { SharedArray } from 'k6/data';
import { workerOptions,performRead } from './shared/actions.js';
const c=JSON.parse(open(__ENV.K6_WORKER_CONFIG));
const fixtures=new SharedArray('read-fixtures',()=>c.fixtures);
export const options=workerOptions(c,'read');
const started=new Counter('read_started'),succeeded=new Counter('read_succeeded'),latency=new Trend('read_latency',true),errors=new Rate('read_errors'),sampled=new Counter('read_sampled');
export function handleSummary(data){
 console.log('K6_DROP_EVIDENCE '+JSON.stringify({runId:c.model.runId,kind:'read',count:data.metrics.dropped_iterations?.values?.count??0}));return {};
}
export function setup(){console.log('K6_READY '+JSON.stringify({runId:c.model.runId,kind:'read'}));}
export function readRequest(){
 if(exec.scenario.iterationInTest===0)console.log('K6_CLOCK '+JSON.stringify({kind:'read',epoch:exec.scenario.startTime,runId:c.model.runId}));
 const elapsedMs=Date.now()-exec.scenario.startTime;
 performRead({config:c,index:exec.scenario.iterationInTest,fixtures,elapsedMs,request:(method,url,body,params)=>http.get(url,params),emit:(event,r)=>{
  if(event==='started'){started.add(1,r.tags);return;}
  latency.add(r.duration,r.tags);errors.add(r.outcome.kind!=='success',r.tags);if(r.outcome.kind==='success')succeeded.add(1,r.tags);if(r.sampled)sampled.add(1,r.tags);
 }});
}
