import test from 'node:test';
import assert from 'node:assert/strict';
import {completeBrokerCheckout} from '../shared/broker-checkout.js';

const startedAt=1000,deadline=5000;
function journey(overrides={}){
 return {config:{requestTimeoutSeconds:10},startedAt,deadline,intent:{runId:'run-local',iterationIndex:2,buyerIndex:0},orderId:'order-local',attemptId:'attempt-local',amount:'1000',paymentUrl:'http://127.0.0.1:18090/provider?signed=LOCAL_SECRET',...overrides};
}
const broker={address:'http://127.0.0.1:18090',token:'LOCAL_CAPABILITY'};

test('broker checkout makes one bounded POST with immutable transaction identity and only sanitized result',()=>{
 const calls=[];
 const checkout=completeBrokerCheckout({context:journey(),broker,now:()=>1500,request:(...args)=>{
  calls.push(args);return {status:200,body:JSON.stringify({outcome:'success',uiStartedAt:1600,uiEndedAt:2200})};
 }});
 assert.equal(calls.length,1);
 const [method,url,body,options]=calls[0];
 assert.equal(method,'POST');assert.equal(url,'http://127.0.0.1:18090/internal/provider-checkout');
 assert.deepEqual(JSON.parse(body),{runId:'run-local',iterationIndex:2,buyerIndex:0,orderId:'order-local',attemptId:'attempt-local',amount:'1000',paymentUrl:'http://127.0.0.1:18090/provider?signed=LOCAL_SECRET',journeyStartedAt:1000,deadline:5000});
 assert.deepEqual(options.headers,{Authorization:'Bearer LOCAL_CAPABILITY','Content-Type':'application/json'});
 assert.equal(options.redirects,0);assert.ok(Number.parseInt(options.timeout,10)<=3500);assert.equal(options.tags.name,'POST provider checkout');assert.equal(options.tags.lane,'ipc');
 assert.deepEqual(checkout,{outcome:'success',uiStartedAt:1600,uiEndedAt:2200});
 assert.equal(JSON.stringify(checkout).includes('LOCAL_SECRET'),false);
});

test('expired journey never sends a broker mutation',()=>{
 let calls=0;
 const result=completeBrokerCheckout({context:journey(),broker,now:()=>deadline,request:()=>{calls++;return {status:200,body:'{}'};}});
 assert.equal(calls,0);assert.deepEqual(result,{outcome:'ambiguous',code:'JOURNEY_DEADLINE_EXCEEDED'});
});

test('lost or rejected IPC is not retried and remains ambiguous after possible dispatch',()=>{
 let calls=0;
 const result=completeBrokerCheckout({context:journey(),broker,now:()=>1500,request:()=>{calls++;throw Error('LOCAL_SECRET');}});
 assert.equal(calls,1);assert.equal(result.outcome,'ambiguous');assert.equal(result.code,'BROKER_OUTCOME_UNKNOWN');
 assert.equal(JSON.stringify(result).includes('LOCAL_SECRET'),false);
});

test('malformed broker response cannot forge success or return request fields',()=>{
 const result=completeBrokerCheckout({context:journey(),broker,now:()=>1500,request:()=>({status:200,body:JSON.stringify({outcome:'success',orderId:'attacker-order',paymentUrl:'LOCAL_SECRET'})})});
 assert.deepEqual(result,{outcome:'ambiguous',code:'BROKER_RESPONSE_INVALID'});
 assert.equal(JSON.stringify(result).includes('LOCAL_SECRET'),false);
});
