import {chromium as playwrightChromium} from 'playwright-core';
import {browserRequestDecision} from './shared/browser-checkout.js';
import {privateDirectory} from './state.mjs';

export const POLICY_VERSION='provider-http-ws-v2';

// Không retry thao tác provider: lỗi sau click phải giữ ambiguous để API đối soát.
export async function runProviderCheckout({request,providerInput,uiContract,policy,profileDirectory,executablePath,signal,now=Date.now,chromium=playwrightChromium}){
 let context,uiStartedAt,denied=false,returnObserved=false,signalReturn,handoffTimer;
 const markReturn=()=>{returnObserved=true;signalReturn?.();};
 const remaining=()=>{const time=Math.floor(request.deadline-now());if(time<=0)throw Error('deadline');return time;};
 const close=async()=>{if(context)await context.close();};
 const abort=()=>{void close().catch(()=>{});};
 try{
  if(signal?.aborted||!Number.isFinite(request?.deadline)||!remaining()||
   !profileDirectory||browserRequestDecision({url:request.paymentUrl,resourceType:'document'},policy)!=='allow'||
   !['cardNumber','cardholder','issueDate','next','confirm'].every(key=>typeof uiContract?.[key]==='string'&&uiContract[key])||
   !['cardNumber','cardholder','issueDate'].every(key=>typeof providerInput?.[key]==='string'&&providerInput[key])||
   !['selector','backend-return'].includes(uiContract?.handoff?.kind))return {outcome:'blocked',code:'BROWSER_INPUT_INVALID'};
  await privateDirectory(profileDirectory);
  context=await chromium.launchPersistentContext(profileDirectory,{
   executablePath,headless:true,chromiumSandbox:true,serviceWorkers:'block',acceptDownloads:false,ignoreHTTPSErrors:false,timeout:remaining()
  });
  signal?.addEventListener('abort',abort,{once:true});
  if(signal?.aborted)throw Error('aborted');
  const expectedFrontend=incoming=>returnObserved&&policy.mode==='production'&&incoming.method()==='GET'&&incoming.resourceType()==='document'&&new URL(incoming.url()).origin===policy.appOrigin&&new URL(incoming.url()).pathname==='/payment-result';
  const isReturnResponse=response=>browserRequestDecision({url:response.request().url(),method:response.request().method(),resourceType:response.request().resourceType()},policy)==='return'&&response.status()>=200&&response.status()<400;
  context.on('response',response=>{if(isReturnResponse(response))markReturn();});
  await context.route('**/*',async route=>{
   let response;
   try{
    const incoming=route.request();
    const decision=browserRequestDecision({url:incoming.url(),method:incoming.method(),resourceType:incoming.resourceType()},policy);
    if(decision!=='allow'&&decision!=='return'){
     if(!expectedFrontend(incoming))denied=true;
     await route.abort();return;
    }
    // route.continue có thể follow redirect mà không gọi route lần nữa.
    // Fetch đúng một hop, không retry; chỉ fulfil redirect có Location đã qua policy.
    response=await route.fetch({maxRedirects:0,maxRetries:0,timeout:remaining()});
    const location=response.headers().location;
    if(response.status()>=300&&response.status()<400&&location){
     const nextUrl=new URL(location,incoming.url()).href;
     const status=response.status(),method=status===303||(status===301||status===302)&&incoming.method()==='POST'?'GET':incoming.method();
     const redirectDecision=browserRequestDecision({url:nextUrl,method,resourceType:incoming.resourceType()},policy);
     if(decision==='return'&&response.status()<400)markReturn();
     if(redirectDecision==='deny'){
      if(!expectedFrontend({url:()=>nextUrl,method:()=>method,resourceType:()=>incoming.resourceType()}))denied=true;
      await route.abort();return;
     }
    }
    await route.fulfill({response});
   }catch{denied=true;try{await route.abort();}catch{}}
   finally{try{await response?.dispose();}catch{}}
  });
  await context.routeWebSocket('**/*',socket=>{denied=true;socket.close();});
  const page=context.pages()[0]??await context.newPage();
  context.on('page',popup=>{if(popup!==page){denied=true;void popup.close().catch(()=>{});}});
  uiStartedAt=now();
  await page.goto(request.paymentUrl,{timeout:remaining()});
  for(const field of ['cardNumber','cardholder','issueDate'])await page.locator(uiContract[field]).fill(providerInput[field],{timeout:remaining()});
  await page.locator(uiContract.next).click({timeout:remaining(),noWaitAfter:true});
  if(uiContract.otp)await page.locator(uiContract.otp).fill(providerInput.otp,{timeout:remaining()});
  if(denied)throw Error('denied');
  if(uiContract.handoff.kind==='selector'&&!uiContract.handoff.selector)return {outcome:'blocked',code:'BROWSER_HANDOFF_UNSUPPORTED'};
  const returned=new Promise(resolve=>{signalReturn=resolve;});
  await page.locator(uiContract.confirm).click({timeout:remaining(),noWaitAfter:true});
  if(denied&&uiContract.handoff.kind==='backend-return')throw Error('denied');
  if(uiContract.handoff.kind==='selector')await page.locator(uiContract.handoff.selector).waitFor({state:'visible',timeout:remaining()});
  else if(!returnObserved)await Promise.race([returned,new Promise((_,reject)=>{handoffTimer=setTimeout(()=>reject(Error('handoff timeout')),remaining());})]);
  if(denied||signal?.aborted||!remaining())throw Error('incomplete');
  return {outcome:'success',uiStartedAt,uiEndedAt:now()};
 }catch{
  return {outcome:denied?'blocked':'ambiguous',code:denied?'BROWSER_REQUEST_DENIED':'BROWSER_ACTION_FAILED',...(uiStartedAt===undefined?{}:{uiStartedAt,uiEndedAt:now()})};
 }finally{
  clearTimeout(handoffTimer);
  signal?.removeEventListener('abort',abort);
  try{await close();}catch{
   // Không cho lỗi Chromium mang URL/field private thoát ra launcher.
   return {outcome:'ambiguous',code:'BROWSER_CLOSE_UNCONFIRMED',...(uiStartedAt===undefined?{}:{uiStartedAt,uiEndedAt:now()})};
  }
 }
}
