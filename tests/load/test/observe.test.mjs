import test from 'node:test';
import assert from 'node:assert/strict';
import { evaluateObservation,baselineFingerprint } from '../observe.mjs';
const now=Date.now();const good={at:now,healthy:true,revisionHash:'same',podRestarts:{p:0},nodeStates:['Ready'],hostCpuPct:10,hostMemoryPct:20,networkBytesPerSecond:100,networkCapacityBytesPerSecond:10000};
const cfg={observation:{maxAgeSeconds:10,cpuMax:80,memoryMax:85}};
test('missing or saturated observation blocks further load',()=>{
 assert.equal(evaluateObservation(cfg,good,good,now).allowed,true);
 for(const bad of [{...good,hostCpuPct:80},{...good,hostMemoryPct:85},{...good,networkCapacityBytesPerSecond:undefined},{...good,at:now-11000},{...good,revisionHash:'drift'},{...good,podRestarts:{p:1}},{...good,healthy:false}])assert.equal(evaluateObservation(cfg,good,bad,now).allowed,false);
});
test('revision fingerprint changes with replica or image but not object key order',()=>{
 assert.equal(baselineFingerprint({b:1,a:2}),baselineFingerprint({a:2,b:1}));
 assert.notEqual(baselineFingerprint({replicas:1}),baselineFingerprint({replicas:2}));
});
