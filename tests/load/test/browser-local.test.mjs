import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,rm,readFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join,resolve,dirname} from 'node:path';
import {fileURLToPath} from 'node:url';
import {parseEnv} from 'node:util';
import {writePrivateJson} from '../state.mjs';
import {startWorkers,stopWorkers} from '../run.mjs';
import {createBrowserFixtureHandler,fixtureUiContract} from '../local-browser-fixture.mjs';
import {buildBrowserHybridModel,buildBrowserHybridSmokeModel,allocateSeat,makeIntent} from '../shared/model.js';

const id=n=>`00000000-0000-4000-8000-${String(n).padStart(12,'0')}`;
const projectRoot=resolve(dirname(fileURLToPath(import.meta.url)),'../../..');
async function installedBrowser(){
 const env=parseEnv(await readFile(join(projectRoot,'.env'),'utf8'));
 assert.ok(env.K6_BROWSER_EXECUTABLE_PATH,'root .env must configure K6_BROWSER_EXECUTABLE_PATH');
 return env.K6_BROWSER_EXECUTABLE_PATH;
}
async function writeRunInputs({dir,model,fixtures,providerInput,bookingVUs=1,readVUs=1,executablePath}){
 const manifestPath=join(dir,'intents.json'),sessionsDirectory=join(dir,'sessions'),providerInputPath=join(dir,'provider-input.json');
 await writePrivateJson(manifestPath,Array.from({length:model.maxJourneys??model.bookingIntentBound},(_,index)=>({...makeIntent(model.runId,index,null,allocateSeat(model,fixtures,index),crypto.randomUUID()),workloadVersion:model.workloadVersion,paymentKey:crypto.randomUUID()})));
 for(let index=0;index<bookingVUs;index++)await writePrivateJson(join(sessionsDirectory,`${index+1}.json`),{subject:`buyer-${index}`,email:`buyer-${index}@example.invalid`,accessToken:`LOCAL_FIXTURE_TOKEN_${index}`,expiresAt:Date.now()+600000});
 await writePrivateJson(providerInputPath,providerInput);
 const brokerConfigPath=join(dir,'broker-config.json');
 await writePrivateJson(brokerConfigPath,{runId:model.runId,browserVUs:model.browserVUs??1,maxBuyers:bookingVUs,manifestPath,providerInputPath,browserExecutablePath:executablePath,uiContract:fixtureUiContract,policy:{mode:'offline',fixtureOrigin:'http://127.0.0.1:18090'}});
 const base={offline:true,baseUrl:'http://127.0.0.1:18090',workload:'full-flow-browser',browser:{enabled:true,vus:model.browserVUs??1,rate:model.bookingRate??1},limits:{readVUs,bookingVUs},model,fixtures,sampleEvery:100,requestTimeoutSeconds:2,journey:{deadlineSeconds:60,pollIntervalSeconds:2,maxPollAttempts:30,drainSeconds:60},manifestPath,sessionsDirectory};
 const workerReadPath=join(dir,'read.json'),workerBookingPath=join(dir,'booking.json');
 await writePrivateJson(workerReadPath,base);await writePrivateJson(workerBookingPath,base);
 const tokenValidUntil=Date.now()+600000,preparedMetadata={dir,workerReadPath,workerBookingPath,brokerConfigPath,manifestPath,sessionsDirectory,tokenValidUntil,model};
 await writePrivateJson(join(dir,'prepared.json'),preparedMetadata);
 return {...preparedMetadata,fixtureHandler:createBrowserFixtureHandler(fixtures).handler};
}
async function startLocalWorkers(prepared,model){
 return startWorkers({enableLoad:false,offline:true,baseUrl:'http://127.0.0.1:18090',workload:'full-flow-browser',runner:'native',journey:{drainSeconds:60},limits:{readVUs:1},root:resolve(projectRoot,'../..'),controls:['127.0.0.1:6565','127.0.0.1:6566']},prepared,model);
}
function localFixtures(count=3){
 return Array.from({length:10},()=>({eventId:crypto.randomUUID(),sectorId:crypto.randomUUID(),ticketTypeId:crypto.randomUUID(),seatIds:Array.from({length:count},()=>crypto.randomUUID())}));
}

