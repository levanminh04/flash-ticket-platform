import { spawn,execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { createServer } from 'node:net';
import { request as controlRequest } from 'node:http';
import { Writable } from 'node:stream';
import { join,dirname,resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { appendJournal,writePrivateJson,readJson,privateDirectory } from './state.mjs';
import { randomUUID } from 'node:crypto';
import { browserProcessesStopped } from './browser-process.mjs';
import { wait } from './api.mjs';
import { buildRunModel,buildFullFlowModel,buildBrowserHybridModel } from './shared/model.js';
import { aggregateRun } from './report.mjs';
import { startProviderBroker } from './provider-broker.mjs';
import { runProviderCheckout } from './provider-browser.mjs';
const execFileAsync=promisify(execFile);
const here=dirname(fileURLToPath(import.meta.url));
export function createAccumulator(){return {buckets:new Map(),lifecycle:[],epochs:{},dropEvidence:{},lastMetricAt:0,errors:[],observations:[]};}
export function consumeMetricLine(kind,line,a){
 let p;try{p=JSON.parse(line);}catch{throw Error('METRIC_STREAM_INVALID_JSON');}
 if(p.type!=='Point')return;
 const names=new Set(['read_started','read_succeeded','read_latency','read_errors','read_sampled','booking_started','booking_accepted','booking_latency','booking_errors','journey_started','payment_attempts_started','payments_confirmed','transactions_completed','journey_failed','journey_ambiguous','journey_latency','browser_journey_started','browser_journey_completed','browser_journey_failed','browser_journey_ambiguous','browser_journey_errors','browser_journey_latency','browser_ui_started','browser_ui_finished','browser_ui_latency','dropped_iterations','data_received']);
 if(!names.has(p.metric))return;
 if(!Number.isFinite(p.data?.value)||!Number.isFinite(Date.parse(p.data.time)))throw Error('METRIC_STREAM_INVALID_POINT');
 a.lastMetricAt=Date.now();const tags=p.data.tags??{},second=Math.floor(Date.parse(p.data.time)/1000),phase=tags.phase??'untagged',endpoint=tags.endpoint??kind;
 const lane=tags.lane??(p.metric.startsWith('browser_')?'browser':tags.endpoint==='journey'?'journey':kind==='read'?'protocol':'api');
 const key=`${kind}:${second}:${phase}:${lane}:${endpoint}`;
 if(!a.buckets.has(key))a.buckets.set(key,{kind,second,phase,lane,endpoint,started:0,succeeded:0,errors:0,errorSamples:0,sampled:0,drops:0,bytes:0,latencies:[],milestones:{}});
 const b=a.buckets.get(key),v=p.data.value;
 if(['read_started','booking_started','journey_started','browser_journey_started'].includes(p.metric))b.started+=v;
 else if(['read_succeeded','booking_accepted'].includes(p.metric))b.succeeded+=v;
 else if(p.metric.endsWith('_latency'))b.latencies.push(v);
 else if(p.metric.endsWith('_errors')){b.errors+=v;b.errorSamples++;}
 else if(p.metric==='read_sampled')b.sampled+=v;
 else if(p.metric==='dropped_iterations')b.drops+=v;
 else if(p.metric==='data_received')b.bytes+=v;
 else b.milestones[p.metric]=(b.milestones[p.metric]??0)+v;
}
export async function consumeLifecycleLine(line,journal,a){
 let log;try{log=JSON.parse(line);}catch{throw Error('LIFECYCLE_STREAM_INVALID');}
 if(typeof log.msg!=='string')return;
 if(log.msg.startsWith('K6_LIFECYCLE ')){
  const r=JSON.parse(log.msg.slice(13));
  const fullFlowTypes=new Set(['journey_started','booking_started','booking_outcome','booking_accepted','payment_attempt_started','payment_attempt_created','payment_confirmed','transaction_completed','journey_ambiguous','journey_failed']);
  const browserUiTypes=new Set(['browser_ui_started','browser_ui_finished']);
  const validFullFlow=['full-flow-v1','full-flow-browser-v1'].includes(r.workloadVersion)&&fullFlowTypes.has(r.type);
  const validBrowserUi=r.workloadVersion==='full-flow-browser-v1'&&browserUiTypes.has(r.type);
  if((!['sent','outcome'].includes(r.type)&&!validFullFlow&&!validBrowserUi)||!r.runId||!Number.isFinite(r.startedAt))throw Error('LIFECYCLE_RECORD_INVALID');
  if(a.lifecycle.length>=200000)throw Error('LIFECYCLE_BUDGET_EXCEEDED');
  const safeRecord=r.workloadVersion==='full-flow-browser-v1'?Object.fromEntries(Object.entries(r).filter(([key])=>['type','lane','runId','workloadVersion','iterationIndex','buyerIndex','eventIndex','eventId','sectorId','ticketTypeId','seatId','seatLabel','key','paymentKey','phase','startedAt','endedAt','duration','status','outcome','orderId','attemptId','amount','code','observedAt'].includes(key))):r;
  await journal(safeRecord);a.lifecycle.push(safeRecord);
 }else if(log.msg.startsWith('K6_DROP_EVIDENCE ')){
  const r=JSON.parse(log.msg.slice(17));
  if(!['read','booking'].includes(r.kind)||!r.runId||!Number.isSafeInteger(r.count)||r.count<0||a.dropEvidence[r.kind])throw Error('DROP_EVIDENCE_INVALID');
  a.dropEvidence[r.kind]=r;
 }else if(log.msg.startsWith('K6_CLOCK ')){
  const r=JSON.parse(log.msg.slice(9));
  if(!['read','booking'].includes(r.kind)||!Number.isFinite(r.epoch))throw Error('CLOCK_RECORD_INVALID');
  a.epochs[r.kind]=r.epoch;
 }
}
async function available(address){
 const [host,port]=address.split(':');
 await new Promise((resolve,reject)=>{const s=createServer();s.once('error',()=>reject(Error(`CONTROL_PORT_OCCUPIED: ${address}`)));s.listen({host,port:Number(port),exclusive:true},()=>s.close(resolve));});
}
async function ownsControl(child,address){
 if(child.exitCode!==null||!child.pid)return false;
 if(process.platform!=='win32')throw Error('CONTROL_OWNER_PLATFORM_UNSUPPORTED');
 const port=Number(address.split(':')[1]);
 const script=`$p=@(${child.pid}); $all=Get-CimInstance Win32_Process; do {$old=$p.Count; $p+=@($all | Where-Object { $p -contains $_.ParentProcessId } | Select-Object -ExpandProperty ProcessId); $p=@($p|Sort-Object -Unique)} while($p.Count -ne $old); $owners=@(Get-NetTCPConnection -LocalAddress 127.0.0.1 -LocalPort ${port} -State Listen -ErrorAction SilentlyContinue | Select-Object -ExpandProperty OwningProcess); if($owners.Count -eq 1 -and $p -contains $owners[0]) {'owned'} else {'foreign'}`;
 const {stdout}=await execFileAsync(join(process.env.SystemRoot,'System32/WindowsPowerShell/v1.0/powershell.exe'),['-NoProfile','-NonInteractive','-Command',script],{windowsHide:true,timeout:10000});
 return stdout.trim()==='owned';
}
async function status(address,attributes){
 if(!['127.0.0.1:6565','127.0.0.1:6566'].includes(address))throw Error('CONTROL_ADDRESS_DENIED');
 const body=attributes?JSON.stringify({data:{type:'status',id:'default',attributes}}):undefined;
 // Fetch cấm port6566 (SANE); HTTP native chỉ phục vụ API loopback đã allowlist.
 return new Promise((resolve,reject)=>{
  const req=controlRequest(`http://${address}/v1/status`,{method:attributes?'PATCH':'GET',headers:{'Content-Type':'application/json',...(body?{'Content-Length':Buffer.byteLength(body)}:{})}},res=>{
   let text='';res.setEncoding('utf8');res.on('data',chunk=>{text+=chunk;if(text.length>65536)req.destroy(Error('CONTROL_RESPONSE_TOO_LARGE'));});
   res.on('end',()=>{try{if(res.statusCode!==200)throw Error('CONTROL_API_FAILED');resolve(JSON.parse(text).data.attributes);}catch(e){reject(e);}});
   res.on('error',reject);
  });
  req.setTimeout(2000,()=>req.destroy(Error('CONTROL_TIMEOUT')));req.on('error',reject);req.end(body);
 });
}
function lineSink(consume,onError){
 let buffer='';return new Writable({write(chunk,enc,callback){
  buffer+=chunk.toString();if(buffer.length>1024*1024){callback(Error('STREAM_LINE_BUDGET_EXCEEDED'));return;}
  const lines=buffer.split('\n');buffer=lines.pop();
  (async()=>{for(const line of lines)if(line.trim())await consume(line);})().then(()=>callback(),callback);
 },final(callback){(buffer.trim()?Promise.resolve(consume(buffer)):Promise.resolve()).then(()=>callback(),callback);}}).on('error',onError);
}
export async function startWorkers(config,prepared,model){
 if(!config.enableLoad&&!(config.offline===true&&new URL(config.baseUrl).hostname==='127.0.0.1'))throw Error('PROD_LOAD_DISABLED');
 if(config.runner!=='native')throw Error('COMPOSE_REQUIRES_VERIFIED_NATIVE_BASELINE');
 for(const address of config.controls)await available(address);
 const a=createAccumulator(),pair={workers:[],accumulator:a,model,dir:prepared.dir,aborted:false,reason:null};
 const journalPath=join(prepared.dir,'lifecycle.ndjson');
 const browserHybrid=model.workloadVersion==='full-flow-browser-v1';
 if(browserHybrid&&process.platform!=='win32')throw Error('BROWSER_PROCESS_OWNERSHIP_UNSUPPORTED');
 const fail=err=>{if(!pair.reason)pair.reason=err.message;pair.aborted=true;void stopWorkers(pair,err.message);};
 try{
  let runtimeBookingPath=prepared.workerBookingPath;
  if(browserHybrid){
   const brokerConfig=await readJson(prepared.brokerConfigPath);
   const manifest=await readJson(brokerConfig.manifestPath);
   const providerInput=await readJson(brokerConfig.providerInputPath);
   pair.browserDirectory=await privateDirectory(join(prepared.dir,`browser-runtime-${randomUUID()}`));
   pair.broker=await startProviderBroker({
    runId:model.runId,browserVUs:brokerConfig.browserVUs,maxBuyers:brokerConfig.maxBuyers,apiVUs:config.limits.readVUs,manifest,
    dispatchPath:join(prepared.dir,'broker-dispatches.ndjson'),browserRoot:pair.browserDirectory,
    providerInput,uiContract:brokerConfig.uiContract,policy:brokerConfig.policy,offline:config.offline===true,
    fixtureHandler:prepared.fixtureHandler,tokenValidUntil:prepared.tokenValidUntil,
    checkout:options=>runProviderCheckout({...options,executablePath:brokerConfig.browserExecutablePath}),
   });
   const bookingConfig=await readJson(prepared.workerBookingPath);
   bookingConfig.broker={address:pair.broker.address,token:pair.broker.token};
   runtimeBookingPath=join(prepared.dir,'booking-runtime-config.json');
   await writePrivateJson(runtimeBookingPath,bookingConfig);
  }
  for(const [i,kind] of ['read','booking'].entries()){
   const configPath=kind==='booking'&&browserHybrid?runtimeBookingPath:kind==='read'?prepared.workerReadPath:prepared.workerBookingPath;
   const allowedEnv=Object.fromEntries(['PATH','Path','SystemRoot','WINDIR','TEMP','TMP','USERPROFILE','LOCALAPPDATA'].filter(k=>process.env[k]).map(k=>[k,process.env[k]]));
   const workerConfig=browserHybrid&&kind==='booking'?await readJson(configPath):null;
   const workerEnv={...allowedEnv,K6_WORKER_CONFIG:configPath.replaceAll('\\','/')};
   if(browserHybrid&&kind==='booking'&&!workerConfig?.broker)throw Error('BROKER_RUNTIME_CONFIG_INVALID');
   const script=browserHybrid&&kind==='booking'?'browser.js':`${kind}.js`;
   const child=spawn('k6',['run','--quiet','--paused','--no-usage-report','--log-format=json','--address',config.controls[i],'--out','json=-',join(here,script)],{cwd:config.root,env:workerEnv,windowsHide:true,stdio:['ignore','pipe','pipe']});
   const worker={kind,child,address:config.controls[i],ready:false,owned:false};pair.workers.push(worker);
   worker.done=new Promise(resolve=>{child.once('error',err=>{fail(Error('K6_SPAWN_FAILED'));resolve({code:-1});});child.once('close',(code,signal)=>{worker.closed=true;if(code!==0&&!pair.aborted)fail(Error(`K6_${kind.toUpperCase()}_EXIT_${code}`));resolve({code,signal});});});
   worker.stdout=lineSink(line=>consumeMetricLine(kind,line,a),fail);child.stdout.pipe(worker.stdout);
   worker.stderr=lineSink(async line=>{
    let log;try{log=JSON.parse(line);}catch{throw Error('K6_LOG_INVALID');}
    if(log.msg?.startsWith('K6_READY ')){const r=JSON.parse(log.msg.slice(9));if(r.runId!==model.runId||r.kind!==kind)throw Error('K6_RUN_MARKER_MISMATCH');worker.ready=true;}
    await consumeLifecycleLine(line,r=>appendJournal(journalPath,r),a);
   },fail);child.stderr.pipe(worker.stderr);
  }
  const deadline=Date.now()+30000;
  for(const w of pair.workers){
   let paused=false;
   do{if(pair.aborted||w.closed)throw Error(pair.reason??'WORKER_DIED_BEFORE_READY');try{paused=(await status(w.address)).paused===true;}catch{}if(!paused)await wait(100);}while(!paused&&Date.now()<deadline);
   if(!paused)throw Error(w.closed?'WORKER_CLOSED_BEFORE_PAUSED':'WORKER_NOT_PAUSED');
   if(!await ownsControl(w.child,w.address))throw Error(w.closed?'WORKER_CLOSED_BEFORE_CONTROL_OWNED':'WORKER_CONTROL_NOT_OWNED');w.owned=true;
  }
  // Cả hai engine đang paused trước khi nhả đồng thời; clock thực được đo từ k6.
  if(prepared.tokenValidUntil&&prepared.tokenValidUntil-Date.now()<200000)throw Error('TOKEN_WINDOW_TOO_SHORT');
  await writePrivateJson(join(prepared.dir,'workers.json'),{runId:model.runId,launcherPid:process.pid,at:Date.now(),browserDirectory:pair.browserDirectory,...(pair.broker?{brokerAddress:pair.broker.address}:{}),workers:pair.workers.map(w=>({kind:w.kind,pid:w.child.pid,address:w.address}))});
  await Promise.all(pair.workers.map(w=>status(w.address,{paused:false})));
  pair.releasedAt=Date.now();
  pair.done=Promise.all(pair.workers.map(w=>w.done)).then(async codes=>{
   await Promise.all(pair.workers.flatMap(w=>[w.stdout,w.stderr]).map(s=>new Promise(resolve=>{
    if(s.writableFinished||s.destroyed)return resolve();
    s.once('finish',resolve);s.once('close',resolve);s.once('error',resolve);
   })));
   let brokerStopped=true;
   if(pair.broker){try{await pair.broker.close({deadline:Date.now()+(config.journey?.drainSeconds??60)*1000});}catch{brokerStopped=false;}}
   if(pair.broker&&!pair.broker.snapshot().closed)brokerStopped=false;
   if(browserHybrid&&pair.workers.some(w=>a.dropEvidence[w.kind]?.runId!==model.runId)){pair.aborted=true;pair.reason??='DROPS_UNKNOWN';}
   if(browserHybrid&&Object.values(a.dropEvidence).some(evidence=>evidence.count>0)){pair.aborted=true;pair.reason??='DROPPED_ITERATIONS';}
   const browserStopped=!browserHybrid||await browserProcessesStopped(pair.browserDirectory);
   if(!browserStopped){pair.aborted=true;pair.reason??='BROWSER_PROCESSES_NOT_CONFIRMED_STOPPED';}
   if(!brokerStopped){pair.aborted=true;pair.reason??='BROKER_NOT_CONFIRMED_STOPPED';}
   const workersStopped=pair.workers.every(w=>w.closed)&&brokerStopped&&browserStopped;
   await writePrivateJson(join(prepared.dir,'stopped.json'),{runId:model.runId,at:Date.now(),workersStopped,k6Stopped:pair.workers.every(w=>w.closed),brokerStopped,browserProcessesStopped:browserStopped,forced:pair.forced??false});
   return {codes,accumulator:a,aborted:pair.aborted,reason:pair.reason,workersStopped,k6Stopped:pair.workers.every(w=>w.closed),brokerStopped,browserProcessesStopped:browserStopped,dropEvidence:a.dropEvidence};
  });
  return pair;
 }catch(err){await stopWorkers(pair,err.message);throw err;}
}
export function evaluateRunGate(model,stats,observations){
 const result=aggregateRun(model,stats.buckets??[],stats.lifecycle??[],observations,stats.epochs??{});
 return {allowed:result.status==='PASS',reasons:result.reasons};
}

export async function runCampaign(config,services){
 const results=[];
 for(let level=1;level<=config.maxLevel;level++){
  const model=(config.workload==='full-flow-browser'?buildBrowserHybridModel:config.workload==='full-flow'?buildFullFlowModel:buildRunModel)(config,level);let raw,baseline,result;
  try{
   const prepared=await services.prepare(model);
   baseline=await services.baseline();
   if(!baseline.healthy)throw Error('BASELINE_NOT_HEALTHY');
   raw=await services.run(model,prepared,baseline);
   const cleanup=await services.reconcile(model,raw,prepared);
   result=await services.score(model,raw,baseline);result.cleanup=cleanup;
   if(cleanup.unresolved?.length||cleanup.foreignActivity||!(cleanup.seatReleaseVerified||cleanup.journeyResolved)){result.status='INVALID';result.reasons=[...(result.reasons??[]),'CLEANUP_UNRESOLVED'];}
  }catch(e){await services.stop(e.message);result={runId:model.runId,level,status:'ABORTED',reasons:[e.message]};}
  results.push(result);await services.save(result);
  if(result.status!=='PASS'){await services.stop('CAMPAIGN_GATE_FAILED');break;}
 }
 return results;
}

export async function stopWorkers(pair,reason){
 if(pair.stopping)return pair.stopping;
 pair.aborted=true;pair.reason??=reason;
 if(pair.broker){await pair.broker.close({abort:true,deadline:Date.now()+(pair.graceSeconds??60)*1000}).catch(()=>{});}
 pair.stopping=Promise.all(pair.workers.filter(w=>!w.closed).map(async w=>{
  try{
   if(!w.owned||!await ownsControl(w.child,w.address))throw Error('CONTROL_OWNER_LOST');
   await status(w.address,{stopped:true});
   await Promise.race([w.done,wait(5000)]);
   if(!w.closed)throw Error('WORKER_STOP_TIMEOUT');
  }catch{
   pair.forced=true;
   if(w.child.pid&&w.child.exitCode===null){
    if(process.platform==='win32')await execFileAsync(join(process.env.SystemRoot,'System32/taskkill.exe'),['/PID',String(w.child.pid),'/T','/F'],{windowsHide:true}).catch(()=>{});
    else w.child.kill('SIGTERM');
   }
  }
 }));return pair.stopping;
}
