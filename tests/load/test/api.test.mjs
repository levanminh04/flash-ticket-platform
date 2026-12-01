import test from 'node:test';
import assert from 'node:assert/strict';
import { requestApi } from '../api.mjs';
const c={baseUrl:'https://app.example.test',issuer:'https://auth.example.test/realms/test',requestTimeoutSeconds:10};
test('API transport never follows a redirect with bearer credentials',async()=>{
 let calls=0;
 await assert.rejects(requestApi(c,{origin:'app',method:'POST',path:'/api/v1/orders',token:'secret',body:{}},async()=>{calls++;return new Response(null,{status:302,headers:{location:'https://foreign.invalid'}});}),/API_REDIRECT/);
 assert.equal(calls,1);
});
test('API denies traversal and internal paths before fetch',async()=>{
 for(const path of ['/internal/v1/users','https://foreign.invalid/','/api/v1/../../internal']){
  await assert.rejects(requestApi(c,{origin:'app',method:'GET',path},()=>{throw Error('should not fetch');}),/API_PATH/);
 }
});
test('mutation timeout has one attempt and safe error',async()=>{
 let calls=0;
 await assert.rejects(requestApi(c,{origin:'app',method:'POST',path:'/api/v1/orders',body:{}},async()=>{calls++;throw Error('body with secret');}),/API_TRANSPORT/);
 assert.equal(calls,1);
});
