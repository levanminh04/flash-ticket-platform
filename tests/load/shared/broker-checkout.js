const BROKER_ORIGIN='http://127.0.0.1:18090';
const BROKER_PATH='/internal/provider-checkout';
const ALLOWED_CODES=new Set([
 'AUTH_REQUIRED','REQUEST_INVALID','BODY_TOO_LARGE','METHOD_NOT_ALLOWED','NOT_FOUND','REQUEST_EXPIRED',
 'DUPLICATE_INTENT','BUYER_BUSY','ORDER_ALREADY_DISPATCHED','ATTEMPT_ALREADY_DISPATCHED','BROKER_BUSY',
 'BROKER_STOPPING','CHECKOUT_AMBIGUOUS','CHECKOUT_BLOCKED','BROKER_FAILURE','BROWSER_INPUT_INVALID',
 'BROWSER_HANDOFF_UNSUPPORTED','BROWSER_REQUEST_DENIED','BROWSER_ACTION_FAILED','BROWSER_CLOSE_UNCONFIRMED',
 'JOURNEY_DEADLINE_EXCEEDED','BROKER_OUTCOME_UNKNOWN','BROKER_RESPONSE_INVALID'
]);
const ALLOWED_REPLY_KEYS=new Set(['outcome','code','uiStartedAt','uiEndedAt']);

function responseBody(response){
 if(response&&typeof response.body==='object')return response.body;
 try{return JSON.parse(response?.body??'');}catch{return null;}
}
function sanitizedCode(value,fallback){return typeof value==='string'&&ALLOWED_CODES.has(value)?value:fallback;}
function validTimes(reply,context){
 const hasStart=Object.hasOwn(reply,'uiStartedAt'),hasEnd=Object.hasOwn(reply,'uiEndedAt');
 if(hasStart!==hasEnd)return false;
 if(!hasStart)return reply.outcome!=='success';
 return Number.isSafeInteger(reply.uiStartedAt)&&Number.isSafeInteger(reply.uiEndedAt)&&
  reply.uiStartedAt>=context.startedAt&&reply.uiStartedAt<=context.deadline&&
  reply.uiEndedAt>=reply.uiStartedAt&&reply.uiEndedAt<=context.deadline;
}
function parseReply(response,context){
 const body=responseBody(response);
 if(!body||typeof body!=='object'||Array.isArray(body)||Object.keys(body).some(key=>!ALLOWED_REPLY_KEYS.has(key))||
  !['success','blocked','ambiguous'].includes(body.outcome)||!validTimes(body,context))return {outcome:'ambiguous',code:'BROKER_RESPONSE_INVALID'};
 if(Object.hasOwn(body,'code')&&!ALLOWED_CODES.has(body.code))return {outcome:'ambiguous',code:'BROKER_RESPONSE_INVALID'};
 return {outcome:body.outcome,...(body.code?{code:body.code}:{}),...(Object.hasOwn(body,'uiStartedAt')?{uiStartedAt:body.uiStartedAt,uiEndedAt:body.uiEndedAt}:{})};
}

// The broker POST is a one-shot mutation; a transport error may follow a durable dispatch.
export function completeBrokerCheckout({context,broker,request,now=Date.now}){
 const invalid={outcome:'blocked',code:'BROKER_RESPONSE_INVALID'};
 if(!context||!broker||broker.address!==BROKER_ORIGIN||typeof broker.token!=='string'||!broker.token||typeof request!=='function'||
  !Number.isSafeInteger(context.startedAt)||!Number.isSafeInteger(context.deadline)||!context.intent||
  !Number.isSafeInteger(context.intent.iterationIndex)||!Number.isSafeInteger(context.intent.buyerIndex)||
  typeof context.orderId!=='string'||typeof context.attemptId!=='string'||typeof context.amount!=='string'||
  typeof context.paymentUrl!=='string'||context.paymentUrl.length>8192)return invalid;
 const remaining=Math.floor(context.deadline-now());
 if(remaining<=0)return {outcome:'ambiguous',code:'JOURNEY_DEADLINE_EXCEEDED'};
 const timeout=Math.max(1,Math.min(10_000,context.config?.requestTimeoutSeconds*1000||10_000,remaining));
 const body={runId:context.intent.runId,iterationIndex:context.intent.iterationIndex,buyerIndex:context.intent.buyerIndex,
  orderId:context.orderId,attemptId:context.attemptId,amount:context.amount,paymentUrl:context.paymentUrl,
  journeyStartedAt:context.startedAt,deadline:context.deadline};
 if(typeof body.runId!=='string'||!body.runId)return invalid;
 let response;
 try{
  response=request('POST',BROKER_ORIGIN+BROKER_PATH,JSON.stringify(body),{
   headers:{Authorization:`Bearer ${broker.token}`,'Content-Type':'application/json'},timeout:`${timeout}ms`,redirects:0,
   responseType:'text',tags:{name:'POST provider checkout',lane:'ipc',endpoint:'provider-checkout'},
  });
 }catch{return {outcome:'ambiguous',code:'BROKER_OUTCOME_UNKNOWN'};}
 if(!response||response.status!==200){
  const parsed=responseBody(response),code=sanitizedCode(parsed?.code,'BROKER_OUTCOME_UNKNOWN');
  const definitelyRejected=[400,401,404,405,409,413].includes(response?.status);
  return {outcome:definitelyRejected?'blocked':'ambiguous',code};
 }
 return parseReply(response,context);
}
