import { join } from 'node:path';
import { readdir } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { loginWithPkce,refreshSession,assertSessionWindow } from './auth.mjs';
import { readJson,writePrivateJson } from './state.mjs';
import { requestApi,requireStatus,wait } from './api.mjs';
import { allocateSeat,makeIntent } from './shared/model.js';
import { workerConfig,readProviderUiContract } from './config.mjs';

export async function prepareRun(config,model,fixtures,{login=loginWithPkce,refresh=refreshSession,api,waitImpl=wait}={}) {
 if(!config.enableWrites)throw Error('PROD_WRITES_DISABLED');
 if(await readJson(join(config.paths.fixture,'runs',model.runId,'started.json'),null))throw Error('RUN_ID_ALREADY_USED');
 const browserHybrid=model.workloadVersion==='full-flow-browser-v1';
 const providerUi=browserHybrid?await readProviderUiContract(config):null;
 const n=browserHybrid?(model.level===0?1:config.browser?.vus):config.limits.bookingVUs;
 if(!Number.isInteger(n)||n<1||n>config.limits.maxBuyers||!Number.isInteger(config.limits.readVUs))throw Error('VU_BUYER_BUDGET_INVALID');
 const store=await readJson(join(config.paths.fixture,'buyers.json'));
 if(store.fixtureId!==config.fixtureId||store.buyers.length<n||store.buyers.slice(0,n).some(b=>!b.ready))throw Error('BUYERS_NOT_READY');
 const dir=join(config.paths.fixture,'runs',model.runId),sessionsDirectory=join(dir,'sessions');
 const sessions=[];
 for(const b of store.buyers.slice(0,n)){
  await waitImpl(1000/config.pacing.login);const s=await login(config,b);
  if(s.subject!==b.subject||!s.roles.includes('BUYER')||s.roles.some(r=>['ADMIN','ORGANIZER'].includes(r)))throw Error('BUYER_SESSION_INVALID');
  requireStatus(await (api?api({method:'GET',path:'/api/v1/me',token:s.accessToken}):requestApi(config,{origin:'app',method:'GET',path:'/api/v1/me',token:s.accessToken})),200);
  sessions.push(s);
 }
 for(let i=0;i<sessions.length;i++){
  if(sessions[i].expiresAt-Date.now()<220000){await waitImpl(1000/config.pacing.login);sessions[i]=await refresh(config,sessions[i]);}
 }
 for(const s of sessions)assertSessionWindow(s,Date.now(),220);
 for(let i=0;i<sessions.length;i++){
  const {subject,email,accessToken,expiresAt}=sessions[i];await writePrivateJson(join(sessionsDirectory,`${i+1}.json`),{subject,email,accessToken,expiresAt});
 }
 const manifest=[],consumedSeatIds=new Set();
 const fullFlow=model.workloadVersion==='full-flow-v1'||browserHybrid;
 if(fullFlow){
  const runsDirectory=join(config.paths.fixture,'runs');
  const runs=await readdir(runsDirectory,{withFileTypes:true}).catch(error=>{if(error.code==='ENOENT')return [];throw error;});
  for(const entry of runs.filter(item=>item.isDirectory())){
   if(entry.name===model.runId)continue;
   const previousRun=join(runsDirectory,entry.name),started=await readJson(join(previousRun,'started.json'),null);
   const cleanup=await readJson(join(previousRun,'cleanup.json'),null);
   if(started&&(!cleanup||cleanup.unresolved?.length||cleanup.foreignActivity||!(cleanup.journeyResolved||cleanup.seatReleaseVerified)))throw Error('PRIOR_JOURNEY_UNRESOLVED');
   for(const seatId of cleanup?.consumedSeatIds??[])consumedSeatIds.add(seatId);
  }
 }
 const deterministicKey=(purpose,index)=>{
  const bytes=createHash('sha256').update(`${purpose}\0${model.runId}\0${index}`).digest().subarray(0,16);
  bytes[6]=(bytes[6]&15)|64;bytes[8]=(bytes[8]&63)|128;const hex=bytes.toString('hex');
  return `${hex.slice(0,8)}-${hex.slice(8,12)}-${hex.slice(12,16)}-${hex.slice(16,20)}-${hex.slice(20)}`;
 };
 const allocatedSeatIds=new Set();
 for(let i=0;i<model.bookingIntentBound;i++){
  let seat=allocateSeat(model,fixtures,i);
  if(fullFlow){
   const fixture=fixtures[seat.eventIndex],originalRank=fixture.seatIds.indexOf(seat.seatId);
   const availableRank=fixture.seatIds.findIndex((seatId,rank)=>rank>=originalRank&&!consumedSeatIds.has(seatId)&&!allocatedSeatIds.has(seatId));
   if(availableRank<0)throw Error('SEATS_EXHAUSTED');
   seat={...seat,seatId:fixture.seatIds[availableRank],seatLabel:`R${Math.floor(availableRank/100)+1}-${availableRank%100+1}`};
  }else if(allocatedSeatIds.has(seat.seatId))throw Error('SEATS_EXHAUSTED');
  allocatedSeatIds.add(seat.seatId);
  const intent=makeIntent(model.runId,i,null,seat,deterministicKey('booking',i));
  if(fullFlow){
   intent.workloadVersion=model.workloadVersion;
   intent.paymentKey=deterministicKey('payment',i);
  }
  manifest.push(intent);
 }
 const manifestPath=join(dir,'intents.json');await writePrivateJson(manifestPath,manifest);
 const tokenValidUntil=Math.min(...sessions.map(s=>s.expiresAt));
 const workerReadPath=join(dir,'read-config.json'),workerBookingPath=join(dir,'booking-config.json');
 const base=workerConfig(config,model,fixtures,'');
 const providerInputPath=browserHybrid?join(dir,'provider-input.json'):null;
 const brokerConfigPath=browserHybrid?join(dir,'broker-config.json'):null;
 if(providerInputPath){
  await writePrivateJson(providerInputPath,config.providerInput??{});
  await writePrivateJson(brokerConfigPath,{runId:model.runId,browserVUs:n,maxBuyers:config.limits.maxBuyers,manifestPath:manifestPath.replaceAll('\\','/'),providerInputPath:providerInputPath.replaceAll('\\','/'),browserExecutablePath:config.browser.executablePath,uiContract:providerUi.uiContract,policy:providerUi.policy});
 }
 await writePrivateJson(workerReadPath,{...base,manifestPath:manifestPath.replaceAll('\\','/'),sessionPath:undefined});
 await writePrivateJson(workerBookingPath,{...base,manifestPath:manifestPath.replaceAll('\\','/'),sessionsDirectory:sessionsDirectory.replaceAll('\\','/'),tokenValidUntil});
 const prepared={dir,workerReadPath,workerBookingPath,manifestPath,sessionsDirectory,tokenValidUntil,model,...(brokerConfigPath?{brokerConfigPath}:{})};
 await writePrivateJson(join(dir,'prepared.json'),prepared);return prepared;
}
