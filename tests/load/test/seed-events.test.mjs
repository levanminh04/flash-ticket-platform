import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp,rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { seedEvents,buildSeatMap,assertFixtureReady } from '../seed-events.mjs';
import { buildRunModel } from '../shared/model.js';
const uuid=n=>`00000000-0000-4000-8000-${String(n).padStart(12,'0')}`;
test('SEATED seed uses returned type IDs and owner version after map save',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-events-'));const store=new Map();const actions=[];let id=0;let nullMapSeen=false,typedMapSeen=false;
 const cfg={enableWrites:true,fixtureId:'fixture',runId:'campaign',maxLevel:1,paths:{fixture:dir},limits:{maxSeats:2000,maxOutputMiB:20},pacing:{seed:1,pollSeconds:0.001,reconcileSeconds:1},fixture:{venueId:uuid(500),feeRate:'0.10',unitPrice:'1000',saleStartsAt:'2026-01-01T00:00:00Z',saleEndsAt:'2030-01-01T00:00:00Z',startsAt:'2029-01-01T00:00:00Z',endsAt:'2031-01-01T00:00:00Z'}};
 const api=async req=>{
  const parts=req.path.split('?')[0].split('/'),eventId=parts[5],action=parts[6];
  if(req.method==='POST'&&req.path==='/api/v1/organizer/events'){
   assert.deepEqual(req.body.ticketTypes,[]);const event={...req.body,eventId:uuid(++id),organizerSubject:'organizer',status:'DRAFT',rowVersion:'0',configVersion:'1',seatMap:null,ticketTypes:[]};store.set(event.eventId,event);return {status:201,body:event};
  }
  if(req.path.startsWith('/api/v1/admin/events/')){
   const e=store.get(parts[5]);assert.equal(req.body.rowVersion,e.rowVersion);e.status='APPROVED';e.rowVersion=String(+e.rowVersion+1);actions.push('approve');return {status:200,body:e};
  }
  if(req.path.startsWith('/api/v1/events/')){
   const e=store.get(parts[4]);return {status:200,body:req.path.endsWith('/availability')?{eventId:e.eventId,sourceConfigVersion:'1',seats:e.seatMap.sectors[0].seats.map(s=>({seatId:s.seatId,state:'AVAILABLE'})),sectors:[],ticketTypes:[]}:e};
  }
  const e=store.get(eventId);if(!e)throw Error('wrong route '+req.path);
  if(req.method==='GET')return {status:200,body:structuredClone(e)};
  assert.equal(req.body?.rowVersion??new URL(req.path,'https://mock.test').searchParams.get('rowVersion'),e.rowVersion);
  e.rowVersion=String(+e.rowVersion+1);
  if(action==='seat-map'){
   e.seatMap=req.body;const seats=req.body.sectors[0].seats;
   if(seats[0].ticketTypeId===null)nullMapSeen=true;else {typedMapSeen=true;assert.equal(seats[0].ticketTypeId,e.ticketTypes[0].ticketTypeId);}
   return {status:200,body:e.seatMap};
  }
  if(action==='ticket-types'){e.ticketTypes=req.body.ticketTypes.map(t=>({...t,ticketTypeId:uuid(1000+id)}));return {status:200,body:e};}
  if(action==='submit'){e.status='PENDING_APPROVAL';actions.push('submit');}
  if(action==='publish'){e.status='PUBLISHED';actions.push('publish');}
  return {status:200,body:e};
 };
 try{
  const result=await seedEvents(cfg,buildRunModel(cfg,1),{organizerSession:{subject:'organizer',accessToken:'o'},adminSession:{accessToken:'a'}},'g1',{api,waitImpl:async()=>{}});
  assert.equal(result.length,10);assert.equal(nullMapSeen,true);assert.equal(typedMapSeen,true);
  assert.deepEqual(actions.slice(0,3),['submit','approve','publish']);
  assert.equal(new Set(result.flatMap(e=>e.seatIds)).size,result.reduce((n,e)=>n+e.seatIds.length,0));
  const second=await seedEvents(cfg,buildRunModel(cfg,1),{organizerSession:{subject:'organizer',accessToken:'o'},adminSession:{accessToken:'a'}},'g1',{api,waitImpl:async()=>{}});
  assert.equal(store.size,10);assert.equal(second[0].eventId,result[0].eventId);
 }finally{await rm(dir,{recursive:true,force:true});}
});
test('seat map is visible SEATED with unique labels and IDs',()=>{
 const m=buildSeatMap({layoutId:uuid(1),sectorId:uuid(2),seatIds:[uuid(3),uuid(4)],ticketTypeId:null});
 assert.equal(m.sectors[0].configuredCapacity,'2');assert.equal(m.sectors[0].kind,'SEATED');
 assert.equal(new Set(m.sectors[0].seats.map(s=>s.seatLabel)).size,2);
});
test('large seed requires an explicit payload ceiling before any mutation',async()=>{
 let calls=0;
 await assert.rejects(seedEvents({enableWrites:true,limits:{maxSeats:100000}},buildRunModel({runId:'r',maxLevel:9},9),{},'g',{api:()=>{calls++;}}),/SEED_PAYLOAD_BUDGET_REQUIRED/);
 assert.equal(calls,0);
 await assert.rejects(seedEvents({enableWrites:true,limits:{maxSeats:100000,maxSeedPayloadKiB:1}},buildRunModel({runId:'r',maxLevel:9},9),{},'g',{api:()=>{calls++;}}),/SEED_PAYLOAD_BUDGET_EXCEEDED/);
 assert.equal(calls,0);
});
test('oversized seed is rejected before mutation',async()=>{
 let calls=0;
 await assert.rejects(seedEvents({enableWrites:true,fixtureId:'f',limits:{maxSeats:1}},buildRunModel({runId:'r',maxLevel:9},9),{},'g',{api:()=>{calls++;}}),/SEAT_BUDGET/);
 assert.equal(calls,0);
});
