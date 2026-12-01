import { randomBytes,createHash } from 'node:crypto';
import { parse } from 'parse5';
import { CookieJar } from 'tough-cookie';

function nodes(node,predicate,result=[]) {
 if(predicate(node))result.push(node);
 for(const child of node.childNodes??[])nodes(child,predicate,result);
 return result;
}
const attrs=node=>Object.fromEntries((node.attrs??[]).map(a=>[a.name,a.value]));
function claimsOf(token,config) {
 let c;try{c=JSON.parse(Buffer.from(token.split('.')[1],'base64url').toString());}catch{throw Error('AUTH_INVALID_TOKEN');}
 if(c.iss!==config.issuer||!c.sub||!Number.isFinite(c.exp)||c.exp*1000<=Date.now())throw Error('AUTH_INVALID_TOKEN');
 return c;
}
function sessionOf(data,config) {
 const c=claimsOf(data.access_token,config);
 return {subject:c.sub,email:c.email,roles:c.realm_access?.roles??[],accessToken:data.access_token,refreshToken:data.refresh_token,expiresAt:c.exp*1000,issuer:config.issuer,clientId:config.clientId};
}
export function assertSessionWindow(session,nowMs,requiredSeconds) {
 if(!Number.isFinite(session?.expiresAt)||session.expiresAt-nowMs<requiredSeconds*1000)throw Error('TOKEN_WINDOW_TOO_SHORT');
}
async function discovery(config,fetchImpl) {
 const r=await fetchImpl(`${config.issuer}/.well-known/openid-configuration`,{redirect:'manual',signal:AbortSignal.timeout((config.authTimeoutSeconds??15)*1000)});
 if(r.status!==200)throw Error(`AUTH_DISCOVERY_${r.status}`);
 const d=await r.json(),origin=new URL(config.issuer).origin;
 if(d.issuer!==config.issuer||[d.authorization_endpoint,d.token_endpoint].some(p=>new URL(p).origin!==origin))throw Error('AUTH_ORIGIN_DENIED');
 return d;
}
export async function loginWithPkce(config,credentials,{fetchImpl=fetch}={}) {
 if(!credentials?.username||!credentials.password)throw Error('AUTH_CREDENTIALS_REQUIRED');
 const d=await discovery(config,fetchImpl),origin=new URL(config.issuer).origin;
 const verifier=randomBytes(32).toString('base64url'),state=randomBytes(24).toString('base64url');
 const url=new URL(d.authorization_endpoint);
 for(const [k,v] of Object.entries({client_id:config.clientId,redirect_uri:config.redirectUri,response_type:'code',scope:'openid email profile',state,code_challenge:createHash('sha256').update(verifier).digest('base64url'),code_challenge_method:'S256'}))url.searchParams.set(k,v);
 const jar=new CookieJar();let current=url.href,method='GET',body,submitted=false,code;
 for(let n=0;n<10;n++) {
  const u=new URL(current),redirect=new URL(config.redirectUri);
  if(u.origin===redirect.origin&&u.pathname===redirect.pathname&&u.searchParams.has('code')){
   if(u.searchParams.get('state')!==state)throw Error('AUTH_STATE_MISMATCH');code=u.searchParams.get('code');break;
  }
  if(u.origin!==origin||u.username||u.password)throw Error('AUTH_ORIGIN_DENIED');
  const cookie=await jar.getCookieString(u.href);
  let r;try{r=await fetchImpl(u.href,{method,body,redirect:'manual',signal:AbortSignal.timeout((config.authTimeoutSeconds??15)*1000),headers:{...(cookie?{Cookie:cookie}:{}),...(method==='POST'?{'Content-Type':'application/x-www-form-urlencoded'}:{})}});}catch{throw Error('AUTH_TRANSPORT');}
  for(const c of r.headers.getSetCookie())await jar.setCookie(c,u.href);
  if(r.status>=300&&r.status<400){const loc=r.headers.get('location');if(!loc)throw Error('AUTH_REDIRECT_INVALID');current=new URL(loc,u).href;method='GET';body=undefined;continue;}
  if(r.status!==200||submitted)throw Error('AUTH_FLOW_UNSUPPORTED');
  const forms=nodes(parse(await r.text()),n=>n.tagName==='form').filter(f=>{
   const inputs=nodes(f,n=>n.tagName==='input').map(attrs);return inputs.some(i=>i.name==='username')&&inputs.some(i=>i.name==='password');
  });
  if(forms.length!==1)throw Error('AUTH_FLOW_UNSUPPORTED');
  const form=attrs(forms[0]),action=new URL(form.action??'',u);
  if(action.origin!==origin||action.username||action.password)throw Error('AUTH_ORIGIN_DENIED');
  if((form.method??'get').toLowerCase()!=='post')throw Error('AUTH_FLOW_UNSUPPORTED');
  const fields=new URLSearchParams();
  for(const input of nodes(forms[0],n=>n.tagName==='input').map(attrs))if(input.name&&input.type==='hidden')fields.set(input.name,input.value??'');
  fields.set('username',credentials.username);fields.set('password',credentials.password);
  current=action.href;method='POST';body=fields.toString();submitted=true;
 }
 if(!code)throw Error('AUTH_CODE_MISSING');
 let r;try{r=await fetchImpl(d.token_endpoint,{method:'POST',redirect:'manual',signal:AbortSignal.timeout((config.authTimeoutSeconds??15)*1000),headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({grant_type:'authorization_code',client_id:config.clientId,redirect_uri:config.redirectUri,code,code_verifier:verifier}).toString()});}catch{throw Error('AUTH_TOKEN_TRANSPORT');}
 if(r.status!==200)throw Error(`AUTH_TOKEN_${r.status}`);
 return sessionOf(await r.json(),config);
}
export async function refreshSession(config,session,{fetchImpl=fetch}={}) {
 if(!session.refreshToken)throw Error('AUTH_REFRESH_REQUIRED');
 const d=await discovery(config,fetchImpl);
 const r=await fetchImpl(d.token_endpoint,{method:'POST',redirect:'manual',signal:AbortSignal.timeout((config.authTimeoutSeconds??15)*1000),headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({grant_type:'refresh_token',client_id:config.clientId,refresh_token:session.refreshToken}).toString()});
 if(r.status!==200)throw Error(`AUTH_REFRESH_${r.status}`);
 return sessionOf(await r.json(),config);
}
