import test from 'node:test';
import assert from 'node:assert/strict';
import { runCampaign } from '../run.mjs';
test('first failed level stops both workers and blocks next level',async()=>{
 const started=[],stopped=[];
 const s={prepare:async m=>m,baseline:async()=>({healthy:true}),run:async m=>{started.push(m.level);return {};},reconcile:async()=>({unresolved:[],seatReleaseVerified:true}),score:async m=>({level:m.level,status:'FAIL'}),stop:async()=>stopped.push('read','booking'),save:async()=>{}};
 const result=await runCampaign({runId:'r',maxLevel:9},s);
 assert.deepEqual(started,[1]);assert.equal(result[0].status,'FAIL');assert.deepEqual(stopped,['read','booking']);
});
test('verified full-flow completion may advance while purchased seats stay consumed',async()=>{
 let runs=0;
 const result=await runCampaign({runId:'r',maxLevel:1,workload:'full-flow'}, {prepare:async()=>({}),baseline:async()=>({healthy:true}),run:async()=>{runs++;return {};},reconcile:async()=>({unresolved:[],foreignActivity:false,journeyResolved:true,seatReleaseVerified:false,consumedSeatIds:['seat-1']}),score:async()=>({status:'PASS'}),stop:async()=>{},save:async()=>{}});
 assert.equal(runs,1);assert.equal(result[0].status,'PASS');
});
test('unresolved cleanup prevents next level even when metrics pass',async()=>{
 let runs=0;
 const result=await runCampaign({runId:'r',maxLevel:2},{prepare:async()=>({}),baseline:async()=>({healthy:true}),run:async()=>{runs++;return {};},reconcile:async()=>({unresolved:['order'],seatReleaseVerified:false}),score:async m=>({level:m.level,status:'PASS'}),stop:async()=>{},save:async()=>{}});
 assert.equal(runs,1);assert.notEqual(result[0].status,'PASS');
});
