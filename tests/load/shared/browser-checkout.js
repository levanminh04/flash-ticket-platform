const PROVIDER_ORIGIN='https://sandbox.vnpayment.vn';
const APP_ORIGIN='https://flashticket.sondimid.cloud';
const RETURN_PATH='/api/v1/payments/vnpay/return';
const FIXTURE_ORIGIN='http://127.0.0.1:18090';
const REQUIRED_SELECTORS=['cardNumber','cardholder','issueDate','next','confirm'];

function parseStrictUrl(value){
 if(typeof value!=='string'||!value||/[\\#\u0000- ]/.test(value))return null;
 const match=/^(https?):\/\/([^/?#\\]+)(\/[^?#\\]*)?(\?[^#]*)?$/.exec(value);
 if(!match)return null;
 const [,scheme,authority,path='/',query='']=match;
 if(authority.includes('@')||authority.includes('%')||authority.endsWith(':'))return null;
 return {origin:`${scheme}://${authority.toLowerCase()}`,path,query,scheme};
}

export function browserRequestDecision({url,method='GET',resourceType='other'},policy){
 const parsed=parseStrictUrl(url);
 if(!parsed||typeof policy!=='object'||!policy)return 'deny';
 const requestMethod=String(method).toUpperCase();
 if(policy.mode==='offline'){
  // Chung listener với broker/API không đồng nghĩa trang provider được gọi các path đó.
  const fixturePaths=['/provider','/submit','/confirmation','/worker-source','/worker.js','/worker-asset.js','/return','/redirect-probe'];
  return policy.fixtureOrigin===FIXTURE_ORIGIN&&parsed.origin===FIXTURE_ORIGIN&&fixturePaths.includes(parsed.path)?'allow':'deny';
 }
 if(policy.mode!=='production'||policy.providerOrigin!==PROVIDER_ORIGIN||policy.appOrigin!==APP_ORIGIN||policy.returnPath!==RETURN_PATH)return 'deny';
 if(parsed.origin===PROVIDER_ORIGIN)return 'allow';
 if(parsed.origin===APP_ORIGIN&&parsed.path===RETURN_PATH&&requestMethod==='GET'&&resourceType==='document')return 'return';
 return 'deny';
}

function validContract(contract,policy){
 if(!contract||typeof contract!=='object'||typeof contract.version!=='string'||!contract.version.trim())return false;
 if(!REQUIRED_SELECTORS.every(key=>typeof contract[key]==='string'&&contract[key].trim()))return false;
 if('otp' in contract&&typeof contract.otp!=='string')return false;
 if(policy.mode==='production'&&(!Array.isArray(contract.allowedOrigins)||!contract.allowedOrigins.includes(PROVIDER_ORIGIN)))return false;
 return policy.mode==='offline'?policy.fixtureOrigin===FIXTURE_ORIGIN:
  policy.mode==='production'&&policy.providerOrigin===PROVIDER_ORIGIN&&policy.appOrigin===APP_ORIGIN&&policy.returnPath===RETURN_PATH&&contract.sandboxOrigin===PROVIDER_ORIGIN;
}

function remaining(deadline,now){
 const milliseconds=Math.floor(deadline-now());
 return milliseconds>0?milliseconds:0;
}

export async function completeBrowserCheckout({browser,paymentUrl,deadline,providerInput,uiContract,policy,emit=()=>{},now=Date.now}){
 const denied={outcome:'blocked'};
 const parsedPaymentUrl=parseStrictUrl(paymentUrl);
 if(!browser||!parsedPaymentUrl||browserRequestDecision({url:paymentUrl,method:'GET',resourceType:'document'},policy)!=='allow'||!validContract(uiContract,policy))return denied;
 if(!providerInput||!['cardNumber','cardholder','issueDate'].every(key=>typeof providerInput[key]==='string'&&providerInput[key].length>0))return denied;
 if(uiContract.otp&&(!providerInput.otp||typeof providerInput.otp!=='string'))return denied;
 if(!Number.isFinite(deadline)||remaining(deadline,now)===0)return denied;

 let context=null,page=null,criticalRequestDenied=false;
 const timeout=()=>remaining(deadline,now);
 try{
  context=await browser.newContext({});
  page=await context.newPage();
  await page.route(/.*/,async route=>{
   let requestUrl='',method='GET',resourceType='other';
   try{const request=route.request();requestUrl=request.url();method=request.method();resourceType=request.resourceType();}catch{}
   const decision=browserRequestDecision({url:requestUrl,method,resourceType},policy);
   if(decision==='allow'||decision==='return'){
    try{await route.continue();}catch{}
    return;
   }
   if(resourceType==='document'||['xhr','fetch','websocket','eventsource'].includes(resourceType)||String(method).toUpperCase()!=='GET')criticalRequestDenied=true;
   try{await route.abort();}catch{}
  });
  if(!timeout())return denied;
  const uiStartedAt=now();
  emit('browser_ui_started',{startedAt:uiStartedAt});
  await page.goto(paymentUrl,{timeout:timeout()});
  if(criticalRequestDenied)return {outcome:'blocked'};
  for(const field of ['cardNumber','cardholder','issueDate']){
   if(!timeout())return {outcome:'ambiguous',code:'BROWSER_DEADLINE_EXCEEDED'};
   await page.locator(uiContract[field]).fill(providerInput[field],{timeout:timeout()});
  }
  if(!timeout())return {outcome:'ambiguous',code:'BROWSER_DEADLINE_EXCEEDED'};
  await page.locator(uiContract.next).click({timeout:timeout(),noWaitAfter:true});
  if(criticalRequestDenied)return {outcome:'blocked'};
  if(uiContract.otp&&providerInput.otp){
   if(!timeout())return {outcome:'ambiguous',code:'BROWSER_DEADLINE_EXCEEDED'};
   // Một số trang chỉ hiện OTP sau khi bấm tiếp tục.
   await page.locator(uiContract.otp).fill(providerInput.otp,{timeout:timeout()});
  }
  if(!timeout())return {outcome:'ambiguous',code:'BROWSER_DEADLINE_EXCEEDED'};
  await page.locator(uiContract.confirm).click({timeout:timeout(),noWaitAfter:true});
  if(criticalRequestDenied)return {outcome:'blocked'};
  emit('browser_ui_finished',{startedAt:uiStartedAt,endedAt:now(),outcome:'submitted'});
  return {outcome:'success'};
 }catch{
  return {outcome:criticalRequestDenied?'blocked':'ambiguous',code:criticalRequestDenied?'BROWSER_REQUEST_DENIED':'BROWSER_ACTION_FAILED'};
 }finally{
  try{if(page)await page.close();}catch{}
  try{if(context)await context.close();}catch{}
 }
}
