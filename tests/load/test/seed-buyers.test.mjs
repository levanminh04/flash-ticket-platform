import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp,rm,readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { seedBuyers } from '../seed-buyers.mjs';

test('committed create timeout is recovered without duplicate buyer',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-buyers-'));const users=new Map();let creates=0;
 const cfg={enableWrites:true,fixtureId:'test',issuer:'https://auth.test/realms/test',paths:{fixture:dir},limits:{maxBuyers:3,maxOutputMiB:10},credentials:{provisionId:'provision',provisionSecret:'secret'},pacing:{seed:1}};
 const fetchImpl=async(url,init={})=>{
  const u=new URL(url),path=u.pathname;
  if(path.endsWith('/token'))return Response.json({access_token:'admin-token',expires_in:300});
  if(path.endsWith('/roles/BUYER'))return Response.json({id:'role',name:'BUYER'});
  if(path.endsWith('/users')&&(!init.method||init.method==='GET'))return Response.json([...users.values()].filter(x=>x.username===u.searchParams.get('username')));
  if(path.endsWith('/users')&&init.method==='POST'){
   creates++;const b=JSON.parse(init.body),user={...b,id:`user-${creates}`,createdTimestamp:Date.now()};users.set(user.id,user);
   if(creates===2)throw Error('response lost after commit');return new Response(null,{status:201,headers:{location:`https://auth.test${path}/${user.id}`}});
  }
  if(path.endsWith('/role-mappings/realm')&&init.method==='POST')return new Response(null,{status:204});
  if(path.endsWith('/role-mappings/realm/composite'))return Response.json([{id:'role',name:'BUYER'}]);
  throw Error('unexpected route '+path);
 };
 try{
  const result=await seedBuyers(cfg,3,{fetchImpl,waitImpl:async()=>{}});
  assert.equal(result.count,3);assert.equal(new Set(result.subjects).size,3);assert.equal(creates,3);
  const again=await seedBuyers(cfg,3,{fetchImpl,waitImpl:async()=>{}});assert.equal(again.count,3);assert.equal(creates,3);
  assert.doesNotMatch(await readFile(join(dir,'seed.ndjson'),'utf8'),/admin-token|"password"/);
 }finally{await rm(dir,{recursive:true,force:true});}
});
test('buyer cap and missing authorization prevent all mutations',async()=>{
 let called=false;
 await assert.rejects(seedBuyers({enableWrites:false},3,{fetchImpl:()=>{called=true;}}),/WRITES/);
 await assert.rejects(seedBuyers({enableWrites:true,limits:{maxBuyers:2}},3,{fetchImpl:()=>{called=true;}}),/BUYER_BUDGET/);
 assert.equal(called,false);
});
