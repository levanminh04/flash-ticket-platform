import test from 'node:test';
import assert from 'node:assert/strict';
import { loginWithPkce,assertSessionWindow } from '../auth.mjs';
const issuer='https://auth.example.test/realms/test';
const cfg={issuer,clientId:'frontend',redirectUri:'https://app.example.test/',authTimeoutSeconds:15};
function oidc(action='https://auth.example.test/login') {
 let state;const requests=[];
 const fetchImpl=async(input,init={})=>{
  const u=new URL(input);requests.push({url:u.href,...init});
  if(u.pathname.endsWith('openid-configuration'))return Response.json({issuer,authorization_endpoint:issuer+'/protocol/openid-connect/auth',token_endpoint:issuer+'/protocol/openid-connect/token'});
  if(u.pathname.endsWith('/auth')){state=u.searchParams.get('state');assert.equal(u.searchParams.get('code_challenge_method'),'S256');return new Response(`<form method="post" action="${action}"><input name="username"><input name="password" type="password"><input type="hidden" name="hidden" value="a&amp;b"></form>`,{headers:{'set-cookie':'session=abc; Path=/; Secure; HttpOnly'}});}
  if(u.pathname==='/login'){
   assert.match(init.headers.Cookie,/session=abc/);assert.equal(new URLSearchParams(init.body).get('hidden'),'a&b');
   return new Response(null,{status:302,headers:{location:`${cfg.redirectUri}?code=code&state=${state}`}});
  }
  if(u.pathname.endsWith('/token')){
   assert.equal(new URLSearchParams(init.body).get('grant_type'),'authorization_code');
   const claims={iss:issuer,sub:'subject',email:'test@example.invalid',exp:Math.floor(Date.now()/1000)+600,realm_access:{roles:['BUYER']}};
   return Response.json({access_token:`x.${Buffer.from(JSON.stringify(claims)).toString('base64url')}.x`,refresh_token:'refresh'});
  }
  throw Error('unexpected request');
 };
 return {fetchImpl,requests};
}
test('PKCE sends form fields and scoped cookie then exchanges code once',async()=>{
 const mock=oidc();const session=await loginWithPkce(cfg,{username:'test',password:'password'},mock);
 assert.equal(session.subject,'subject');assert.equal(session.refreshToken,'refresh');
 assert.equal(mock.requests.filter(r=>r.url.endsWith('/token')).length,1);
 assert.doesNotThrow(()=>assertSessionWindow(session,Date.now(),200));
});
test('foreign form action never receives credentials',async()=>{
 const mock=oidc('https://foreign.invalid/login');
 await assert.rejects(loginWithPkce(cfg,{username:'test',password:'password'},mock),/AUTH_ORIGIN_DENIED/);
 assert.equal(mock.requests.some(r=>r.url.startsWith('https://foreign.invalid')),false);
});
test('expired sessions block before capacity load',()=>{
 assert.throws(()=>assertSessionWindow({expiresAt:Date.now()+1000},Date.now(),200),/TOKEN_WINDOW/);
});
