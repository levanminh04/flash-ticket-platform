import { resolve,join,dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { readFile,readdir } from 'node:fs/promises';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { readConfig } from './config.mjs';
import { buildRunModel,buildFullFlowModel,buildBrowserHybridModel,buildBrowserHybridSmokeModel } from './shared/model.js';
import { readJson,writePrivateJson,withRunLock,privateBytes } from './state.mjs';
import { seedBuyers } from './seed-buyers.mjs';
import { seedEvents,assertFixtureReady } from './seed-events.mjs';
import { loginWithPkce,refreshSession,assertSessionWindow } from './auth.mjs';
import { prepareRun } from './prepare.mjs';
import { requestApi,wait } from './api.mjs';
import { observeBaseline,evaluateObservation } from './observe.mjs';
import { startWorkers,stopWorkers,runCampaign } from './run.mjs';
import { reconcileRun } from './reconcile.mjs';
import { aggregateRun,writeReport } from './report.mjs';
import { doctor } from './doctor.mjs';
import { calibrateGenerator,calibrationMatches } from './calibrate.mjs';
import { selectedRunModel,recoverIntents } from './recovery.mjs';
import { browserProcessesStopped } from './browser-process.mjs';
const rootDefault=resolve(dirname(fileURLToPath(import.meta.url)),'../..');
const exec=promisify(execFile);
const commands=['doctor','calibrate','plan','seed-buyers','seed-events','prepare','smoke','run','cleanup','report'];
export function smokeModel(config){
 if(config.workload==='full-flow-browser')return buildBrowserHybridSmokeModel(config);
 const stages=[{duration:'2s',target:1},{duration:'2s',target:1},{duration:'2s',target:0}];
 return {runId:`${config.runId}-smoke`,level:0,startRate:0,readRate:1,bookingRate:1,totalSeconds:6,graceSeconds:10,readIntentBound:4,bookingIntentBound:4,eventSeatBudget:Array(10).fill(2),stagesRead:stages,stagesBooking:stages};
}
async function fixtureFor(config,model){
 const state=await readJson(join(config.paths.fixture,'events.json'));
 const choices=Object.entries(state.generations).filter(([,events])=>events.length===10&&events.every((e,i)=>e.ready&&e.seatIds.length>=model.eventSeatBudget[i]));
 if(!choices.length)throw Error('FIXTURE_GENERATION_NOT_LARGE_ENOUGH');
 // Chọn thế hệ nhỏ nhất đủ tải, không tự tạo thế hệ khác trong lúc chạy.
 choices.sort((a,b)=>a[1].reduce((n,e)=>n+e.seatIds.length,0)-b[1].reduce((n,e)=>n+e.seatIds.length,0));
 return choices[0][1];
}
async function sessionPool(config){
 const store=await readJson(join(config.paths.fixture,'buyers.json')),sessions=[];
 for(const buyer of store.buyers.slice(0,config.limits.bookingVUs)){
  await wait(1000/config.pacing.login);const s=await loginWithPkce(config,buyer);
  if(s.subject!==buyer.subject||!s.roles.includes('BUYER')||s.roles.some(r=>['ADMIN','ORGANIZER'].includes(r)))throw Error('CLEANUP_BUYER_MISMATCH');sessions.push(s);
 }
 return sessions;
}
export async function cleanupState(config,runId,raw){
 const dir=join(config.paths.fixture,'runs',runId);
 const worker=await readJson(join(dir,'booking-config.json'));
 if(worker.model.runId!==runId)throw Error('RECOVERY_RUN_MISMATCH');
 if(worker.model.workloadVersion==='full-flow-browser-v1'){
  const metadata=await readJson(join(dir,'workers.json'),null),marker=metadata?.browserDirectory;
  if(metadata?.runId!==runId||typeof marker!=='string'||dirname(resolve(marker))!==resolve(dir)||!await browserProcessesStopped(marker))throw Error('BROWSER_PROCESSES_NOT_CONFIRMED_STOPPED');
 }
 const saved=raw??await readJson(join(dir,'result-private.json'),null);
 if(!saved?.workersStopped){
  // Sau crash chỉ đối soát khi không còn k6 nào; không kill tiến trình không rõ chủ.
  if(process.platform!=='win32')throw Error('WORKERS_NOT_CONFIRMED_STOPPED');
  const check=await exec(join(process.env.SystemRoot,'System32/WindowsPowerShell/v1.0/powershell.exe'),['-NoProfile','-NonInteractive','-Command',"@(Get-Process k6 -ErrorAction SilentlyContinue).Count"],{windowsHide:true,timeout:10000});
  if(check.stdout.trim()!=='0')throw Error('WORKERS_NOT_CONFIRMED_STOPPED');
 }
 const sessions=await sessionPool({...config,limits:{...config.limits,bookingVUs:worker.limits.bookingVUs}});
 const manifest=await readJson(join(dir,'intents.json'));
 const journal=await readFile(join(dir,'lifecycle.ndjson'),'utf8').catch(error=>{if(error.code==='ENOENT'&&!saved?.lifecycle?.length)throw Error('RECOVERY_JOURNAL_MISSING');throw error;});
 const intents=recoverIntents(manifest,journal,runId,sessions.length);
 const result=await reconcileRun(config,{workersStopped:true,intents,sessions},async req=>{
  if(req.token){
   const session=sessions.find(s=>s.accessToken===req.token);
   if(!session)throw Error('CLEANUP_SESSION_MISSING');
   if(session.expiresAt-Date.now()<30000){
    const refreshed=await refreshSession(config,session);
    if(refreshed.subject!==session.subject)throw Error('CLEANUP_BUYER_MISMATCH');
    Object.assign(session,refreshed);req={...req,token:session.accessToken};
   }
   assertSessionWindow(session,Date.now(),15);
  }
  return requestApi(config,{origin:'app',...req});
 });
 await writePrivateJson(join(dir,'cleanup.json'),result);return result;
}
export async function runMeasured(config,prepared,model,baseline,{start=startWorkers,stop=stopWorkers,observe=observeBaseline,observationGate=evaluateObservation,waitImpl=wait}={}){
 const used=join(prepared.dir,'started.json');
 return withRunLock(join(prepared.dir,'run.lock'),async()=>{
  if(await readJson(used,null))throw Error('RUN_ID_ALREADY_USED');
  await writePrivateJson(used,{runId:model.runId,at:Date.now()});
  let pair,interrupted=false;
  const onSignal=()=>{interrupted=true;if(pair)void stop(pair,'USER_INTERRUPTED');};
  process.once('SIGINT',onSignal);process.once('SIGTERM',onSignal);
  try{
   pair=await start(config,prepared,model);
   if(interrupted)await stop(pair,'USER_INTERRUPTED');
   let finished=false;pair.done.finally(()=>{finished=true;}).catch(()=>{});
   while(!finished){
    try{
     const obs=await observe(config);pair.accumulator.observations.push(obs);
     await writePrivateJson(join(prepared.dir,'checkpoint.json'),{buckets:[...pair.accumulator.buckets.values()],epochs:pair.accumulator.epochs,observations:pair.accumulator.observations,aborted:true,reason:'INCOMPLETE_CRASH_CHECKPOINT',workersStopped:false});
     const gate=observationGate(config,baseline,obs);if(!gate.allowed)await stop(pair,gate.reasons.join(','));
     const size=await privateBytes(prepared.dir);if(size>config.limits.maxOutputMiB*1024*1024)await stop(pair,'OUTPUT_BUDGET_EXCEEDED');
     const bookings=pair.accumulator.lifecycle.filter(r=>['full-flow','full-flow-browser'].includes(config.workload)?r.type==='booking_outcome':r.type==='outcome');
     if(Date.now()-pair.releasedAt>=10000&&bookings.length>=20){
      const timings=bookings.map(r=>r.duration).sort((a,b)=>a-b);
      if(timings[Math.ceil(timings.length*.95)-1]>=5000)await stop(pair,'BOOKING_LATENCY_GUARD');
     }
     if(Date.now()-pair.releasedAt>(model.totalSeconds+model.graceSeconds+10)*1000)await stop(pair,'RUN_DEADLINE_EXCEEDED');
    }catch(e){await stop(pair,e.message);}
    if(!finished)await waitImpl(config.observation.intervalSeconds*1000);
   }
   const done=await pair.done;
   const raw={...done,buckets:[...done.accumulator.buckets.values()],lifecycle:done.accumulator.lifecycle,epochs:done.accumulator.epochs,observations:done.accumulator.observations,workersStopped:done.workersStopped===true,forced:pair.forced??false};
   delete raw.accumulator;await writePrivateJson(join(prepared.dir,'result-private.json'),raw);return raw;
  }finally{
   process.off('SIGINT',onSignal);process.off('SIGTERM',onSignal);
   if(pair&&!pair.workers.every(w=>w.closed))await stop(pair,'RUN_FINALIZER');
  }
 });
}
export async function main(args,{root=rootDefault,print=console.log,locked=false}={}) {
 if(args.length!==1||!commands.includes(args[0]))throw Error(`CLI_ARGUMENTS: ${commands.join('|')}`);
 if(args[0]==='doctor'){print(JSON.stringify(await doctor(root),null,2));return;}
 const command=args[0],purpose=command==='calibrate'?'calibrate':command==='plan'?'plan':command.startsWith('seed')?'seed':command==='run'||command==='smoke'?'run':command==='cleanup'?'cleanup':command==='report'?'plan':'prepare';
 let c=await readConfig(root,purpose);
 if(!locked&&!['plan','report'].includes(command))return withRunLock(join(c.paths.fixture,'operation.lock'),()=>main(args,{root,print,locked:true}));
 if(c.workload==='full-flow'&&['seed-buyers','seed-events','prepare','smoke','run'].includes(command)){
  if(c.checkoutProtocolVerified!==true)throw Error('CHECKOUT_PROTOCOL_UNVERIFIED');
  if(!c.journey.emailRouteConfirmed)throw Error('TEST_EMAIL_ROUTE_UNCONFIRMED');
 }
 if(['prepare','smoke','run','seed-events'].includes(command)){
  const runs=await readdir(join(c.paths.fixture,'runs'),{withFileTypes:true}).catch(error=>{if(error.code==='ENOENT')return [];throw error;});
  for(const entry of runs.filter(e=>e.isDirectory())){
   const path=join(c.paths.fixture,'runs',entry.name);
   if(await readJson(join(path,'started.json'),null)){
    const cleaned=await readJson(join(path,'cleanup.json'),null);
    if(!cleaned||cleaned.unresolved?.length||cleaned.foreignActivity||!(cleaned.journeyResolved||cleaned.seatReleaseVerified))throw Error('PREVIOUS_RUN_CLEANUP_REQUIRED');
   }
  }
 }
 if(command==='smoke')c={...c,limits:{...c.limits,readVUs:c.workload==='full-flow-browser'?1:Math.min(c.limits.readVUs,2),bookingVUs:c.workload==='full-flow-browser'?1:Math.min(c.limits.bookingVUs,2)}};
 if(command==='calibrate'){print(JSON.stringify(await calibrateGenerator(c),null,2));return;}
 if(command==='plan'){
  const modelForLevel=c.workload==='full-flow-browser'?buildBrowserHybridModel:c.workload==='full-flow'?buildFullFlowModel:buildRunModel;
  print(JSON.stringify({target:c.baseUrl,workloadVersion:c.workload==='full-flow-browser'?'full-flow-browser-v1':c.workload==='full-flow'?'full-flow-v1':'booking-hold-v1',...(c.workload==='full-flow-browser'?{protocol:'api-first-browser-hybrid',smoke:smokeModel(c)}:{}),loadEnabled:c.enableLoad,writesEnabled:c.enableWrites,fixtureId:c.fixtureId??'NOT_SET',levels:Array.from({length:c.maxLevel},(_,i)=>modelForLevel(c,i+1)),note:'Offline plan only; no requests or production changes.'},null,2));return;
 }
 if(command==='seed-buyers'){print(JSON.stringify(await seedBuyers(c,c.workload==='full-flow-browser'?c.browser.vus:c.limits.bookingVUs??c.limits.maxBuyers)));return;}
 if(command==='seed-events'){
  const pilot=await readJson(join(c.paths.fixture,'smoke.json'),null);
  const isPilot=!pilot?.passed||!pilot.cleanupVerified;
  const builder=c.workload==='full-flow-browser'?buildBrowserHybridModel:c.workload==='full-flow'?buildFullFlowModel:buildRunModel;
  const model=isPilot?(c.workload==='full-flow-browser'?smokeModel(c):{...builder(c,1),eventSeatBudget:Array(10).fill(3),bookingIntentBound:2}):builder(c,c.maxLevel);
  const organizerSession=await loginWithPkce(c,c.credentials.organizer),adminSession=await loginWithPkce(c,c.credentials.admin);
  if(!organizerSession.roles.includes('ORGANIZER')||!adminSession.roles.includes('ADMIN'))throw Error('SEED_ROLE_MISMATCH');
  const events=await seedEvents(c,model,{organizerSession,adminSession},isPilot?'pilot':`level-${c.maxLevel}`);
  print(JSON.stringify({events:events.map(e=>e.eventId),seats:events.reduce((n,e)=>n+e.seatIds.length,0)}));return;
 }
 if(command==='prepare'){
  const model=(c.workload==='full-flow-browser'?buildBrowserHybridModel:c.workload==='full-flow'?buildFullFlowModel:buildRunModel)(c,c.maxLevel),fixtures=await fixtureFor(c,model);
  await assertFixtureReady(c,fixtures,model);
  const prepared=await prepareRun(c,model,fixtures);print(JSON.stringify({runId:model.runId,path:prepared.dir}));return;
 }
 if(command==='cleanup'){
  const result=await cleanupState(c,selectedRunModel(c).runId);print(JSON.stringify({cancelled:result.cancelled,unresolved:result.unresolved.length,released:result.seatReleaseVerified}));return;
 }
 if(command==='report'){
  const model=selectedRunModel(c),runId=model.runId,dir=join(c.paths.fixture,'runs',runId);
  let raw=await readJson(join(dir,'result-private.json'),null);
  if(!raw){
   raw=await readJson(join(dir,'checkpoint.json'));
   const text=await readFile(join(dir,'lifecycle.ndjson'),'utf8');
   if(text&&!text.endsWith('\n'))throw Error('RECOVERY_JOURNAL_TRUNCATED');
   raw.lifecycle=text.split('\n').filter(Boolean).map(line=>JSON.parse(line));
  }
  const r=aggregateRun(model,raw.buckets,raw.lifecycle,raw.observations,raw.epochs);
  if(raw.aborted){r.status='ABORTED';r.reasons.push(raw.reason??'INCOMPLETE_RUN');}
  r.cleanup=await readJson(join(c.paths.fixture,'runs',runId,'cleanup.json'),null);
  print(JSON.stringify(await writeReport(c,r)));return;
 }
 const version=await exec('k6',['version'],{windowsHide:true});if(!/v1\.7\.1\b/.test(version.stdout))throw Error('K6_VERSION_MISMATCH');
 if(c.runner!=='native')throw Error('COMPOSE_NOT_RUNTIME_VERIFIED');
 // Chứng nhận calibration là bằng chứng do quy trình kiểm thử tạo, không phải env override.
 const calibration=await readJson(join(c.paths.fixture,'calibration.json'),null);
 if(command==='smoke'){
  const model=smokeModel(c),f=await fixtureFor(c,model);await assertFixtureReady(c,f,model);
  const prepared=await prepareRun(c,model,f),baseline=await observeBaseline(c);
  const gate=evaluateObservation(c,baseline,baseline);if(!gate.allowed)throw Error(gate.reasons.join(','));
  const raw=await runMeasured(c,prepared,model,baseline);
  const cleanup=await cleanupState(c,model.runId,raw);
  const sent=raw.lifecycle.filter(r=>r.type==='sent'),outcomes=raw.lifecycle.filter(r=>r.type==='outcome');
  const readStarts=raw.buckets.filter(b=>b.kind==='read').reduce((n,b)=>n+b.started,0);
  const hybrid=c.workload==='full-flow-browser',score=hybrid?aggregateRun(model,raw.buckets,raw.lifecycle,raw.observations,raw.epochs):null;
  const proof={runId:model.runId,workloadVersion:model.workloadVersion??'booking-hold-v1',target:c.baseUrl,at:Date.now(),passed:!raw.aborted&&raw.workersStopped===true&&(hybrid?score.status==='PASS':sent.length>0&&outcomes.length===sent.length&&outcomes.every(r=>r.outcome==='success')&&readStarts>0),cleanupVerified:hybrid?cleanup.journeyResolved:cleanup.seatReleaseVerified,readVUs:c.limits.readVUs,bookingVUs:c.limits.bookingVUs};
  await writePrivateJson(join(c.paths.fixture,'smoke.json'),proof);print(JSON.stringify(proof));return;
 }
 if(!calibrationMatches(c,calibration))throw Error('GENERATOR_CALIBRATION_REQUIRED');
 const smoke=await readJson(join(c.paths.fixture,'smoke.json'),null);
 if(!smoke?.passed||!smoke.cleanupVerified||smoke.target!==c.baseUrl||!Number.isFinite(smoke.at)||Date.now()-smoke.at>86400000||smoke.at>Date.now())throw Error('PRODUCTION_SMOKE_REQUIRED');
 let current;
 const results=await runCampaign(c,{
  prepare:async model=>{const f=await fixtureFor(c,model);await assertFixtureReady(c,f,model);current=await prepareRun(c,model,f);return current;},
  baseline:()=>observeBaseline(c),run:(model,p,b)=>runMeasured(c,p,model,b),
  reconcile:(model,raw)=>cleanupState(c,model.runId,raw),
  score:async(model,raw)=>{const r=aggregateRun(model,raw.buckets,raw.lifecycle,raw.observations,raw.epochs);if(raw.aborted){r.status='ABORTED';r.reasons.push(raw.reason);}return r;},
  stop:async()=>{},save:r=>writeReport(c,r),
 });
 print(JSON.stringify(results.map(r=>({level:r.level,status:r.status,reasons:r.reasons}))));
}
if(process.argv[1]&&resolve(process.argv[1])===fileURLToPath(import.meta.url))main(process.argv.slice(2)).catch(e=>{console.error(e.message.replace(/https?:\/\/\S+/g,'[URL]'));process.exitCode=1;});
