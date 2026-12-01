import test from 'node:test';
import assert from 'node:assert/strict';
import { createAccumulator,consumeMetricLine,consumeLifecycleLine } from '../run.mjs';
import {readFile} from 'node:fs/promises';
test('stream adds counter increments rather than treating them as totals',()=>{
 const a=createAccumulator();for(let i=0;i<2;i++)consumeMetricLine('read',JSON.stringify({type:'Point',metric:'read_started',data:{time:'2030-01-01T00:00:00Z',value:1,tags:{phase:'steady',endpoint:'list'}}}),a);
 assert.equal([...a.buckets.values()][0].started,2);
 assert.throws(()=>consumeMetricLine('read','broken JSON',a),/METRIC_STREAM/);
});
test('full-flow lifecycle stages are journaled with workload identity',async()=>{
 const a=createAccumulator(),records=[];
 await consumeLifecycleLine(JSON.stringify({msg:'K6_LIFECYCLE '+JSON.stringify({type:'payment_attempt_started',runId:'run-ff',workloadVersion:'full-flow-v1',iterationIndex:0,buyerIndex:0,startedAt:100})}),async r=>records.push(r),a);
 assert.equal(records[0].type,'payment_attempt_started');
 assert.equal(records[0].workloadVersion,'full-flow-v1');
 assert.equal(a.lifecycle.length,1);
});
test('full-flow worker lifecycle records carry the manifest workload version',async()=>{
 const source=await readFile(new URL('../booking.js',import.meta.url),'utf8');
 assert.match(source,/workloadVersion:\s*intent\.workloadVersion/);
});
test('late order lifecycle retains start and completion independently',async()=>{
 const a=createAccumulator(),records=[];
 await consumeLifecycleLine(JSON.stringify({msg:'K6_LIFECYCLE '+JSON.stringify({type:'outcome',runId:'run',startedAt:80000,endedAt:145000,orderId:'id',outcome:'success'})}),async r=>records.push(r),a);
 assert.equal(records[0].endedAt,145000);assert.equal(a.lifecycle.length,1);
});
test('browser UI and API milestones do not inflate browser journey starts',()=>{
 const a=createAccumulator(),time='2030-01-01T00:00:00Z';
 const point=(metric,value,endpoint,lane)=>JSON.stringify({type:'Point',metric,data:{time,value,tags:{phase:'steady',endpoint,lane,scenario:'browser'}}});
 consumeMetricLine('booking',point('browser_journey_started',1,'journey','browser'),a);
 consumeMetricLine('booking',point('browser_ui_started',1,'provider-ui','browser'),a);
 consumeMetricLine('booking',point('booking_started',1,'booking','api'),a);
 const buckets=[...a.buckets.values()];
 assert.equal(buckets.find(bucket=>bucket.lane==='browser'&&bucket.endpoint==='journey').started,1);
 assert.equal(buckets.find(bucket=>bucket.lane==='browser'&&bucket.endpoint==='provider-ui').started,0);
 assert.equal(buckets.find(bucket=>bucket.lane==='browser'&&bucket.endpoint==='provider-ui').milestones.browser_ui_started,1);
 assert.equal(buckets.find(bucket=>bucket.lane==='api'&&bucket.endpoint==='booking').started,1);
});
test('browser lifecycle accepts UI milestones but strips unapproved raw fields',async()=>{
 const a=createAccumulator(),records=[];
 const record={type:'browser_ui_finished',lane:'browser',runId:'run-browser',workloadVersion:'full-flow-browser-v1',iterationIndex:0,buyerIndex:0,startedAt:100,endedAt:200,paymentUrl:'https://sandbox.vnpayment.vn/pay?token=PRIVATE_SIGNED_URL'};
 await consumeLifecycleLine(JSON.stringify({msg:'K6_LIFECYCLE '+JSON.stringify(record)}),async r=>records.push(r),a);
 assert.equal(records[0].type,'browser_ui_finished');
 assert.doesNotMatch(JSON.stringify(records)+JSON.stringify(a.lifecycle),/PRIVATE_SIGNED_URL|paymentUrl/);
});
