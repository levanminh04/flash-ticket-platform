import { randomUUID } from 'node:crypto';
import { join } from 'node:path';
import { readJson,writePrivateJson,appendJournal,withRunLock } from './state.mjs';
import { requestApi,requireStatus,wait } from './api.mjs';

export function buildSeatMap({layoutId,sectorId,seatIds,ticketTypeId}) {
 const rows=Math.ceil(seatIds.length/100),height=Math.max(100,rows*10+20);
 return {schemaVersion:1,layoutId,name:'K6 test layout',canvasWidth:1020,canvasHeight:height,backgroundImageReference:null,layoutData:{schemaVersion:1,decorations:[]},sectors:[{
  sectorId,name:'K6 SEATED',code:'K6',kind:'SEATED',configuredCapacity:String(seatIds.length),displayOrder:0,colorCode:'#336699',
  geometry:{schemaVersion:1,shape:{shapeType:'rectangle',bounds:{x:0,y:0,width:1020,height}},editorVisible:true,editorLocked:false,
   seatLayout:{mode:'grid',rows,seatsPerRow:100,gapX:10,gapY:10,paddingX:10,paddingY:10,offsetX:0,offsetY:0,seatRadius:3,rowStartCharCode:65,seatStartNumber:1}},
  seats:seatIds.map((seatId,i)=>({seatId,seatLabel:`R${Math.floor(i/100)+1}-${i%100+1}`,rowName:`R${Math.floor(i/100)+1}`,seatNumber:String(i%100+1),coordX:10+(i%100)*10,coordY:10+Math.floor(i/100)*10,ticketTypeId,isHidden:false})),
 }]};
}
export async function seedEvents(config,model,sessions,generation,{api,waitImpl=wait}={}) {
 if(!config.enableWrites)throw Error('PROD_WRITES_DISABLED');
 const needed=model.eventSeatBudget.reduce((a,b)=>a+b,0);
 if(!Number.isSafeInteger(config.limits?.maxSeats)||needed>config.limits.maxSeats)throw Error('SEAT_BUDGET_EXCEEDED');
 if(model.eventSeatBudget.some(n=>n>1000)&&!Number.isSafeInteger(config.limits.maxSeedPayloadKiB))throw Error('SEED_PAYLOAD_BUDGET_REQUIRED');
 if(config.limits.maxSeedPayloadKiB){
  for(const count of model.eventSeatBudget){
   const sampleId='00000000-0000-4000-8000-000000000001';
   const map=buildSeatMap({layoutId:sampleId,sectorId:sampleId,ticketTypeId:sampleId,seatIds:Array.from({length:count},()=>sampleId)});
   if(Buffer.byteLength(JSON.stringify(map))>config.limits.maxSeedPayloadKiB*1024)throw Error('SEED_PAYLOAD_BUDGET_EXCEEDED');
  }
 }
 if(!/^[a-z0-9-]{1,64}$/i.test(generation))throw Error('INVALID_GENERATION');
 if(!config.fixture?.venueId||config.fixture.feeRate===undefined||config.fixture.feeRate==='')throw Error('MISSING_VENUE_OR_FEE');
 const times=['saleStartsAt','saleEndsAt','startsAt','endsAt'].map(k=>Date.parse(config.fixture[k]));
 if(times.some(t=>!Number.isFinite(t))||times[0]>=times[1]||times[2]>=times[3]||times[1]>times[3]||times[1]<Date.now()+200000)throw Error('INVALID_FIXTURE_TIME_WINDOW');
 const dir=config.paths.fixture,path=join(dir,'events.json'),journal=join(dir,'seed.ndjson');
 const call=async(req)=>{await waitImpl(1000/config.pacing.seed);return api?api(req):requestApi(config,{origin:'app',...req});};
 const organizer=sessions.organizerSession,admin=sessions.adminSession;
 if(!organizer?.subject||!organizer.accessToken||!admin?.accessToken)throw Error('SEED_SESSIONS_REQUIRED');
 return withRunLock(join(dir,'seed-events.lock'),async()=>{
  const state=await readJson(path,{schemaVersion:1,fixtureId:config.fixtureId,generations:{}});
  if(state.fixtureId!==config.fixtureId)throw Error('FIXTURE_OWNERSHIP_MISMATCH');
  const otherCount=Object.entries(state.generations).filter(([g])=>g!==generation).flatMap(([,entries])=>entries).reduce((n,e)=>n+e.seatIds.length,0);
  if(otherCount+needed>config.limits.maxSeats)throw Error('TOTAL_SEAT_BUDGET_EXCEEDED');
  const entries=state.generations[generation]??=[];
  for(let i=0;i<10;i++) {
   let e=entries[i];
   if(!e){e={generation,index:i,title:`[K6 TEST — KHÔNG THANH TOÁN] ${config.fixtureId}-${generation}-${i}`,layoutId:randomUUID(),sectorId:randomUUID(),seatIds:Array.from({length:model.eventSeatBudget[i]},()=>randomUUID()),plannedAt:Date.now(),organizerSubject:organizer.subject};entries.push(e);await writePrivateJson(path,state);}
   if(e.seatIds.length<model.eventSeatBudget[i]||e.organizerSubject!==organizer.subject)throw Error('FIXTURE_GENERATION_MISMATCH');
   if(!e.eventId){
    if(e.attempted){
     let cursor=null,matches=[];
     do {
      const page=requireStatus(await call({method:'GET',path:`/api/v1/organizer/events?size=100${cursor?`&cursor=${encodeURIComponent(cursor)}`:''}`,token:organizer.accessToken}),200);
      matches.push(...page.items.filter(x=>x.title===e.title));cursor=page.nextCursor;
     }while(cursor);
     if(matches.length!==1)throw Error('EVENT_CREATE_UNRESOLVED');e.eventId=matches[0].eventId;
    }else{
     e.attempted=true;await writePrivateJson(path,state);await appendJournal(journal,{step:'create-event-intent',generation,index:i,title:e.title});
     const draft={title:e.title,shortDescription:'K6 TEST — KHÔNG THANH TOÁN',description:'Synthetic load-test fixture. Do not purchase.',categoryId:null,venueId:config.fixture.venueId,mode:'SEAT_MAP',startsAt:config.fixture.startsAt,endsAt:config.fixture.endsAt,saleStartsAt:config.fixture.saleStartsAt,saleEndsAt:config.fixture.saleEndsAt,purchaseLimit:e.seatIds.length,images:[],ticketTypes:[],promotions:[]};
     const result=requireStatus(await call({method:'POST',path:'/api/v1/organizer/events',token:organizer.accessToken,body:draft}),201);
     e.eventId=result.eventId;
    }
    await writePrivateJson(path,state);
   }
   const ownPath=`/api/v1/organizer/events/${e.eventId}`;
   const owner=async()=>{
    const o=requireStatus(await call({method:'GET',path:ownPath,token:organizer.accessToken}),200);
    if(o.organizerSubject!==organizer.subject||o.title!==e.title||o.mode!=='SEAT_MAP')throw Error('EVENT_OWNERSHIP_MISMATCH');return o;
   };
   let o=await owner();
   if(o.status==='DRAFT'){
    if(!o.seatMap){
     requireStatus(await call({method:'PUT',path:`${ownPath}/seat-map?rowVersion=${o.rowVersion}`,token:organizer.accessToken,body:buildSeatMap({...e,ticketTypeId:null})}),200);o=await owner();
    }
    if(o.seatMap.layoutId!==e.layoutId||o.seatMap.sectors[0]?.sectorId!==e.sectorId)throw Error('SEAT_MAP_OWNERSHIP_MISMATCH');
    if(!o.ticketTypes.length){
     requireStatus(await call({method:'PUT',path:`${ownPath}/ticket-types`,token:organizer.accessToken,body:{rowVersion:o.rowVersion,ticketTypes:[{ticketTypeId:null,sectorId:e.sectorId,name:'K6 test seat',unitPrice:config.fixture.unitPrice,currency:'VND',colorCode:'#336699'}]}}),200);o=await owner();
    }
    if(o.ticketTypes.length!==1||o.ticketTypes[0].sectorId!==e.sectorId)throw Error('TICKET_TYPE_OWNERSHIP_MISMATCH');
    e.ticketTypeId=o.ticketTypes[0].ticketTypeId;
    if(o.seatMap.sectors[0].seats.some(s=>s.ticketTypeId!==e.ticketTypeId)){
     requireStatus(await call({method:'PUT',path:`${ownPath}/seat-map?rowVersion=${o.rowVersion}`,token:organizer.accessToken,body:buildSeatMap(e)}),200);o=await owner();
    }
    requireStatus(await call({method:'POST',path:`${ownPath}/submit`,token:organizer.accessToken,body:{rowVersion:o.rowVersion}}),200);o=await owner();
   }
   if(o.status==='PENDING_APPROVAL'){
    requireStatus(await call({method:'POST',path:`/api/v1/admin/events/${e.eventId}/approve`,token:admin.accessToken,body:{rowVersion:o.rowVersion,feeRate:config.fixture.feeRate}}),200);o=await owner();
   }
   if(o.status==='APPROVED'){
    requireStatus(await call({method:'POST',path:`${ownPath}/publish`,token:organizer.accessToken,body:{rowVersion:o.rowVersion}}),200);o=await owner();
   }
   if(o.status!=='PUBLISHED')throw Error('EVENT_NOT_PUBLISHED');
   e.ticketTypeId=o.ticketTypes[0]?.ticketTypeId;e.sourceConfigVersion=o.sourceConfigVersion;e.purchaseLimit=o.purchaseLimit;e.ready=true;
   await writePrivateJson(path,state);await appendJournal(journal,{step:'event-published',eventId:e.eventId,generation,index:i});
  }
  await assertFixtureReady(config,entries,model,{api:call,waitImpl});return entries;
 });
}
export async function assertFixtureReady(config,events,model,{api,waitImpl=wait}={}) {
 const call=api??(req=>requestApi(config,{origin:'app',...req}));
 const deadline=Date.now()+Math.min(config.pacing.reconcileSeconds,60)*1000;
 let last;
 do {
  try {
   const bytesByEndpoint={},sourceVersions=[];
   for(const [i,e] of events.entries()){
    const detail=requireStatus(await call({method:'GET',path:`/api/v1/events/${e.eventId}`}),200);
    const availability=requireStatus(await call({method:'GET',path:`/api/v1/events/${e.eventId}/availability`}),200);
    if(detail.eventId!==e.eventId||!detail.seatMap||availability.eventId!==e.eventId||(e.sourceConfigVersion&&availability.sourceConfigVersion!==e.sourceConfigVersion))throw Error('FIXTURE_NOT_VISIBLE');
    const available=new Set(availability.seats.filter(s=>s.state==='AVAILABLE').map(s=>s.seatId));
    if(e.seatIds.length<model.eventSeatBudget[i]||e.seatIds.some(id=>!available.has(id)))throw Error('FIXTURE_NOT_AVAILABLE');
    sourceVersions.push(availability.sourceConfigVersion);bytesByEndpoint[e.eventId]={detail:Buffer.byteLength(JSON.stringify(detail)),availability:Buffer.byteLength(JSON.stringify(availability))};
   }
   return {sourceVersions,bytesByEndpoint,availableSeats:events.reduce((n,e)=>n+e.seatIds.length,0)};
  }catch(err){last=err;await waitImpl(config.pacing.pollSeconds*1000);}
 }while(Date.now()<deadline);
 throw Error(`FIXTURE_READINESS_FAILED: ${last?.message??'UNKNOWN'}`);
}
