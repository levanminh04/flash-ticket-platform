import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp,rm,readFile,readdir } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { prepareRun } from '../prepare.mjs';
import { writePrivateJson } from '../state.mjs';
import { buildRunModel,buildFullFlowModel,buildBrowserHybridModel } from '../shared/model.js';
import { smokeModel } from '../cli.mjs';
const id=n=>`00000000-0000-4000-8000-${String(n).padStart(12,'0')}`;
test('prepare creates unique run keys and projects only one session per VU',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-prepare-'));
 const cfg={enableWrites:true,fixtureId:'fixture',runId:'run',maxLevel:9,baseUrl:'https://flashticket.sondimid.cloud',paths:{fixture:dir},limits:{readVUs:2,bookingVUs:2,maxBuyers:2,maxOutputMiB:20},requestTimeoutSeconds:10,sampleEvery:100,pacing:{login:2}};
 const fixtures=Array.from({length:10},(_,e)=>({eventId:id(e+1),sectorId:id(e+20),ticketTypeId:id(e+30),seatIds:Array.from({length:200},(_,i)=>id(1000+e*200+i))}));
 try{
  await writePrivateJson(join(dir,'buyers.json'),{fixtureId:'fixture',buyers:[0,1].map(i=>({subject:`b${i}`,username:`b${i}`,email:`b${i}@example.invalid`,password:'fixture-password',ready:true}))});
  const prepared=await prepareRun(cfg,buildRunModel(cfg,1),fixtures,{login:async(c,b)=>({subject:b.username,email:b.email,roles:['BUYER'],accessToken:'fixture-token',refreshToken:'fixture-refresh',expiresAt:Date.now()+600000}),api:async()=>({status:200,body:{}}),waitImpl:async()=>{}});
  const manifest=JSON.parse(await readFile(prepared.manifestPath,'utf8'));assert.equal(new Set(manifest.map(i=>i.key)).size,manifest.length);
  const worker=JSON.parse(await readFile(prepared.workerBookingPath,'utf8'));assert.doesNotMatch(JSON.stringify(worker),/fixture-password|fixture-refresh/);
  const single=await readFile(join(prepared.sessionsDirectory,'1.json'),'utf8');assert.match(single,/fixture-token/);assert.doesNotMatch(single,/fixture-refresh|fixture-password/);
  await writePrivateJson(join(prepared.dir,'started.json'),{runId:prepared.model.runId});
  await assert.rejects(prepareRun(cfg,buildRunModel(cfg,1),fixtures),/RUN_ID_ALREADY_USED/);
  const smoke=await prepareRun(cfg,smokeModel(cfg),fixtures.map(f=>({...f,seatIds:f.seatIds.slice(0,3)})),{login:async(c,b)=>({subject:b.username,email:b.email,roles:['BUYER'],accessToken:'fixture-token',expiresAt:Date.now()+600000}),api:async()=>({status:200,body:{}}),waitImpl:async()=>{}});
  assert.equal(JSON.parse(await readFile(smoke.manifestPath,'utf8')).length,4);
 }finally{await rm(dir,{recursive:true,force:true});}
});

test('full-flow manifest versions intents and creates separate deterministic payment keys',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-full-prepare-'));
 const cfg={enableWrites:true,fixtureId:'fixture',runId:'run',maxLevel:7,baseUrl:'https://flashticket.sondimid.cloud',workload:'full-flow',paths:{fixture:dir},limits:{readVUs:2,bookingVUs:2,maxBuyers:2,maxOutputMiB:20},requestTimeoutSeconds:10,sampleEvery:100,pacing:{login:2}};
 const fixtures=Array.from({length:10},(_,e)=>({eventId:id(e+1),sectorId:id(e+20),ticketTypeId:id(e+30),seatIds:Array.from({length:200},(_,i)=>id(1000+e*200+i))}));
 try{
  await writePrivateJson(join(dir,'buyers.json'),{fixtureId:'fixture',buyers:[0,1].map(i=>({subject:`b${i}`,username:`b${i}`,email:`b${i}@example.invalid`,ready:true}))});
  const model=buildFullFlowModel({runId:'run',maxLevel:7},1);
  const prepared=await prepareRun(cfg,model,fixtures,{login:async(c,b)=>({subject:b.username,email:b.email,roles:['BUYER'],accessToken:'fixture-token',expiresAt:Date.now()+600000}),api:async()=>({status:200,body:{}}),waitImpl:async()=>{}});
  const manifest=JSON.parse(await readFile(prepared.manifestPath,'utf8'));
  assert.equal(manifest.length,600);
  assert.ok(manifest.every(i=>i.workloadVersion==='full-flow-v1'&&/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(i.paymentKey)&&i.paymentKey!==i.key));
  assert.equal(new Set(manifest.map(i=>i.paymentKey)).size,manifest.length);
 }finally{await rm(dir,{recursive:true,force:true});}
});

