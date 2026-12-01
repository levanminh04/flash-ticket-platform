import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { mkdtemp,rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join,resolve } from 'node:path';
import { writePrivateJson } from '../state.mjs';
import { startWorkers,stopWorkers } from '../run.mjs';
const id='00000000-0000-4000-8000-000000000001';
test('native k6 workers stay paused before simultaneous gradual local load',{timeout:60000},async()=>{
 const requests=[];let order=0;
 const server=createServer((req,res)=>{
  let text='';req.on('data',c=>text+=c);req.on('end',()=>{
   requests.push({at:Date.now(),method:req.method,url:req.url});res.setHeader('Content-Type','application/json');
   if(req.method==='POST'){
    const b=JSON.parse(text);res.statusCode=201;res.end(JSON.stringify({orderId:`00000000-0000-4000-8000-${String(++order).padStart(12,'0')}`,eventId:b.eventId,state:'PENDING_PAYMENT',expiresAt:'2030-01-01T00:00:00Z',items:[{sectorId:b.selection.sectorId,ticketTypeId:id,quantity:1,seats:[{seatId:b.selection.seatIds[0]}]}]}));
   }else if(['/api/v1/categories','/api/v1/venues'].includes(req.url))res.end('[]');
   else res.end(JSON.stringify({eventId:id,mode:'SEAT_MAP',seatMap:{sectors:[]},items:[],nextCursor:null,totalLiveEvents:1,featured:[],upcoming:[],seats:[],sectors:[],ticketTypes:[]}));
  });
 });
 await new Promise(r=>server.listen(0,'127.0.0.1',r));const baseUrl=`http://127.0.0.1:${server.address().port}`;
 const dir=await mkdtemp(join(tmpdir(),'k6-local-'));let pair;
 try{
  const model={runId:'local-proof',startRate:0,readRate:1,bookingRate:1,totalSeconds:6,graceSeconds:2,stagesRead:[{duration:'2s',target:1},{duration:'2s',target:1},{duration:'2s',target:0}],stagesBooking:[{duration:'2s',target:1},{duration:'2s',target:1},{duration:'2s',target:0}]};
  const manifestPath=join(dir,'intents.json'),sessionsDirectory=join(dir,'sessions');
  await writePrivateJson(manifestPath,Array.from({length:10},(_,i)=>({runId:model.runId,iterationIndex:i,eventIndex:0,eventId:id,sectorId:id,ticketTypeId:id,seatId:id,key:`00000000-0000-4000-8000-${String(i+1).padStart(12,'0')}`})));
  for(let i=1;i<=2;i++)await writePrivateJson(join(sessionsDirectory,`${i}.json`),{subject:`b${i}`,email:`b${i}@example.invalid`,accessToken:'local-token',expiresAt:Date.now()+600000});
  const c={offline:true,baseUrl,model,limits:{readVUs:2,bookingVUs:2},sampleEvery:100,requestTimeoutSeconds:2,fixtures:Array.from({length:10},()=>({eventId:id})),manifestPath:manifestPath.replaceAll('\\','/'),sessionsDirectory:sessionsDirectory.replaceAll('\\','/')};
  const workerReadPath=join(dir,'read.json'),workerBookingPath=join(dir,'booking.json');
  await writePrivateJson(workerReadPath,c);await writePrivateJson(workerBookingPath,c);
  pair=await startWorkers({offline:true,baseUrl,runner:'native',root:resolve('.'),controls:['127.0.0.1:6565','127.0.0.1:6566']},{dir,workerReadPath,workerBookingPath,tokenValidUntil:Date.now()+600000},model);
  const done=await pair.done;
  assert.equal(done.aborted,false,done.reason);assert.ok(requests.some(r=>r.method==='POST'));assert.ok(requests.some(r=>r.method==='GET'));
  assert.ok(requests.every(r=>r.at>=pair.releasedAt-50));
  assert.ok(Math.abs(done.accumulator.epochs.read-done.accumulator.epochs.booking)<=250,JSON.stringify(done.accumulator.epochs));
  assert.equal(requests.some(r=>r.url.includes('/cancel')),false);
  pair=await startWorkers({offline:true,baseUrl,runner:'native',root:resolve('.'),controls:['127.0.0.1:6565','127.0.0.1:6566']},{dir,workerReadPath,workerBookingPath,tokenValidUntil:Date.now()+600000},model);
  await stopWorkers(pair,'LOCAL_INTERRUPT_TEST');
  const stopped=await pair.done;
  assert.equal(stopped.aborted,true);assert.equal(stopped.reason,'LOCAL_INTERRUPT_TEST');
  assert.ok(pair.workers.every(w=>w.closed));
 }finally{if(pair&&!pair.workers.every(w=>w.closed))await stopWorkers(pair,'TEST_CLEANUP');await new Promise(r=>server.close(r));await rm(dir,{recursive:true,force:true});}
});
