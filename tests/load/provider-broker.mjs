import {createServer} from 'node:http';
import {randomBytes,timingSafeEqual} from 'node:crypto';
import {appendJournal} from './state.mjs';
import {join} from 'node:path';
import {readFile} from 'node:fs/promises';
import {browserRequestDecision} from './shared/browser-checkout.js';

const LISTEN_HOST='127.0.0.1',LISTEN_PORT=18090,ENDPOINT='/internal/provider-checkout',MAX_BODY=16*1024,MAX_URL=8*1024,REQUEST_TIMEOUT=10_000;
const REQUEST_KEYS=['runId','iterationIndex','buyerIndex','orderId','attemptId','amount','paymentUrl','journeyStartedAt','deadline'];
const DISPATCH_KEYS=['type','runId','iterationIndex','buyerIndex','orderId','attemptId','amount','at'];
const codeResponses={AUTH_REQUIRED:[401,'AUTH_REQUIRED'],REQUEST_INVALID:[400,'REQUEST_INVALID'],BODY_TOO_LARGE:[413,'BODY_TOO_LARGE'],METHOD_NOT_ALLOWED:[405,'METHOD_NOT_ALLOWED'],NOT_FOUND:[404,'NOT_FOUND'],REQUEST_EXPIRED:[408,'REQUEST_EXPIRED'],DUPLICATE_INTENT:[409,'DUPLICATE_INTENT'],BUYER_BUSY:[409,'BUYER_BUSY'],ORDER_ALREADY_DISPATCHED:[409,'ORDER_ALREADY_DISPATCHED'],ATTEMPT_ALREADY_DISPATCHED:[409,'ATTEMPT_ALREADY_DISPATCHED'],BROKER_BUSY:[503,'BROKER_BUSY'],BROKER_STOPPING:[503,'BROKER_STOPPING'],CHECKOUT_AMBIGUOUS:[502,'CHECKOUT_AMBIGUOUS'],CHECKOUT_BLOCKED:[502,'CHECKOUT_BLOCKED'],BROKER_FAILURE:[500,'BROKER_FAILURE']};
function fail(response,code){
 const [status,bodyCode]=codeResponses[code]??codeResponses.BROKER_FAILURE;
 if(response.destroyed||response.writableEnded)return;
 response.writeHead(status,{'content-type':'application/json; charset=utf-8','cache-control':'no-store','connection':'close'});
 response.end(JSON.stringify({outcome:status===408||status===502?'ambiguous':'blocked',code:bodyCode}));
}
function exactKeys(value,keys){return value&&typeof value==='object'&&!Array.isArray(value)&&Object.keys(value).length===keys.length&&keys.every(key=>Object.hasOwn(value,key));}
function validDispatch(record,runId){
 return exactKeys(record,DISPATCH_KEYS)&&record.type==='broker_dispatched'&&record.runId===runId&&Number.isSafeInteger(record.iterationIndex)&&record.iterationIndex>=0&&Number.isSafeInteger(record.buyerIndex)&&record.buyerIndex>=0&&typeof record.orderId==='string'&&record.orderId.length<=128&&typeof record.attemptId==='string'&&record.attemptId.length<=128&&typeof record.amount==='string'&&/^(0|[1-9][0-9]{0,11})(\.[0-9]{1,2})?$/.test(record.amount)&&Number.isSafeInteger(record.at)&&record.at>0;
}
async function loadDispatches(path,runId){
 let text;try{text=await readFile(path,'utf8');}catch(error){if(error.code==='ENOENT')return new Map();throw error;}
 const records=new Map(),orders=new Set(),attempts=new Set();
 if(text&&!text.endsWith('\n'))throw Error('BROKER_DISPATCH_INVALID');
 for(const line of text.split('\n').filter(Boolean)){
  let record;try{record=JSON.parse(line);}catch{throw Error('BROKER_DISPATCH_INVALID');}
  if(!validDispatch(record,runId))throw Error('BROKER_DISPATCH_INVALID');
  const intentKey=`${record.runId}:${record.iterationIndex}:${record.buyerIndex}`;
  if(records.has(intentKey)||orders.has(record.orderId)||attempts.has(record.attemptId))throw Error('BROKER_DISPATCH_INVALID');
  records.set(intentKey,record);orders.add(record.orderId);attempts.add(record.attemptId);
 }
 return records;
}
function validateRequest(request,{runId,manifest,maxBuyers,tokenValidUntil,now}){
 if(!exactKeys(request,REQUEST_KEYS)||request.runId!==runId||typeof request.runId!=='string'||!Number.isSafeInteger(request.iterationIndex)||request.iterationIndex<0||!Number.isSafeInteger(request.buyerIndex)||request.buyerIndex<0||request.buyerIndex>=maxBuyers||typeof request.orderId!=='string'||!request.orderId||request.orderId.length>128||typeof request.attemptId!=='string'||!request.attemptId||request.attemptId.length>128||typeof request.amount!=='string'||!/^(0|[1-9][0-9]{0,11})(\.[0-9]{1,2})?$/.test(request.amount)||typeof request.paymentUrl!=='string'||Buffer.byteLength(request.paymentUrl)>MAX_URL||!Number.isSafeInteger(request.journeyStartedAt)||!Number.isSafeInteger(request.deadline)||request.journeyStartedAt>now||request.deadline>request.journeyStartedAt+60_000)return 'REQUEST_INVALID';
 if(request.deadline<=now)return 'REQUEST_EXPIRED';
 if(request.deadline>tokenValidUntil)return 'REQUEST_INVALID';
 const intent=manifest.find(item=>item?.iterationIndex===request.iterationIndex);
 if(!intent||intent.runId!==runId||intent.workloadVersion!=='full-flow-browser-v1'||intent.buyerIndex!=null&&intent.buyerIndex!==request.buyerIndex)return 'REQUEST_INVALID';
 return null;
}
function authorized(request,expectedToken){
 const header=request.headers.authorization;
 if(typeof header!=='string'||!header.startsWith('Bearer '))return false;
 const candidate=Buffer.from(header.slice(7));
 return candidate.length===expectedToken.length&&timingSafeEqual(candidate,expectedToken);
}
function dispatchKey(request){return `${request.runId}:${request.iterationIndex}:${request.buyerIndex}`;}