test('browser hybrid preparation uses one buyer and keeps provider input out of general metadata',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-browser-prepare-'));
 const cfg={enableWrites:true,fixtureId:'fixture',runId:'run',maxLevel:7,baseUrl:'https://flashticket.sondimid.cloud',workload:'full-flow-browser',browser:{enabled:true,vus:1,rate:2},providerInput:{cardNumber:'SENTINEL_CARD',cardholder:'SENTINEL_HOLDER',issueDate:'SENTINEL_DATE',otp:'SENTINEL_OTP'},paths:{fixture:dir},limits:{readVUs:2,bookingVUs:2,maxBuyers:2,maxOutputMiB:20},requestTimeoutSeconds:10,sampleEvery:100,pacing:{login:2}};
 const fixtures=Array.from({length:10},(_,e)=>({eventId:id(e+1),sectorId:id(e+20),ticketTypeId:id(e+30),seatIds:Array.from({length:200},(_,i)=>id(1000+e*200+i))}));
 try{
  await writePrivateJson(join(dir,'buyers.json'),{fixtureId:'fixture',buyers:[0,1].map(i=>({subject:`b${i}`,username:`b${i}`,email:`b${i}@example.invalid`,password:'SENTINEL_PASSWORD',ready:true}))});
  const model=buildBrowserHybridModel({runId:'run',maxLevel:7,browser:{rate:2}},1);
  await writePrivateJson(join(dir,'runs','previous','started.json'),{runId:'previous'});
  await writePrivateJson(join(dir,'runs','previous','cleanup.json'),{journeyResolved:true,consumedSeatIds:[fixtures[0].seatIds[0]]});
  const uiContract={version:'fixture-v1',sandboxOrigin:'https://sandbox.vnpayment.vn',appOrigin:cfg.baseUrl,returnPath:'/api/v1/payments/vnpay/return',allowedOrigins:['https://sandbox.vnpayment.vn'],cardNumber:'input[name="card"]',cardholder:'input[name="holder"]',issueDate:'input[name="issue"]',next:'button.next',otp:'input[name="otp"]',confirm:'button.confirm',handoff:{kind:'selector',selector:'main[data-provider-submitted="true"]'}};
  await writePrivateJson(join(dir,'vnpay-ui-contract.json'),uiContract);
  const contractBytes=await readFile(join(dir,'vnpay-ui-contract.json'));
  await writePrivateJson(join(dir,'vnpay-ui-proof.json'),{scope:'vnpay-sandbox-ui',at:Date.now(),contractHash:createHash('sha256').update(contractBytes).digest('hex'),contractVersion:uiContract.version,sandboxOrigin:uiContract.sandboxOrigin,appOrigin:uiContract.appOrigin,evidencePath:'ui-evidence.json'});
  await writePrivateJson(join(dir,'ui-evidence.json'),{source:'loopback-test-fixture'});
  const prepared=await prepareRun(cfg,model,fixtures,{login:async(c,b)=>({subject:b.username,email:b.email,roles:['BUYER'],accessToken:'SENTINEL_ACCESS',refreshToken:'SENTINEL_REFRESH',expiresAt:Date.now()+600000}),api:async()=>({status:200,body:{}}),waitImpl:async()=>{}});
  const manifest=JSON.parse(await readFile(prepared.manifestPath,'utf8'));
  assert.equal(JSON.parse(await readFile(join(prepared.sessionsDirectory,'1.json'),'utf8')).subject,'b0');
  assert.equal((await readdir(prepared.sessionsDirectory)).length,1);
  assert.equal(manifest.length,281);
  assert.ok(manifest.every(intent=>intent.workloadVersion==='full-flow-browser-v1'&&intent.seatLabel&&intent.paymentKey!==intent.key));
  assert.notEqual(manifest[0].seatId,fixtures[0].seatIds[0]);
  assert.equal(manifest[0].seatLabel,'R1-2');
  assert.equal(new Set(manifest.map(intent=>intent.seatId)).size,manifest.length);
  assert.equal(new Set(manifest.map(intent=>intent.paymentKey)).size,manifest.length);
  const providerInput=await readFile(join(prepared.dir,'provider-input.json'),'utf8');
  assert.match(providerInput,/SENTINEL_CARD/);
  const brokerConfig=JSON.parse(await readFile(prepared.brokerConfigPath,'utf8'));
  const readConfig=await readFile(prepared.workerReadPath,'utf8'),bookingConfig=await readFile(prepared.workerBookingPath,'utf8'),preparedMetadata=await readFile(join(prepared.dir,'prepared.json'),'utf8');
  assert.match(brokerConfig.providerInputPath,/provider-input\.json/);
  assert.equal(brokerConfig.uiContract.version,'fixture-v1');
  assert.equal(brokerConfig.browserVUs,1);
  assert.doesNotMatch(readConfig,/SENTINEL_|providerInputPath/);
  assert.doesNotMatch(preparedMetadata,/SENTINEL_|providerInput/);
  assert.doesNotMatch(bookingConfig,/SENTINEL_|SENTINEL_PASSWORD|SENTINEL_REFRESH|providerInputPath|uiContract|browserPolicy/);
  assert.match(await readFile(join(prepared.dir,'provider-input.json'),'utf8'),/SENTINEL_CARD/);
 }finally{await rm(dir,{recursive:true,force:true});}
});

