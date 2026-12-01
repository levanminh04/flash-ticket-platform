import {createServer} from 'node:http';
import {randomUUID} from 'node:crypto';
import {providerPageHtml,providerSubmittedHtml} from './test/fixtures/browser-provider.mjs';

export const fixtureUiContract={version:'fixture-v1',sandboxOrigin:'http://127.0.0.1:18090',cardNumber:'input[name="card"]',cardholder:'input[name="holder"]',issueDate:'input[name="issue"]',next:'button.next',otp:'input[name="otp"]',confirm:'button.confirm',handoff:{kind:'selector',selector:'main[data-provider-submitted="true"]'}};

// Handler dùng chung một listener; broker route nội bộ không đi vào handler fixture.
export function createBrowserFixtureHandler(fixtures){
 const orders=new Map(),submitted=new Set();
 const handler=(req,res)=>{
  let text='';req.on('data',chunk=>{text+=chunk;if(text.length>16384)req.destroy();});
  req.on('end',()=>{
   try{
    const url=new URL(req.url,'http://127.0.0.1:18090'),path=url.pathname;
    res.setHeader('Content-Type','application/json');
    if(path==='/provider'){
     const order=orders.get(url.searchParams.get('order'));if(!order)throw Error();
     res.setHeader('Content-Type','text/html');res.end(providerPageHtml().replace('action="/submit"',`action="/submit?order=${order.orderId}"`));return;
    }
    if(path==='/submit'&&req.method==='POST'){
     const orderId=url.searchParams.get('order');if(!orders.has(orderId))throw Error();submitted.add(orderId);
     res.setHeader('Content-Type','text/html');res.end(providerSubmittedHtml());return;
    }
    if(path==='/api/v1/orders'&&req.method==='POST'){
     const body=JSON.parse(text),fixture=fixtures.find(f=>f.eventId===body.eventId),seatId=body.selection.seatIds[0],rank=fixture?.seatIds.indexOf(seatId);
     if(!fixture||rank<0)throw Error();
     const order={orderId:randomUUID(),eventId:fixture.eventId,customerEmail:body.customerEmail,state:'PENDING_PAYMENT',currency:'VND',total:'1000',expiresAt:new Date(Date.now()+600000).toISOString(),items:[{orderItemId:randomUUID(),ticketTypeId:fixture.ticketTypeId,sectorId:fixture.sectorId,quantity:1,seats:[{seatId,seatLabel:`R${Math.floor(rank/100)+1}-${rank%100+1}`}]}]};
     orders.set(order.orderId,{...order,attemptId:randomUUID(),chargeId:randomUUID(),ticketId:randomUUID()});res.statusCode=201;res.end(JSON.stringify(order));return;
    }
    if(path==='/api/v1/payments'&&req.method==='POST'){
     const order=orders.get(JSON.parse(text).orderId);if(!order)throw Error();
     res.end(JSON.stringify({success:true,data:{orderId:order.orderId,attemptId:order.attemptId,attemptState:'PENDING',amount:'1000',currency:'VND',paymentUrl:`http://127.0.0.1:18090/provider?order=${order.orderId}`,expiresAt:order.expiresAt}}));return;
    }
    const match=/^\/api\/v1\/orders\/([^/]+)(?:\/(payment|tickets))?$/.exec(path);
    if(match){
     const order=orders.get(match[1]);if(!order)throw Error();const complete=submitted.has(order.orderId);
     if(match[2]==='payment')res.end(JSON.stringify({success:true,data:{orderId:order.orderId,acceptedChargeId:complete?order.chargeId:null,latestAttempt:{orderId:order.orderId,attemptId:order.attemptId,attemptState:complete?'SUCCEEDED':'PENDING',amount:'1000',currency:'VND'},refunds:[]}}));
     else if(match[2]==='tickets')res.end(JSON.stringify({issuanceState:complete?'COMPLETED':'PENDING',tickets:complete?[{ticketId:order.ticketId,eventId:order.eventId,orderItemId:order.items[0].orderItemId,seatLabel:order.items[0].seats[0].seatLabel,state:'VALID'}]:[]}));
     else res.end(JSON.stringify({...order,state:complete?'COMPLETED':'PENDING_PAYMENT'}));return;
    }
    if(['/api/v1/categories','/api/v1/venues'].includes(path)){res.end('[]');return;}
    res.end(JSON.stringify({eventId:fixtures.find(f=>path.includes(f.eventId))?.eventId??fixtures[0].eventId,mode:'SEAT_MAP',seatMap:{sectors:[]},items:[],nextCursor:null,totalLiveEvents:1,featured:[],upcoming:[],seats:[],sectors:[],ticketTypes:[]}));
   }catch{res.statusCode=400;res.end('{}');}
  });
 };
 return {handler,submitted};
}

// Backward-compatible test wrapper; production launcher owns the combined server.
export function createBrowserFixture(fixtures){
 const {handler,submitted}=createBrowserFixtureHandler(fixtures);
 return {server:createServer(handler),submitted};
}
