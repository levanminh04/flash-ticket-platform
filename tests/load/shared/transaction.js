import { performBooking } from './actions.js';
import { validateFullFlowEvidence } from './contracts.js';
import { phaseAt } from './model.js';

const readBody=response=>{
  if(response&&typeof response.body==='object')return response.body;
  try{return JSON.parse(response?.body??'');}catch{return null;}
};
const unwrap=response=>response?.success===true?response.data:null;
const outcome=(kind,code,startedAt,now,extra={})=>{const endedAt=now();return {outcome:{kind,code},startedAt,endedAt,duration:endedAt-startedAt,...extra};};
const requestTimeout=(config,deadline,now)=>{
  const remaining=deadline-now();
  if(remaining<=0)return null;
  return `${Math.max(1,Math.floor(Math.min(config.requestTimeoutSeconds*1000,remaining)))}ms`;
};
const responseTags=(phase,endpoint,name)=>({phase,endpoint,eventBucket:'all',name});

export function startTransaction({config:c,intent,session,elapsedMs,requestApp,emit,now=Date.now}) {
  const startedAt=now(),deadline=startedAt+c.journey.deadlineSeconds*1000,phase=phaseAt(elapsedMs);
  const done=(kind,code,extra={})=>{
    const result=outcome(kind,code,startedAt,now,extra);
    emit(kind==='success'?'transaction_completed':kind==='ambiguous'?'journey_ambiguous':'journey_failed',{
      phase,startedAt,endedAt:result.endedAt,duration:result.duration,orderId:result.orderId,attemptId:result.attemptId,code,
    });
    return {state:'terminal',result};
  };
  emit('journey_started',{phase,startedAt,iterationIndex:intent.iterationIndex});
  if(!session||session.expiresAt<=startedAt+1000)return done('failed','TOKEN_EXPIRED');
  if(!intent?.key||!intent.paymentKey||intent.key===intent.paymentKey)return done('failed','IDEMPOTENCY_KEY_INVALID');

  let orderRequestStarted=false;
  let booking;
  try{
    booking=performBooking({
      config:c,intent,session,elapsedMs,now,
      request:(method,url,body,params)=>{
        orderRequestStarted=true;
        const timeout=requestTimeout(c,deadline,now);
        if(!timeout)throw Error('JOURNEY_DEADLINE_EXCEEDED');
        return requestApp(method,url,body,{...params,timeout});
      },
      emit:(event,record)=>emit(event==='started'?'booking_started':'booking_outcome',{
        phase:record.phase,startedAt:record.startedAt,endedAt:record.endedAt,duration:record.duration,
        status:record.status,outcome:typeof record.outcome==='string'?record.outcome:record.outcome?.kind,orderId:record.orderId??record.outcome?.orderId,code:record.code??record.outcome?.code,
      }),
    });
  }catch{return done(orderRequestStarted?'ambiguous':'failed',orderRequestStarted?'ORDER_CREATE_OUTCOME_UNKNOWN':'BOOKING_PRECONDITION_FAILED');}
  if(booking.outcome.kind!=='success')return done(booking.outcome.kind==='ambiguous'?'ambiguous':'failed',booking.outcome.code,{orderId:booking.outcome.orderId});
  const orderId=booking.outcome.orderId;
  emit('booking_accepted',{phase,startedAt:now(),orderId});

  if(now()>=deadline)return done('ambiguous','JOURNEY_DEADLINE_EXCEEDED',{orderId});
  const paymentTimeout=requestTimeout(c,deadline,now);
  if(!paymentTimeout)return done('ambiguous','JOURNEY_DEADLINE_EXCEEDED',{orderId});
  emit('payment_attempt_started',{phase,startedAt:now(),orderId});
  let paymentResponse;
  try{
    paymentResponse=requestApp('POST',`${c.baseUrl}/api/v1/payments`,JSON.stringify({orderId}),{
      headers:{Authorization:`Bearer ${session.accessToken}`,'Content-Type':'application/json','Idempotency-Key':intent.paymentKey},
      timeout:paymentTimeout,redirects:0,responseType:'text',tags:responseTags(phase,'payment','POST /api/v1/payments'),
    });
  }catch{return done('ambiguous','PAYMENT_CREATE_OUTCOME_UNKNOWN',{orderId});}
  if(!paymentResponse?.status||paymentResponse.status>=500)return done('ambiguous','PAYMENT_CREATE_OUTCOME_UNKNOWN',{orderId});
  if(paymentResponse.status===401||paymentResponse.status===403)return done('failed','BUYER_AUTH_FAILED',{orderId});
  if(paymentResponse.status!==200)return done('failed','PAYMENT_CREATE_REJECTED',{orderId});
  const paymentStart=unwrap(readBody(paymentResponse));
  if(!paymentStart||paymentStart.orderId!==orderId||paymentStart.attemptState!=='PENDING'||!paymentStart.attemptId||paymentStart.currency!=='VND'||!paymentStart.amount||!Number.isFinite(Date.parse(paymentStart.expiresAt))||Date.parse(paymentStart.expiresAt)<=now()||typeof paymentStart.paymentUrl!=='string')
    return done('failed','PAYMENT_START_CONTRACT_INVALID',{orderId});

  emit('payment_attempt_created',{phase,startedAt:now(),orderId,attemptId:paymentStart.attemptId,amount:paymentStart.amount});
  return {state:'ready',context:{config:c,intent,session,phase,startedAt,deadline,orderId,attemptId:paymentStart.attemptId,amount:paymentStart.amount,paymentUrl:paymentStart.paymentUrl,expiresAt:paymentStart.expiresAt}};
}

