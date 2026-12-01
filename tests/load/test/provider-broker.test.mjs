import test from 'node:test';
import assert from 'node:assert/strict';
import {request as httpRequest} from 'node:http';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {createBrowserFixtureHandler} from '../local-browser-fixture.mjs';

function send(body,{token,method='POST',path='/internal/provider-checkout',headers={}}={}){
 return new Promise((resolve,reject)=>{
  const text=typeof body==='string'?body:JSON.stringify(body);
  const request=httpRequest({host:'127.0.0.1',port:18090,path,method,headers:{'Content-Type':'application/json',...(token?{Authorization:`Bearer ${token}`} :{}),...headers}},response=>{
   let text='';response.on('data',chunk=>text+=chunk);response.on('end',()=>resolve({status:response.statusCode,headers:response.headers,body:JSON.parse(text)}));
  });request.on('error',reject);request.end(text);
 });
}
function intent(index){return {runId:'local-run',workloadVersion:'full-flow-browser-v1',iterationIndex:index,buyerIndex:null};}
function payload(index=0){const at=Date.now();return {runId:'local-run',iterationIndex:index,buyerIndex:0,orderId:`order-${index}`,attemptId:`attempt-${index}`,amount:'1000',paymentUrl:'http://127.0.0.1:18090/provider?signed=SECRET_URL',journeyStartedAt:at,deadline:at+5000};}
async function setup(checkout,options={}){
 const {startProviderBroker}=await import('../provider-broker.mjs').catch(()=>({}));
 assert.equal(typeof startProviderBroker,'function');
 const dir=await mkdtemp(join(tmpdir(),'provider-broker-'));
 const config={runId:'local-run',browserVUs:1,maxBuyers:1,manifest:[intent(0),intent(1),intent(2)],dispatchPath:join(dir,'broker-dispatches.ndjson'),browserRoot:join(dir,'browser-runtime-test'),offline:true,policy:{mode:'offline',fixtureOrigin:'http://127.0.0.1:18090'},checkout,...options};
 try{return {dir,config,broker:await startProviderBroker(config)};}catch(error){await rm(dir,{recursive:true,force:true});throw error;}
}

test('broker rejects unauthenticated, cross-origin, oversized and malformed requests before dispatch',async()=>{
 const fixture=await setup(async()=>{throw Error('runner must not execute');});
 try{
  const token=fixture.broker.token;
  let caseIndex=0;const observed=[];
  for(const [body,options,status]of [
   [payload(),{},401],[payload(),{token:'bad'},401],[payload(),{token,headers:{Origin:''}},400],
   [payload(),{token,headers:{Host:'localhost:18090'}},400],[payload(),{token,method:'GET'},405],
   [payload(),{token,path:'/internal/other'},404],['x'.repeat(16385),{token},413],
   [{...payload(),paymentUrl:'x'.repeat(8193)},{token},400],
   [{...payload(),buyerIndex:1},{token},400],[{...payload(),extra:'forbidden'},{token},400],
   [{...payload(),deadline:Date.now()+61000},{token},400],[{...payload(),deadline:Date.now()-10_000},{token},408]
  ]){
   caseIndex++;
   const response=await send(body,options);observed.push(response.status);assert.equal(response.status,status,`case ${caseIndex} ${JSON.stringify(options)} expected ${status}, got ${response.status}`);
   assert.equal(response.headers['access-control-allow-origin'],undefined);
   assert.equal(JSON.stringify(response.body).includes('SECRET_URL'),false);
   assert.equal(fixture.broker.snapshot().dispatched,0,`dispatch after case ${caseIndex}`);
  }
  assert.equal(JSON.stringify(fixture.broker).includes(token),false);
 }finally{await fixture.broker.close({abort:true,deadline:Date.now()+1000});await rm(fixture.dir,{recursive:true,force:true});}
});

test('durable dispatch precedes UI, prevents concurrent duplicate and survives broker restart',async()=>{
 let release,entered;
 const ready=new Promise(resolve=>{entered=resolve;});
 const hold=new Promise(resolve=>{release=resolve;});
 let fixture;
 fixture=await setup(async({request})=>{
  const text=await readFile(fixture.config.dispatchPath,'utf8');
  assert.equal(JSON.parse(text.trim()).orderId,request.orderId);
  await writeFile(join(fixture.dir,'side-effect'),'one UI');entered();await hold;
  return {outcome:'success',uiStartedAt:Date.now(),uiEndedAt:Date.now()};
 });
 try{
  const body=payload(),pending=send(body,{token:fixture.broker.token});await ready;
  assert.equal((await send(body,{token:fixture.broker.token})).status,409);
  assert.equal((await send(payload(1),{token:fixture.broker.token})).status,409);
  release();assert.equal((await pending).body.outcome,'success');
  await fixture.broker.close({deadline:Date.now()+1000});
  fixture.broker=await (await import('../provider-broker.mjs')).startProviderBroker({...fixture.config,checkout:async()=>{throw Error('must not replay');}});
  assert.equal((await send(body,{token:fixture.broker.token})).status,409);
  const journal=await readFile(fixture.config.dispatchPath,'utf8');
  assert.equal(journal.trim().split('\n').length,1);
  assert.equal(journal.includes('SECRET_URL'),false);
  assert.equal(journal.includes(fixture.broker.token),false);
 }finally{release();await fixture.broker.close({abort:true,deadline:Date.now()+1000});await rm(fixture.dir,{recursive:true,force:true});}
});

