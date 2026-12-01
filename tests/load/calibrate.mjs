import {createServer} from 'node:http';
import {readFileSync} from 'node:fs';
function calibrationContractHash(c){
 if(c.uiContractHash)return c.uiContractHash;
 if(c.workload!=='full-flow-browser'||!c.paths?.fixture)return null;
 try{return createHash('sha256').update(readFileSync(join(c.paths.fixture,'vnpay-ui-contract.json'))).digest('hex');}catch(error){if(error.code==='ENOENT')return null;throw Error('BROWSER_UI_CONTRACT_UNREADABLE');}
}
import {randomUUID,createHash} from 'node:crypto';
import {join,dirname} from 'node:path';
import {fileURLToPath} from 'node:url';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {writePrivateJson,withRunLock,privateBytes} from './state.mjs';
import {startWorkers,stopWorkers} from './run.mjs';
import {createBrowserFixtureHandler,fixtureUiContract} from './local-browser-fixture.mjs';
import {buildRunModel,buildBrowserHybridModel,allocateSeat,makeIntent} from './shared/model.js';
import {wait} from './api.mjs';
const execute=promisify(execFile);
export function calibrationIdentity(c){return createHash('sha256').update(JSON.stringify({target:c.baseUrl,fixtureId:c.fixtureId,maxLevel:c.maxLevel,workloadVersion:c.workload==='full-flow-browser'?'full-flow-browser-v1':c.workload==='full-flow'?'full-flow-v1':'booking-hold-v1',journey:['full-flow','full-flow-browser'].includes(c.workload)?c.journey:null,browser:c.workload==='full-flow-browser'?c.browser:null,uiContractHash:calibrationContractHash(c),readVUs:c.limits.readVUs,bookingVUs:c.limits.bookingVUs,sampleEvery:c.sampleEvery,timeout:c.requestTimeoutSeconds,k6:'1.7.1',node:process.versions.node})).digest('hex');}
export function calibrationMatches(c,p,now=Date.now()){
 const workloadVersion=c.workload==='full-flow-browser'?'full-flow-browser-v1':c.workload==='full-flow'?'full-flow-v1':'booking-hold-v1';
 if(c.workload==='full-flow-browser'&&(!p?.browser||p.browser.completed<3||p.browser.workersStopped!==true||p.drops!==0||p.browser.uiContractHash!==calibrationContractHash(c)))return false;
 return !!(p?.scope==='local-generator-only'&&p.verified===true&&p.workloadVersion===workloadVersion&&p.identity===calibrationIdentity(c)&&Number.isFinite(p.at)&&p.at<=now&&now-p.at<=86400000&&(c.workload!=='full-flow'||(c.checkoutProtocolVerified===true&&JSON.stringify(p.journey)===JSON.stringify(c.journey))));
}
export async function calibrateGenerator(c,{sampleHost}={}){
 if(c.workload==='full-flow')throw Error(c.checkoutProtocolVerified===true?'FULL_FLOW_CALIBRATION_UNAVAILABLE':'CHECKOUT_PROTOCOL_UNVERIFIED');
 const browserHybrid=c.workload==='full-flow-browser',workloadVersion=browserHybrid?'full-flow-browser-v1':'booking-hold-v1';
 return withRunLock(join(c.paths.fixture,'calibrate.lock'),async()=>{
  await writePrivateJson(join(c.paths.fixture,'calibration.json'),{scope:'local-generator-only',workloadVersion,verified:false,at:Date.now(),identity:calibrationIdentity(c),reason:'CALIBRATION_IN_PROGRESS_OR_INTERRUPTED'});
  const version=await execute('k6',['version'],{windowsHide:true,timeout:5000});if(!/v1\.7\.1\b/.test(version.stdout))throw Error('K6_VERSION_MISMATCH');
  if(!c.observation.networkAdapter)throw Error('K6_NETWORK_ADAPTER_REQUIRED');
  const target=(browserHybrid?buildBrowserHybridModel:buildRunModel)(c,c.maxLevel),runId=`calibration-${randomUUID()}`,dir=join(c.paths.fixture,'calibration',runId);
  const stages=rate=>[{duration:'5s',target:Math.min(rate,100)},{duration:'5s',target:Math.min(rate,100)},{duration:'10s',target:rate},{duration:'10s',target:rate},{duration:'5s',target:0}];
  const model={...target,runId,totalSeconds:35,graceSeconds:10,stagesRead:stages(target.readRate),stagesBooking:stages(target.bookingRate)};
  const fixtures=Array.from({length:10},(_,i)=>({eventId:randomUUID(),sectorId:randomUUID(),ticketTypeId:randomUUID(),seatIds:Array.from({length:target.eventSeatBudget[i]},()=>randomUUID())}));
  const manifest=Array.from({length:target.bookingRate*35+10},(_,i)=>({...makeIntent(runId,i,null,allocateSeat(model,fixtures,i),randomUUID()),...(browserHybrid?{workloadVersion,paymentKey:randomUUID()}:{} )}));
  const manifestPath=join(dir,'intents.json'),sessionsDirectory=join(dir,'sessions');
  await writePrivateJson(manifestPath,manifest);
  for(let i=1;i<=(browserHybrid?c.browser.vus:c.limits.bookingVUs);i++)await writePrivateJson(join(sessionsDirectory,`${i}.json`),{subject:`local-${i}`,email:`local-${i}@example.invalid`,accessToken:'local-only',expiresAt:Date.now()+600000});
  const browserFixture=browserHybrid?createBrowserFixtureHandler(fixtures):null;
  const server=browserHybrid?null:createServer((req,res)=>{
   let text='';req.on('data',chunk=>{text+=chunk;if(text.length>16384)req.destroy();});
   req.on('end',()=>{
    res.setHeader('Content-Type','application/json');
    if(req.method==='POST'){
     try{const b=JSON.parse(text),f=fixtures.find(f=>f.eventId===b.eventId);if(!f)throw Error('UNKNOWN_EVENT');res.statusCode=201;res.end(JSON.stringify({orderId:randomUUID(),eventId:f.eventId,state:'PENDING_PAYMENT',expiresAt:new Date(Date.now()+600000).toISOString(),items:[{sectorId:f.sectorId,ticketTypeId:f.ticketTypeId,quantity:1,seats:[{seatId:b.selection.seatIds[0]}]}]}));}catch{res.statusCode=400;res.end('{}');}
    }else if(['/api/v1/categories','/api/v1/venues'].includes(req.url))res.end('[]');
    else res.end(JSON.stringify({eventId:fixtures[0].eventId,mode:'SEAT_MAP',seatMap:{sectors:[]},items:[],nextCursor:null,totalLiveEvents:1,featured:[],upcoming:[],seats:[],sectors:[],ticketTypes:[]}));
   });
  });
  let pair;const samples=[];
  const baseUrl=`http://127.0.0.1:${c.calibrationPort??18090}`;
  try{
   if(server)await new Promise((resolve,reject)=>{server.once('error',reject);server.listen(c.calibrationPort??18090,'127.0.0.1',resolve);});
   const worker={offline:true,baseUrl,...(browserHybrid?{workload:'full-flow-browser',browser:c.browser,journey:c.journey}:{}),limits:{...c.limits,bookingVUs:browserHybrid?c.browser.vus:c.limits.bookingVUs},sampleEvery:c.sampleEvery,requestTimeoutSeconds:c.requestTimeoutSeconds,model,fixtures,manifestPath:manifestPath.replaceAll('\\','/'),sessionsDirectory:sessionsDirectory.replaceAll('\\','/')};
   const workerReadPath=join(dir,'read.json'),workerBookingPath=join(dir,'booking.json');
   await writePrivateJson(workerReadPath,worker);await writePrivateJson(workerBookingPath,worker);
   let brokerConfigPath,tokenValidUntil;
   if(browserHybrid){
    const providerInputPath=join(dir,'provider-input.json');brokerConfigPath=join(dir,'broker-config.json');tokenValidUntil=Date.now()+600000;
    await writePrivateJson(providerInputPath,{cardNumber:'LOCAL_CARD',cardholder:'Local Fixture',issueDate:'01/26',otp:'LOCAL_OTP'});
    await writePrivateJson(brokerConfigPath,{runId,browserVUs:c.browser.vus,maxBuyers:c.browser.vus,manifestPath:manifestPath.replaceAll('\\','/'),providerInputPath:providerInputPath.replaceAll('\\','/'),browserExecutablePath:c.browser.executablePath,uiContract:fixtureUiContract,policy:{mode:'offline',fixtureOrigin:baseUrl}});
   }
   if(await privateBytes(dir)>c.limits.maxOutputMiB*1024*1024)throw Error('OUTPUT_BUDGET_EXCEEDED');
   pair=await startWorkers({...c,offline:true,baseUrl},{dir,workerReadPath,workerBookingPath,...(browserHybrid?{brokerConfigPath,fixtureHandler:browserFixture.handler,tokenValidUntil}:{})},model);
   let done=false;pair.done.finally(()=>{done=true;}).catch(()=>{});
   while(!done){
    const sample=sampleHost?{stdout:JSON.stringify(await sampleHost())}:await execute(join(process.env.SystemRoot,'System32/WindowsPowerShell/v1.0/powershell.exe'),['-NoProfile','-NonInteractive','-File',join(dirname(fileURLToPath(import.meta.url)),'observe-local.ps1'),'-AdapterName',c.observation.networkAdapter],{windowsHide:true,timeout:8000});
    const host=JSON.parse(sample.stdout);samples.push(host);
    if(!Number.isFinite(host.hostCpuPct)||!Number.isFinite(host.hostMemoryPct)||host.hostCpuPct>=c.observation.cpuMax||host.hostMemoryPct>=c.observation.memoryMax)await stopWorkers(pair,'CALIBRATION_HOST_LIMIT');
    if(await privateBytes(dir)>c.limits.maxOutputMiB*1024*1024)await stopWorkers(pair,'OUTPUT_BUDGET_EXCEEDED');
    if(Date.now()-pair.releasedAt>55000)await stopWorkers(pair,'CALIBRATION_DEADLINE');
    if(!done)await wait(1000);
   }
   const result=await pair.done,a=result.accumulator;
   const rates={};
   for(const kind of ['read','booking']){
    const epoch=a.epochs[kind],start=Math.ceil((epoch+20000)/1000),end=Math.floor((epoch+30000)/1000),seconds=end-start;
    const buckets=[...a.buckets.values()].filter(b=>b.kind===kind&&b.second>=start&&b.second<end&&(!browserHybrid||kind==='read'||(b.lane==='browser'&&b.endpoint==='journey')));
    rates[kind]={startsPerSecond:seconds>0?buckets.reduce((n,b)=>n+b.started,0)/seconds:0,errors:buckets.reduce((n,b)=>n+b.errors,0)};
   }
   const drops=[...a.buckets.values()].reduce((n,b)=>n+b.drops,0);
   const browserEvidence=browserHybrid?{completed:a.lifecycle.filter(r=>r.type==='transaction_completed').length,workersStopped:result.workersStopped===true&&result.browserProcessesStopped===true,providerSubmissions:browserFixture.submitted.size,uiContractHash:calibrationContractHash(c)}:null;
   const verified=(!browserHybrid||(browserEvidence.completed>=3&&browserEvidence.workersStopped&&browserEvidence.providerSubmissions===browserEvidence.completed))&&!result.aborted&&samples.length>0&&drops===0&&rates.read.startsPerSecond>=target.readRate*.99&&rates.booking.startsPerSecond>=target.bookingRate*.99&&rates.read.errors===0&&rates.booking.errors===0;
   const proof={scope:'local-generator-only',workloadVersion,verified,at:Date.now(),identity:calibrationIdentity(c),...(browserEvidence?{browser:browserEvidence}:{}),reason:result.reason,rates,drops,samples,readVUs:c.limits.readVUs,bookingVUs:browserHybrid?c.browser.vus:c.limits.bookingVUs,target:c.baseUrl,limits:['Synthetic small HTTP loopback responses, not production payload or TLS/network capacity','Mock server shares generator CPU','Production observation and per-level gates remain mandatory']};
   await writePrivateJson(join(c.paths.fixture,'calibration.json'),proof);return proof;
  }finally{
   if(pair&&!pair.workers.every(w=>w.closed)){await stopWorkers(pair,'CALIBRATION_FINALIZER');await pair.done;}
   if(server){server.closeAllConnections();if(server.listening)await new Promise(resolve=>server.close(resolve));}
  }
 });
}