export async function startProviderBroker(options){
 const {runId,browserVUs,maxBuyers,apiVUs=0,manifest,dispatchPath,browserRoot,checkout,providerInput={},uiContract={},policy,offline=false,fixtureHandler,now=Date.now,appendDispatch=appendJournal}=options??{};
 if(typeof runId!=='string'||!runId||!Number.isSafeInteger(maxBuyers)||maxBuyers<1||!Number.isSafeInteger(browserVUs)||browserVUs<1||!Number.isSafeInteger(apiVUs)||apiVUs<0||apiVUs>1000||!Array.isArray(manifest)||!manifest.length||typeof dispatchPath!=='string'||typeof browserRoot!=='string'||typeof checkout!=='function'||typeof policy!=='object')throw Error('BROKER_CONFIG_INVALID');
 const token=Buffer.from(randomBytes(32).toString('base64url')),tokenValidUntil=Number.isSafeInteger(options.tokenValidUntil)?options.tokenValidUntil:Number.MAX_SAFE_INTEGER;
 const history=await loadDispatches(dispatchPath,runId),orders=new Set([...history.values()].map(r=>r.orderId)),attempts=new Set([...history.values()].map(r=>r.attemptId));
 const activeBuyers=new Set(),active=new Map();let stopping=false,closed=false;
 const server=createServer((request,response)=>{
  const remote=request.socket.remoteAddress;
  if(remote!=='127.0.0.1'&&remote!=='::ffff:127.0.0.1'){fail(response,'REQUEST_INVALID');request.resume();return;}
  if(request.url!==ENDPOINT){
   if(request.url.startsWith('/internal/')){fail(response,'NOT_FOUND');request.resume();return;}
   if(offline&&typeof fixtureHandler==='function')return fixtureHandler(request,response);
   fail(response,'NOT_FOUND');request.resume();return;
  }
  if(request.method!=='POST'){fail(response,'METHOD_NOT_ALLOWED');request.resume();return;}
  if(request.headers.host!=='127.0.0.1:18090'||Object.hasOwn(request.headers,'origin')||Object.hasOwn(request.headers,'upgrade')||request.headers.expect){fail(response,'REQUEST_INVALID');request.resume();return;}
  if(!authorized(request,token)){fail(response,'AUTH_REQUIRED');request.resume();return;}
  let size=0,text='',tooLarge=false,settled=false;
  const finish=()=>{if(settled)return;settled=true;clearTimeout(bodyTimer);request.removeListener('data',onData);request.removeListener('end',onEnd);request.removeListener('aborted',onAbort);};
  const onAbort=()=>{finish();};
  const onData=chunk=>{size+=chunk.length;if(size>MAX_BODY){tooLarge=true;finish();fail(response,'BODY_TOO_LARGE');request.resume();return;}text+=chunk.toString('utf8');};
  const onEnd=async()=>{
   if(settled)return;finish();
   let requestData;try{requestData=JSON.parse(text);}catch{fail(response,'REQUEST_INVALID');return;}
   const invalid=validateRequest(requestData,{runId,manifest,maxBuyers,tokenValidUntil,now:now()});if(invalid){fail(response,invalid);return;}
   if(stopping){fail(response,'BROKER_STOPPING');return;}
   const key=dispatchKey(requestData),buyer=`${runId}:${requestData.buyerIndex}`;
   if(history.has(key)){fail(response,'DUPLICATE_INTENT');return;}
   if(activeBuyers.has(buyer)){fail(response,'BUYER_BUSY');return;}
   if(orders.has(requestData.orderId)){fail(response,'ORDER_ALREADY_DISPATCHED');return;}
   if(attempts.has(requestData.attemptId)){fail(response,'ATTEMPT_ALREADY_DISPATCHED');return;}
   if(active.size>=browserVUs){fail(response,'BROKER_BUSY');return;}
   const controller=new AbortController(),profileDirectory=join(browserRoot,`journey-${requestData.iterationIndex}-${requestData.buyerIndex}`);
   const record={type:'broker_dispatched',runId,iterationIndex:requestData.iterationIndex,buyerIndex:requestData.buyerIndex,orderId:requestData.orderId,attemptId:requestData.attemptId,amount:requestData.amount,at:now()};
   active.set(key,{controller,response});activeBuyers.add(buyer);
   response.on('close',()=>{if(!response.writableEnded)controller.abort();});
   try{
    await appendDispatch(dispatchPath,record);
    history.set(key,record);orders.add(record.orderId);attempts.add(record.attemptId);
   }catch{active.delete(key);activeBuyers.delete(buyer);fail(response,'BROKER_FAILURE');return;}
   const remaining=requestData.deadline-now();if(remaining<=0){controller.abort();active.delete(key);activeBuyers.delete(buyer);fail(response,'REQUEST_EXPIRED');return;}
   let timer;
   try{
    const result=await Promise.race([
     checkout({request:requestData,providerInput,uiContract,policy,profileDirectory,signal:controller.signal,now}),
     new Promise((_,reject)=>{timer=setTimeout(()=>{controller.abort();reject(Error('deadline'));},remaining);timer.unref?.();})
    ]);
    if(controller.signal.aborted||response.destroyed||!result||!['success','blocked','ambiguous'].includes(result.outcome))return;
    const safe={outcome:result.outcome,...(typeof result.code==='string'&&/^[A-Z0-9_]{1,64}$/.test(result.code)?{code:result.code}:{}),...(Number.isSafeInteger(result.uiStartedAt)?{uiStartedAt:result.uiStartedAt}:{}),...(Number.isSafeInteger(result.uiEndedAt)?{uiEndedAt:result.uiEndedAt}:{})};
    if(!response.writableEnded){response.writeHead(200,{'content-type':'application/json; charset=utf-8','cache-control':'no-store','connection':'close'});response.end(JSON.stringify(safe));}
   }catch{if(!response.destroyed)fail(response,'CHECKOUT_AMBIGUOUS');}
   finally{clearTimeout(timer);active.delete(key);activeBuyers.delete(buyer);}
  };
  const bodyTimer=setTimeout(()=>{finish();fail(response,'REQUEST_INVALID');request.destroy();},REQUEST_TIMEOUT);bodyTimer.unref?.();
  request.on('data',onData);request.on('end',onEnd);request.on('aborted',onAbort);
 });
 server.on('connect',(_request,socket)=>socket.destroy());
 server.on('upgrade',(_request,socket)=>socket.destroy());
 const maxConnections=browserVUs+apiVUs+4;
 server.maxConnections=maxConnections;server.headersTimeout=REQUEST_TIMEOUT;server.requestTimeout=REQUEST_TIMEOUT;server.keepAliveTimeout=1000;
 await new Promise((resolve,reject)=>{server.once('error',reject);server.listen(LISTEN_PORT,LISTEN_HOST,resolve);});
 const close=async({abort=false,deadline=now()+60_000}={})=>{
  if(closed)return;stopping=true;
  if(abort)for(const entry of active.values())entry.controller.abort();
  while(active.size&&now()<deadline)await new Promise(resolve=>setTimeout(resolve,10));
  if(active.size)for(const entry of active.values())entry.controller.abort();
  server.closeAllConnections();
  if(server.listening)await new Promise(resolve=>server.close(()=>resolve()));
  closed=true;
 };
 const handle={address:`http://${LISTEN_HOST}:${LISTEN_PORT}`,close,snapshot:()=>({stopping,active:active.size,dispatched:history.size,capacity:browserVUs,maxConnections,closed})};
 Object.defineProperty(handle,'token',{value:token.toString(),enumerable:false,writable:false,configurable:false});
 return handle;
}