export function finishTransaction({context,checkoutResult,requestApp,emit,now=Date.now,wait=()=>{}}) {
  const {config:c,intent,session,phase,startedAt,deadline,orderId,attemptId,amount}=context;
  const done=(kind,code,extra={})=>{
    const result=outcome(kind,code,startedAt,now,extra);
    emit(kind==='success'?'transaction_completed':kind==='ambiguous'?'journey_ambiguous':'journey_failed',{
      phase,startedAt,endedAt:result.endedAt,duration:result.duration,orderId:result.orderId,attemptId:result.attemptId,code,
    });
    return result;
  };
  if(checkoutResult?.outcome!=='success')return done('ambiguous',checkoutResult?.code||'SANDBOX_CHECKOUT_UNAVAILABLE',{orderId,attemptId});

  const journeyIntent={...intent,orderId,attemptId,amount};
  let paymentConfirmed=false;
  for(let poll=0;poll<c.journey.maxPollAttempts&&now()<deadline;poll++){
    const results=[];
    for(const [path,endpoint] of [
      [`/api/v1/orders/${orderId}`,'order'],
      [`/api/v1/orders/${orderId}/payment`,'payment'],
      [`/api/v1/orders/${orderId}/tickets`,'tickets'],
    ]){
      const timeout=requestTimeout(c,deadline,now);
      if(!timeout)break;
      let response;
      try{
        response=requestApp('GET',`${c.baseUrl}${path}`,null,{
          headers:{Authorization:`Bearer ${session.accessToken}`},timeout,redirects:0,responseType:'text',
          tags:responseTags(phase,endpoint,`GET ${endpoint}`),
        });
      }catch{response=null;}
      if(response?.status===401||response?.status===403)return done('failed','BUYER_AUTH_FAILED',{orderId,attemptId});
      if(response?.status!==200){results.push(null);continue;}
      const parsed=readBody(response);
      results.push(endpoint==='payment'?unwrap(parsed):parsed);
    }
    if(results.length===3&&results.every(Boolean)){
      const evidence=validateFullFlowEvidence({intent:journeyIntent,order:results[0],payment:results[1],tickets:results[2],expectedTicketCount:1});
      if(!paymentConfirmed&&results[1].acceptedChargeId&&results[1].latestAttempt?.attemptState==='SUCCEEDED'){
        paymentConfirmed=true;
        emit('payment_confirmed',{phase,startedAt,observedAt:now(),orderId,attemptId});
      }
      if(evidence.kind==='success')return done('success',null,{orderId,attemptId,ticketIds:evidence.ticketIds});
      if(evidence.kind==='failed'||evidence.kind==='contract')return done('failed',evidence.code,{orderId,attemptId});
    }
    if(poll+1<c.journey.maxPollAttempts&&now()+c.journey.pollIntervalSeconds*1000<deadline)wait(c.journey.pollIntervalSeconds*1000);
  }
  return done('ambiguous','FULL_FLOW_COMPLETION_NOT_OBSERVED',{orderId,attemptId});
}

export function performTransaction(args) {
  const started=startTransaction(args);
  if(started.state==='terminal')return started.result;
  const {context}=started;
  let checkoutResult;
  try{
    checkoutResult=args.checkout({paymentUrl:context.paymentUrl,config:{workload:context.config.workload,sandboxEnabled:context.config.sandboxEnabled},attemptId:context.attemptId,orderId:context.orderId});
  }catch{checkoutResult={outcome:'ambiguous',code:'SANDBOX_CHECKOUT_OUTCOME_UNKNOWN'};}
  return finishTransaction({context,checkoutResult,requestApp:args.requestApp,emit:args.emit,now:args.now,wait:args.wait});
}
