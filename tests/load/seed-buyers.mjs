import { join } from 'node:path';
import { randomBytes } from 'node:crypto';
import { readJson,writePrivateJson,appendJournal,withRunLock } from './state.mjs';
import { requestApi,requireStatus,wait } from './api.mjs';

export async function seedBuyers(config,count,{fetchImpl=fetch,waitImpl=wait}={}) {
 if(!config.enableWrites)throw Error('PROD_WRITES_DISABLED');
 if(!Number.isInteger(count)||count<1||!Number.isInteger(config.limits?.maxBuyers)||count>config.limits.maxBuyers)throw Error('BUYER_BUDGET_EXCEEDED');
 if(!config.credentials?.provisionId||!config.credentials.provisionSecret)throw Error('MISSING_PROVISION_CREDENTIALS');
 const dir=config.paths.fixture,path=join(dir,'buyers.json'),journal=join(dir,'seed.ndjson');
 return withRunLock(join(dir,'seed-buyers.lock'),async()=>{
  const state=await readJson(path,{schemaVersion:1,fixtureId:config.fixtureId,buyers:[]});
  if(state.fixtureId!==config.fixtureId)throw Error('FIXTURE_OWNERSHIP_MISMATCH');
  const realm=new URL(config.issuer).pathname.split('/').at(-1),base=`/admin/realms/${realm}`;
  let adminToken,expires=0;
  const admin=async(method,p,body)=>{
   await waitImpl(1000/config.pacing.seed);
   if(Date.now()>expires){
    const r=await fetchImpl(`${config.issuer}/protocol/openid-connect/token`,{method:'POST',redirect:'manual',signal:AbortSignal.timeout(15000),headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({grant_type:'client_credentials',client_id:config.credentials.provisionId,client_secret:config.credentials.provisionSecret}).toString()});
    if(r.status!==200)throw Error(`PROVISION_AUTH_${r.status}`);
    const data=await r.json();adminToken=data.access_token;expires=Date.now()+Math.max(0,(data.expires_in-10))*1000;
    if(!adminToken)throw Error('PROVISION_AUTH_INVALID');
   }
   return requestApi(config,{origin:'keycloak',method,path:base+p,token:adminToken,body},fetchImpl);
  };
  const role=requireStatus(await admin('GET','/roles/BUYER'),200);
  for(let i=0;i<count;i++) {
   let b=state.buyers[i];
   if(!b){
    const username=`k6-${config.fixtureId}-${i}`;
    b={username,email:`${username}@example.invalid`,password:randomBytes(24).toString('base64url'),plannedAt:Date.now(),attempted:false};state.buyers.push(b);await writePrivateJson(path,state);
   }
   if(!b.subject){
    const lookup=()=>admin('GET',`/users?username=${encodeURIComponent(b.username)}&exact=true`);
    let matches=requireStatus(await lookup(),200);
    if(matches.length&&!b.attempted)throw Error('BUYER_NAME_COLLISION');
    if(!matches.length){
     if(b.attempted)throw Error('BUYER_CREATE_UNRESOLVED');
     b.attempted=true;await writePrivateJson(path,state);await appendJournal(journal,{step:'create-buyer-intent',index:i,username:b.username,at:Date.now()});
     try {
      const r=await admin('POST','/users',{username:b.username,email:b.email,enabled:true,emailVerified:true,credentials:[{type:'password',value:b.password,temporary:false}]});
      if(r.status!==201)throw Error(`BUYER_CREATE_${r.status}`);
     }catch(e){if(e.message!=='API_TRANSPORT_AMBIGUOUS')throw e;}
     matches=requireStatus(await lookup(),200);
    }
    if(matches.length!==1||matches[0].email!==b.email||matches[0].username!==b.username||matches[0].createdTimestamp<b.plannedAt-5000)throw Error('BUYER_OWNERSHIP_UNRESOLVED');
    b.subject=matches[0].id;await writePrivateJson(path,state);
   }
   const rolesPath=`/users/${encodeURIComponent(b.subject)}/role-mappings/realm`;
   const before=requireStatus(await admin('GET',rolesPath+'/composite'),200);
   if(before.some(r=>['ADMIN','ORGANIZER'].includes(r.name)))throw Error('BUYER_PRIVILEGE_REJECTED');
   if(!before.some(r=>r.name==='BUYER'))requireStatus(await admin('POST',rolesPath,[role]),204);
   const roles=requireStatus(await admin('GET',rolesPath+'/composite'),200);
   if(!roles.some(r=>r.name==='BUYER')||roles.some(r=>['ADMIN','ORGANIZER'].includes(r.name)))throw Error('BUYER_ROLE_INVALID');
   b.ready=true;await writePrivateJson(path,state);await appendJournal(journal,{step:'buyer-ready',index:i,subject:b.subject});
  }
  return {buyersPath:path,count:state.buyers.length,subjects:state.buyers.map(b=>b.subject)};
 });
}
