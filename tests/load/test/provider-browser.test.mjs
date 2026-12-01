import test from 'node:test';
import assert from 'node:assert/strict';
import {access,mkdtemp,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {browserRequestDecision} from '../shared/browser-checkout.js';

const policy={mode:'offline',fixtureOrigin:'http://127.0.0.1:18090'};
async function withTemporaryProfile(run,options){
 const root=await mkdtemp(join(tmpdir(),'provider-test-profile-'));
 try{return await run({...options,profileDirectory:join(root,'journey')});}
 finally{await rm(root,{recursive:true,force:true});}
}

test('provider runtime creates its private profile directory before launch',async()=>{
 const {runProviderCheckout}=await import('../provider-browser.mjs'),root=await mkdtemp(join(tmpdir(),'provider-profile-'));
 const profileDirectory=join(root,'journey'),page={goto:async()=>{},locator:()=>({fill:async()=>{},click:async()=>{},waitFor:async()=>{}})};let profileReady=false;
 const chromium={launchPersistentContext:async(directory,options)=>{assert.equal(directory,profileDirectory);await access(directory);profileReady=true;assert.equal(options.chromiumSandbox,true);return {route:async()=>{},routeWebSocket:async()=>{},pages:()=>[page],on:()=>{},close:async()=>{}};}};
 try{
  await runProviderCheckout({chromium,profileDirectory,request:{paymentUrl:'http://127.0.0.1:18090/provider',deadline:Date.now()+1000},providerInput:{cardNumber:'local',cardholder:'local',issueDate:'01/26'},uiContract:{cardNumber:'#card',cardholder:'#holder',issueDate:'#date',next:'#next',confirm:'#confirm',handoff:{kind:'selector',selector:'#done'}},policy});
  assert.equal(profileReady,true);
 }finally{await rm(root,{recursive:true,force:true});}
});

test('provider checkout requires observed handoff and closes context without repeating confirm',async()=>{
 const module=await import('../provider-browser.mjs').catch(()=>({}));
 assert.equal(typeof module.runProviderCheckout,'function');
 let confirms=0,closed=false;
 const context={
  route:async()=>{},routeWebSocket:async()=>{},on:()=>{},pages:()=>[page],
  close:async()=>{closed=true;}
 };
 const page={goto:async()=>{},locator:selector=>({
  fill:async()=>{},click:async()=>{if(selector==='#confirm')confirms++;},
  waitFor:async()=>{throw Error('synthetic missing handoff');}
 })};
 const chromium={launchPersistentContext:async(_directory,options)=>{
  assert.equal(options.serviceWorkers,'block');
  assert.equal(options.acceptDownloads,false);
  assert.equal(options.ignoreHTTPSErrors,false);
  assert.equal(options.chromiumSandbox,true);
  return context;
 }};
 const result=await withTemporaryProfile(module.runProviderCheckout,{
  request:{paymentUrl:'http://127.0.0.1:18090/provider',deadline:Date.now()+1000},
  providerInput:{cardNumber:'synthetic',cardholder:'synthetic',issueDate:'synthetic'},
  uiContract:{cardNumber:'#card',cardholder:'#holder',issueDate:'#date',next:'#next',confirm:'#confirm',handoff:{kind:'selector',selector:'#done'}},
  policy,profileDirectory:'synthetic-private-profile',chromium
 });
 assert.equal(result.outcome,'ambiguous');
 assert.equal(confirms,1);
 assert.equal(closed,true);
 assert.equal(JSON.stringify(result).includes('synthetic'),false);
});

test('expired original deadline cannot become Playwright infinite timeout after launch',async()=>{
 const {runProviderCheckout}=await import('../provider-browser.mjs');
 let clock=1,navigated=false,closed=false;
 const page={goto:async()=>{navigated=true;},locator:()=>({fill:async()=>{},click:async()=>{},waitFor:async()=>{}})};
 const chromium={launchPersistentContext:async()=>{clock=100;return {route:async()=>{},routeWebSocket:async()=>{},on:()=>{},pages:()=>[page],close:async()=>{closed=true;}};}};
 const result=await withTemporaryProfile(runProviderCheckout,{chromium,now:()=>clock,policy,request:{paymentUrl:'http://127.0.0.1:18090/provider',deadline:50},providerInput:{cardNumber:'local',cardholder:'local',issueDate:'01/26'},uiContract:{cardNumber:'#card',cardholder:'#holder',issueDate:'#date',next:'#next',confirm:'#confirm',handoff:{kind:'selector',selector:'#done'}}});
 assert.equal(result.outcome,'ambiguous');assert.equal(navigated,false);assert.equal(closed,true);
});

test('context close failure remains sanitized and cannot report success',async()=>{
 const {runProviderCheckout}=await import('../provider-browser.mjs');
 const page={goto:async()=>{},locator:()=>({fill:async()=>{},click:async()=>{},waitFor:async()=>{}})};
 const chromium={launchPersistentContext:async()=>({
  route:async()=>{},routeWebSocket:async()=>{},pages:()=>[page],on:()=>{},
  close:async()=>{throw Error('private-signed-url-sentinel');}
 })};
 const result=await withTemporaryProfile(runProviderCheckout,{chromium,
  request:{paymentUrl:'http://127.0.0.1:18090/provider',deadline:Date.now()+1000},
  providerInput:{cardNumber:'synthetic',cardholder:'synthetic',issueDate:'synthetic'},
  uiContract:{cardNumber:'#card',cardholder:'#holder',issueDate:'#date',next:'#next',confirm:'#confirm',handoff:{kind:'selector',selector:'#done'}},
  policy,profileDirectory:'synthetic-private-profile'
 });
 assert.equal(result.outcome,'ambiguous');
 assert.equal(result.code,'BROWSER_CLOSE_UNCONFIRMED');
 assert.equal(JSON.stringify(result).includes('private-signed-url-sentinel'),false);
});
test('backend Return response gates expected blocked frontend navigation',async()=>{
 const {runProviderCheckout}=await import('../provider-browser.mjs');
 for(const returnSeen of [false,true]){
  let handleRoute,handleResponse;
  const policy={mode:'production',providerOrigin:'https://sandbox.vnpayment.vn',appOrigin:'https://flashticket.sondimid.cloud',returnPath:'/api/v1/payments/vnpay/return'};
  const makeRequest=url=>({url:()=>url,method:()=> 'GET',resourceType:()=> 'document'});
  const returned=makeRequest(policy.appOrigin+policy.returnPath);
  const page={goto:async()=>{},waitForResponse:async()=>{if(!returnSeen)throw Error('no return');return {request:()=>returned,status:()=>302};},locator:selector=>({
   fill:async()=>{},click:async()=>{
    if(selector!=='#confirm')return;
    if(returnSeen)handleResponse?.({request:()=>returned,status:()=>302});
    await handleRoute({request:()=>makeRequest(policy.appOrigin+'/payment-result'),abort:async()=>{},continue:async()=>{throw Error('frontend should never be sent');}});
   }
  })};
  const chromium={launchPersistentContext:async()=>({route:async(_match,handler)=>{handleRoute=handler;},routeWebSocket:async()=>{},pages:()=>[page],close:async()=>{},on:(event,handler)=>{if(event==='response')handleResponse=handler;}})};
  const result=await withTemporaryProfile(runProviderCheckout,{chromium,policy,request:{paymentUrl:policy.providerOrigin+'/provider',deadline:Date.now()+1000},providerInput:{cardNumber:'local',cardholder:'local',issueDate:'01/26'},uiContract:{cardNumber:'#card',cardholder:'#holder',issueDate:'#date',next:'#next',confirm:'#confirm',handoff:{kind:'backend-return'}}});
  assert.equal(result.outcome,returnSeen?'success':'blocked');
 }
});

// Nếu policy cho phép cả origin, trang provider có thể gọi broker/API cùng listener.
for(const path of ['/internal/provider-checkout','/internal/anything','/api/v1/orders','/provider/../internal/provider-checkout','/%69nternal/provider-checkout']){
 test(`offline provider policy denies privileged path ${path}`,()=>{
  assert.equal(browserRequestDecision({url:`http://127.0.0.1:18090${path}`,method:'POST',resourceType:'fetch'},policy),'deny');
 });
}
for(const path of ['/provider','/submit?order=fixture','/confirmation','/worker-source','/worker.js','/worker-asset.js','/return','/redirect-probe']){
 test(`offline provider policy permits explicit fixture ${path}`,()=>{
  assert.equal(browserRequestDecision({url:`http://127.0.0.1:18090${path}`,method:'GET',resourceType:'document'},policy),'allow');
 });
}
