import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdtemp,rm,writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import * as configApi from '../config.mjs';

const checkoutApiPromise=import('../shared/browser-checkout.js').catch(()=>null);
const now=Date.now();
const providerOrigin='https://sandbox.vnpayment.vn';
const appOrigin='https://flashticket.sondimid.cloud';
const productionPolicy={mode:'production',providerOrigin,appOrigin,returnPath:'/api/v1/payments/vnpay/return'};
const fixtureOrigin='http://127.0.0.1:18090';
const offlinePolicy={mode:'offline',fixtureOrigin};
const contract={version:'pilot-v1',sandboxOrigin:providerOrigin,appOrigin,returnPath:'/api/v1/payments/vnpay/return',allowedOrigins:[providerOrigin],cardNumber:'input[name="card"]',cardholder:'input[name="holder"]',issueDate:'input[name="issue"]',next:'button.next',otp:'input[name="otp"]',confirm:'button.confirm'};
const providerInput={cardNumber:'SENTINEL_CARD',cardholder:'SENTINEL_HOLDER',issueDate:'SENTINEL_DATE',otp:'SENTINEL_OTP'};

function createFakeBrowser({failSelector=null,blockedUrl='http://localhost:18090/beacon'}={}){
 const order=[],actions=[],continued=[],aborted=[],events=[],contexts=[];
 const browser={newContext:async options=>{
  const context={options,closed:false,newPage:async()=>page,close:async()=>{context.closed=true;order.push('context-close');}};
  const handlers=[];
  const page={closed:false,route:async(pattern,handler)=>{handlers.push(handler);order.push('route');},goto:async(url)=>{
   order.push('goto');
   const dispatch=async(requestUrl,method='GET',resourceType='document')=>{
    const route={request:()=>({url:()=>requestUrl,method:()=>method,resourceType:()=>resourceType}),continue:async()=>{continued.push(requestUrl);},abort:async()=>{aborted.push(requestUrl);}};
    await handlers.at(-1)(route);
   };
   await dispatch(url);
   await dispatch(blockedUrl,'GET','image');
  },locator:selector=>({fill:async value=>{actions.push({type:'fill',selector,value});},click:async options=>{actions.push({type:'click',selector,options});if(selector===failSelector)throw Error('SENTINEL_RAW_PROVIDER_ERROR');}}),close:async()=>{page.closed=true;order.push('page-close');}};
  context.page=page;contexts.push(context);return context;
 }};
 return {browser,order,actions,continued,aborted,events,contexts};
}

const getBrowserApi=async()=>{
 const api=await checkoutApiPromise;
 assert.ok(api,'shared/browser-checkout.js must export the provider browser boundary');
 return api;
};

test('browser request policy allows only exact sandbox, exact backend Return, or the fixed loopback fixture',async()=>{
 const api=await getBrowserApi();
 assert.equal(api.browserRequestDecision({url:'https://sandbox.vnpayment.vn/payment?token=private',method:'GET',resourceType:'document'},productionPolicy),'allow');
 assert.equal(api.browserRequestDecision({url:`${appOrigin}/api/v1/payments/vnpay/return?vnp_ResponseCode=00`,method:'GET',resourceType:'document'},productionPolicy),'return');
 assert.equal(api.browserRequestDecision({url:`${appOrigin}/api/v1/payments/vnpay/return?vnp_ResponseCode=00`,method:'GET',resourceType:'image'},productionPolicy),'deny');
 for(const url of [
  'http://sandbox.vnpayment.vn/payment',
  'https://sandbox.vnpayment.vn.evil.invalid/payment',
  'https://sandbox.vnpayment.vn:443/payment',
  'https://sandbox.vnpayment.vn@evil.invalid/payment',
  'https://sandbox.vnpayment.vn/payment#fragment',
  'https:\\sandbox.vnpayment.vn\\payment',
  'https://sandbox.vnpayment.vn%2eevil.invalid/payment',
  `${appOrigin}/payment-result?orderId=private`,
 ])assert.equal(api.browserRequestDecision({url,method:'GET',resourceType:'document'},productionPolicy),'deny',url);
 assert.equal(api.browserRequestDecision({url:`${fixtureOrigin}/provider`,method:'GET',resourceType:'document'},offlinePolicy),'allow');
 assert.equal(api.browserRequestDecision({url:'http://localhost:18090/provider',method:'GET',resourceType:'document'},offlinePolicy),'deny');
 assert.equal(api.browserRequestDecision({url:'https://sandbox.vnpayment.vn/payment',method:'GET',resourceType:'document'}, {mode:'offline'}),'deny');
});

