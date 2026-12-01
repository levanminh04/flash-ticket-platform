import { wait,requireStatus } from './api.mjs';
import { validateFullFlowEvidence } from './shared/contracts.js';
export async function reconcileRun(config,state,api,{waitImpl=wait}={}) {
 if(!config.enableWrites)throw Error('PROD_WRITES_DISABLED');
 if(!state.workersStopped)throw Error('WORKERS_MUST_BE_STOPPED');
 const deadline=Date.now()+config.pacing.reconcileSeconds*1000;
 const intents=state.intents, sessions=state.sessions;
 let unresolved=intents.slice(),cancelled=0,expired=0,foreignActivity=false;
 const resolved=new Set(),cancelledIds=new Set(),consumedSeatIds=new Set();
 const call=async req=>{await waitImpl(1000/config.pacing.cleanup);return api(req);};
 do {
  const next=[];
  for(const buyerIndex of new Set(unresolved.map(i=>i.buyerIndex))){
   const session=sessions[buyerIndex];if(!session)throw Error('CLEANUP_SESSION_MISSING');
   const wanted=unresolved.filter(i=>i.buyerIndex===buyerIndex),orders=[];let page=0,totalPages;
   do{
    const data=requireStatus(await call({method:'GET',path:`/api/v1/orders?page=${page}&size=100`,token:session.accessToken}),200);
    if(!Array.isArray(data.items)||!Number.isInteger(data.totalPages)||data.totalPages>100000)throw Error('ORDER_PAGE_INVALID');
    orders.push(...data.items);totalPages=data.totalPages;page++;
   }while(page<totalPages);
   for(const intent of wanted){
    const matches=orders.filter(o=>o.eventId===intent.eventId&&o.items?.flatMap(x=>x.seats??[]).some(s=>s.seatId===intent.seatId)&&(!intent.orderId||o.orderId===intent.orderId));
    if(matches.length===0&&intent.outcome==='auth'&&[401,403].includes(intent.status)){
     const availability=requireStatus(await call({method:'GET',path:`/api/v1/events/${intent.eventId}/availability`}),200);
     if(!availability.seats?.some(s=>s.seatId===intent.seatId&&s.state==='AVAILABLE'))next.push(intent);
     continue;
    }
    if(matches.length!==1){next.push(intent);continue;}
    let order=matches[0];
    if(session.email&&order.customerEmail!==session.email){foreignActivity=true;next.push(intent);continue;}
    if(['full-flow-v1','full-flow-browser-v1'].includes(intent.workloadVersion)&&(intent.paymentAttemptStarted||intent.attemptId)){
     if(order.state!=='COMPLETED'){next.push(intent);continue;}
     try{
      const paymentResponse=requireStatus(await call({method:'GET',path:`/api/v1/orders/${order.orderId}/payment`,token:session.accessToken}),200);
      const ticketsResponse=requireStatus(await call({method:'GET',path:`/api/v1/orders/${order.orderId}/tickets`,token:session.accessToken}),200);
      const payment=paymentResponse.data??paymentResponse,tickets=ticketsResponse.data??ticketsResponse;
      const expectedTicketCount=order.items?.reduce((total,item)=>total+(Number.isInteger(item.quantity)?item.quantity:0),0);
      const evidence=validateFullFlowEvidence({intent:{...intent,orderId:order.orderId},order,payment,tickets,expectedTicketCount});
      if(evidence.kind!=='success'){next.push(intent);continue;}
      resolved.add(order.orderId);consumedSeatIds.add(intent.seatId);continue;
     }catch{next.push(intent);continue;}
    }
    if(!['PENDING_PAYMENT','CANCELLED','EXPIRED'].includes(order.state)){foreignActivity=true;next.push(intent);continue;}
    if(order.state==='PENDING_PAYMENT'){
     const r=await call({method:'POST',path:`/api/v1/orders/${order.orderId}/cancel`,token:session.accessToken,body:{}});
     if(r.status!==200){next.push(intent);continue;}
     order=r.body;if(!['CANCELLED','EXPIRED'].includes(order.state)){next.push(intent);continue;}
     if(!cancelledIds.has(order.orderId)){cancelled++;cancelledIds.add(order.orderId);}
    }else if(order.state==='EXPIRED'&&!resolved.has(order.orderId))expired++;
    const availability=requireStatus(await call({method:'GET',path:`/api/v1/events/${intent.eventId}/availability`}),200);
    if(!availability.seats?.some(s=>s.seatId===intent.seatId&&s.state==='AVAILABLE')){next.push({...intent,orderId:order.orderId});continue;}
    resolved.add(order.orderId);
   }
  }
  unresolved=next;
  if(foreignActivity)break;
  if(unresolved.length&&Date.now()<deadline)await waitImpl(config.pacing.pollSeconds*1000);
 }while(unresolved.length&&Date.now()<deadline);
 const journeyResolved=unresolved.length===0&&!foreignActivity;
 return {resolvedOrderIds:[...resolved],cancelled,expired,unresolved,foreignActivity,journeyResolved,consumedSeatIds:[...consumedSeatIds],seatReleaseVerified:journeyResolved&&consumedSeatIds.size===0};
}