test('full-flow preparation never allocates a seat recorded as previously purchased',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-consumed-seat-'));
 const cfg={enableWrites:true,fixtureId:'fixture',runId:'run',maxLevel:7,baseUrl:'https://flashticket.sondimid.cloud',workload:'full-flow',paths:{fixture:dir},limits:{readVUs:2,bookingVUs:2,maxBuyers:2,maxOutputMiB:20},requestTimeoutSeconds:10,sampleEvery:100,pacing:{login:2}};
 const fixtures=Array.from({length:10},(_,e)=>({eventId:id(e+1),sectorId:id(e+20),ticketTypeId:id(e+30),seatIds:Array.from({length:200},(_,i)=>id(1000+e*200+i))}));
 try{
  await writePrivateJson(join(dir,'buyers.json'),{fixtureId:'fixture',buyers:[0,1].map(i=>({subject:`b${i}`,username:`b${i}`,email:`b${i}@example.invalid`,ready:true}))});
  await writePrivateJson(join(dir,'runs','previous','cleanup.json'),{journeyResolved:true,consumedSeatIds:[fixtures[0].seatIds[0]]});
  const model=buildFullFlowModel({runId:'run',maxLevel:7},1);
  const prepared=await prepareRun(cfg,model,fixtures,{login:async(c,b)=>({subject:b.username,email:b.email,roles:['BUYER'],accessToken:'fixture-token',expiresAt:Date.now()+600000}),api:async()=>({status:200,body:{}}),waitImpl:async()=>{}});
  const manifest=JSON.parse(await readFile(prepared.manifestPath,'utf8'));
  assert.equal(manifest.some(i=>i.seatId===fixtures[0].seatIds[0]),false);
  assert.equal(manifest[0].seatLabel,'R1-2');
 }finally{await rm(dir,{recursive:true,force:true});}
});