test('checkout registers request gate before navigation, fills only provider fields, and closes its isolated context',async()=>{
 const api=await getBrowserApi(),fake=createFakeBrowser();
 const result=await api.completeBrowserCheckout({browser:fake.browser,paymentUrl:`${fixtureOrigin}/provider?token=PRIVATE_SIGNED_URL`,orderId:'order-id',attemptId:'attempt-id',deadline:now+30000,providerInput,uiContract:{...contract,version:'fixture-v1'},policy:offlinePolicy,emit:(type,record)=>fake.events.push({type,record}),now:()=>now});
 assert.deepEqual(result,{outcome:'success'});
 assert.ok(fake.order.indexOf('route')<fake.order.indexOf('goto'));
 assert.ok(fake.continued.includes(`${fixtureOrigin}/provider?token=PRIVATE_SIGNED_URL`));
 assert.ok(fake.aborted.includes('http://localhost:18090/beacon'));
 assert.deepEqual(fake.actions.filter(action=>action.type==='fill').map(action=>[action.selector,action.value]),[
  ['input[name="card"]','SENTINEL_CARD'],['input[name="holder"]','SENTINEL_HOLDER'],['input[name="issue"]','SENTINEL_DATE'],['input[name="otp"]','SENTINEL_OTP'],
 ]);
 assert.equal(fake.actions.filter(action=>action.type==='click').length,2);
 assert.equal(fake.contexts.length,1);
 assert.equal(fake.contexts[0].closed,true);
 assert.equal(fake.contexts[0].page.closed,true);
 assert.doesNotMatch(JSON.stringify(fake.events),/SENTINEL_|PRIVATE_SIGNED_URL|order-id|attempt-id/);
 assert.doesNotMatch(JSON.stringify(fake.contexts[0].options),/Authorization|cookie|SENTINEL_/i);
});

test('unapproved payment URL and missing selectors are blocked before browser interaction',async()=>{
 const api=await getBrowserApi(),fake=createFakeBrowser();
 const denied=await api.completeBrowserCheckout({browser:fake.browser,paymentUrl:'https://sandbox.vnpayment.vn.evil.invalid/pay',orderId:'order',attemptId:'attempt',deadline:now+30000,providerInput,uiContract:contract,policy:productionPolicy,emit:()=>{},now:()=>now});
 assert.equal(denied.outcome,'blocked');
 assert.equal(fake.contexts.length,0);
 const missing=await api.completeBrowserCheckout({browser:fake.browser,paymentUrl:`${fixtureOrigin}/provider`,orderId:'order',attemptId:'attempt',deadline:now+30000,providerInput,uiContract:{...contract,confirm:''},policy:offlinePolicy,emit:()=>{},now:()=>now});
 assert.equal(missing.outcome,'blocked');
 assert.equal(fake.contexts.length,0);
});

test('provider action failure is sanitized, not retried, and closes the page and context',async()=>{
 const api=await getBrowserApi(),fake=createFakeBrowser({failSelector:'button.confirm'});
 const result=await api.completeBrowserCheckout({browser:fake.browser,paymentUrl:`${fixtureOrigin}/provider`,orderId:'order-id',attemptId:'attempt-id',deadline:now+30000,providerInput,uiContract:contract,policy:offlinePolicy,emit:(type,record)=>fake.events.push({type,record}),now:()=>now});
 assert.equal(result.outcome,'ambiguous');
 assert.equal(fake.actions.filter(action=>action.selector==='button.confirm').length,1);
 assert.equal(fake.contexts[0].closed,true);
 assert.equal(fake.contexts[0].page.closed,true);
 assert.doesNotMatch(JSON.stringify(result)+JSON.stringify(fake.events),/SENTINEL_RAW_PROVIDER_ERROR|PRIVATE_SIGNED_URL|SENTINEL_OTP/);
});

test('provider UI proof is hash-bound, fresh, sandbox-only and kept under the fixture root',async()=>{
 assert.equal(typeof configApi.readProviderUiContract,'function');
 const dir=await mkdtemp(join(tmpdir(),'k6-ui-proof-'));
 const contractText=JSON.stringify(contract),contractHash=createHash('sha256').update(contractText).digest('hex');
 const evidencePath=join(dir,'pilot-evidence.md');
 const proof={scope:'vnpay-sandbox-ui',at:now,contractHash,contractVersion:contract.version,sandboxOrigin:providerOrigin,appOrigin,evidencePath:'pilot-evidence.md'};
 try{
  await writeFile(join(dir,'vnpay-ui-contract.json'),contractText);
  await writeFile(join(dir,'vnpay-ui-proof.json'),JSON.stringify(proof));
  await writeFile(evidencePath,'sanitized pilot evidence');
  const result=await configApi.readProviderUiContract({baseUrl:appOrigin,paths:{fixture:dir}},{now});
  assert.equal(result.uiContract.version,contract.version);
  assert.deepEqual(result.policy,{mode:'production',providerOrigin,appOrigin,returnPath:'/api/v1/payments/vnpay/return'});
  for(const changed of [
   {...proof,at:now-86400001},
   {...proof,at:now+1},
   {...proof,contractHash:'wrong-hash'},
   {...proof,sandboxOrigin:'https://payment.vnpay.vn'},
   {...proof,evidencePath:'../outside.md'},
  ]){
   await writeFile(join(dir,'vnpay-ui-proof.json'),JSON.stringify(changed));
   await assert.rejects(configApi.readProviderUiContract({baseUrl:appOrigin,paths:{fixture:dir}},{now}),/BROWSER_UI_PROOF_INVALID/);
  }
 }finally{await rm(dir,{recursive:true,force:true});}
});