test('real hybrid smoke runs three API-first broker journeys with one BUYER and two k6 engines',{timeout:120000},async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-broker-smoke-'));let pair;
 const model=buildBrowserHybridSmokeModel({runId:'local-smoke'}),fixtures=localFixtures(3);
 try{
  const prepared=await writeRunInputs({dir,model,fixtures,providerInput:{cardNumber:'LOCAL_CARD_SENTINEL',cardholder:'Local Fixture',issueDate:'01/26',otp:'LOCAL_OTP_SENTINEL'},bookingVUs:1,readVUs:1,executablePath:await installedBrowser()});
  pair=await startLocalWorkers(prepared,model);const done=await pair.done;
  assert.equal(done.aborted,false,`${done.reason}; lifecycle=${pair.accumulator.lifecycle.map(record=>`${record.type}:${record.code??record.outcome??''}`).join(',')}`);assert.equal(done.workersStopped,true);assert.equal(done.k6Stopped,true);assert.equal(done.brokerStopped,true);assert.equal(done.browserProcessesStopped,true);
  assert.equal(pair.workers.length,2);assert.equal(pair.broker.snapshot().dispatched,3);
  assert.equal(pair.accumulator.lifecycle.filter(record=>record.type==='transaction_completed').length,3);
  assert.deepEqual([...new Set(pair.accumulator.lifecycle.filter(record=>record.type==='transaction_completed').map(record=>record.buyerIndex))],[0]);
  assert.equal(pair.accumulator.dropEvidence.read.count,0);assert.equal(pair.accumulator.dropEvidence.booking.count,0);
 }finally{
  if(pair&&!pair.workers.every(worker=>worker.closed)){await stopWorkers(pair,'LOCAL_BROKER_SMOKE_FINALIZER');await pair.done;}
  await rm(dir,{recursive:true,force:true});
 }
});

test('two k6 engines use one authenticated broker listener and API evidence alone completes the journey',{timeout:120000},async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-broker-local-'));let pair;
 const model={...buildBrowserHybridModel({runId:'local-broker-one',maxLevel:7,browser:{rate:1,vus:1}},1),bookingIntentBound:1,readIntentBound:1,stagesRead:[{duration:'1s',target:1},{duration:'1s',target:1}],stagesBooking:[{duration:'1s',target:1},{duration:'1s',target:1}],totalSeconds:2,graceSeconds:5};
 const fixtures=localFixtures(1);
 try{
  const prepared=await writeRunInputs({dir,model,fixtures,providerInput:{cardNumber:'LOCAL_CARD_SENTINEL',cardholder:'Fixture Buyer',issueDate:'01/26',otp:'LOCAL_OTP_SENTINEL'},bookingVUs:1,readVUs:1,executablePath:await installedBrowser()});
  pair=await startLocalWorkers(prepared,model);const done=await pair.done;
  assert.equal(done.aborted,false,`${done.reason}; lifecycle=${pair.accumulator.lifecycle.map(record=>`${record.type}:${record.code??record.outcome??''}`).join(',')}`);assert.equal(done.workersStopped,true);assert.equal(pair.workers.length,2);assert.deepEqual(pair.workers.map(worker=>worker.address),['127.0.0.1:6565','127.0.0.1:6566']);
  assert.equal(pair.broker.snapshot().dispatched,1);
  const completion=pair.accumulator.lifecycle.filter(record=>record.type==='transaction_completed');assert.equal(completion.length,1);
  assert.equal(completion[0].orderId!==undefined,true);assert.equal(completion[0].attemptId!==undefined,true);
  assert.equal(pair.accumulator.lifecycle.some(record=>record.type==='browser_ui_finished'),true);
  assert.equal(pair.accumulator.dropEvidence.read.count,0);assert.equal(pair.accumulator.dropEvidence.booking.count,0);
  const runtimeConfig=JSON.parse(await readFile(join(dir,'booking-runtime-config.json'),'utf8'));
  assert.match(runtimeConfig.broker.address,/127\.0\.0\.1:18090/);assert.ok(runtimeConfig.broker.token);
  const bookingConfig=await readFile(prepared.workerBookingPath,'utf8'),readConfig=await readFile(prepared.workerReadPath,'utf8'),preparedJson=await readFile(join(dir,'prepared.json'),'utf8');
  assert.doesNotMatch(bookingConfig+readConfig+preparedJson,/LOCAL_CARD_SENTINEL|LOCAL_OTP_SENTINEL|providerInputPath|uiContract|browserPolicy|broker.*token/);
  assert.match(runtimeConfig.broker.token,/^[A-Za-z0-9_-]{43}$/);
 }finally{
  if(pair&&!pair.workers.every(worker=>worker.closed)){await stopWorkers(pair,'LOCAL_BROKER_TEST_FINALIZER');await pair.done;}
  await rm(dir,{recursive:true,force:true});
 }
});