test('durable journal failure rejects before invoking browser runner',async()=>{
 let invoked=false;
 const fixture=await setup(async()=>{invoked=true;return {outcome:'success'};},{appendDispatch:async()=>{throw Error('synthetic-fsync-failure');}});
 try{
  const response=await send(payload(),{token:fixture.broker.token});
  assert.equal(response.status,500);assert.equal(invoked,false);assert.equal(fixture.broker.snapshot().dispatched,0);
 }finally{await fixture.broker.close({abort:true,deadline:Date.now()+1000});await rm(fixture.dir,{recursive:true,force:true});}
});

test('broker capacity rejects a different buyer while one journey is active without queueing',async()=>{
 let release,entered;const ready=new Promise(resolve=>{entered=resolve;}),hold=new Promise(resolve=>{release=resolve;});
 const manifest=[intent(0),{...intent(1),buyerIndex:1}];let fixture;
 fixture=await setup(async()=>{entered();await hold;return {outcome:'ambiguous'};},{maxBuyers:2,manifest});
 try{
  const first=send(payload(),{token:fixture.broker.token});await ready;
  const next={...payload(1),buyerIndex:1};assert.equal((await send(next,{token:fixture.broker.token})).status,503);
  release();assert.equal((await first).body.outcome,'ambiguous');
  assert.equal(fixture.broker.snapshot().active,0);
 }finally{release();await fixture.broker.close({abort:true,deadline:Date.now()+1000});await rm(fixture.dir,{recursive:true,force:true});}
});

test('disconnect after durable dispatch aborts runner and leaves identity non-replayable',async()=>{
 let fixture,entered,aborted;
 const started=new Promise(resolve=>{entered=resolve;}),wasAborted=new Promise(resolve=>{aborted=resolve;});
 fixture=await setup(({signal})=>new Promise(resolve=>{entered();signal.addEventListener('abort',()=>{aborted();resolve({outcome:'ambiguous',code:'CLIENT_DISCONNECTED'});},{once:true});}));
 try{
  const request=httpRequest({host:'127.0.0.1',port:18090,path:'/internal/provider-checkout',method:'POST',headers:{'Content-Type':'application/json',Authorization:`Bearer ${fixture.broker.token}`}});
  request.on('error',()=>{});request.end(JSON.stringify(payload()));await started;
  assert.ok((await readFile(fixture.config.dispatchPath,'utf8')).includes('"type":"broker_dispatched"'));
  request.destroy();await wasAborted;
  assert.equal((await send(payload(),{token:fixture.broker.token})).status,409);
  assert.equal(fixture.broker.snapshot().dispatched,1);
 }finally{await fixture.broker.close({abort:true,deadline:Date.now()+1000});await rm(fixture.dir,{recursive:true,force:true});}
});

test('broker and API fixture share one listener without forwarding internal requests',async()=>{
 const fixtureData=[{eventId:'event-1',seatIds:['seat-1'],ticketTypeId:'ticket-1',sectorId:'sector-1'}];
 const {handler}=createBrowserFixtureHandler(fixtureData);
 const fixture=await setup(async()=>({outcome:'ambiguous'}),{fixtureHandler:handler});
 try{
  const categories=await send('',{method:'GET',path:'/api/v1/categories'});
  assert.equal(categories.status,200);assert.deepEqual(categories.body,[]);
  const internal=await send('',{method:'GET',path:'/internal/anything'});
  assert.equal(internal.status,404);assert.equal(internal.body.code,'NOT_FOUND');
  assert.equal(fixture.broker.snapshot().dispatched,0);
 }finally{await fixture.broker.close({abort:true,deadline:Date.now()+1000});await rm(fixture.dir,{recursive:true,force:true});}
});

test('broker connection capacity includes bounded API worker concurrency',async()=>{
 const fixture=await setup(async()=>({outcome:'ambiguous'}),{apiVUs:20,browserVUs:2});
 try{assert.equal(fixture.broker.snapshot().maxConnections,26);}
 finally{await fixture.broker.close({abort:true,deadline:Date.now()+1000});await rm(fixture.dir,{recursive:true,force:true});}
});

test('truncated durable dispatch prevents broker restart without UI replay',async()=>{
 const fixture=await setup(async()=>({outcome:'ambiguous'}));
 try{
  await fixture.broker.close({deadline:Date.now()+1000});
  await writeFile(fixture.config.dispatchPath,'{"type":"broker_dispatched"');
  await assert.rejects((await import('../provider-broker.mjs')).startProviderBroker(fixture.config),/BROKER_DISPATCH_INVALID/);
 }finally{await fixture.broker.close({abort:true,deadline:Date.now()+1000});await rm(fixture.dir,{recursive:true,force:true});}
});
