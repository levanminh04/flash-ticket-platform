import test from 'node:test';
import assert from 'node:assert/strict';
import { evaluateRunGate } from '../run.mjs';
import {readFile} from 'node:fs/promises';
test('safety gate rejects incomplete telemetry and not just process exit code',()=>{
 assert.equal(evaluateRunGate({}, {drops:0}, []).allowed,false);
});
test('full-flow docs distinguish journey starts from completed transactions and safety limits',async()=>{
 const docs=await readFile(new URL('../README.md',import.meta.url),'utf8');
 for(const phrase of ['booking-hold','full-flow','journey starts/s','transactions completed/s','Return URL','ambiguous','test-email route','purchased seats','No sandbox or production campaign'])assert.ok(docs.toLowerCase().includes(phrase.toLowerCase()),`Missing documentation phrase: ${phrase}`);
});
test('env template keeps sandbox test credentials blank and adds no live merchant keys',async()=>{
 const env=await readFile(new URL('../../../.env.example',import.meta.url),'utf8');
 for(const [key,value] of [['K6_WORKLOAD_MODE','booking-hold'],['K6_VNPAY_SANDBOX_ENABLED','false'],['K6_JOURNEY_TIMEOUT_SECONDS','60'],['K6_PAYMENT_POLL_INTERVAL_SECONDS','2'],['K6_MAX_PAYMENT_POLL_ATTEMPTS','30'],['K6_FULL_FLOW_DRAIN_SECONDS','60'],['K6_TEST_EMAIL_ROUTE_CONFIRMED','false'],['K6_VNPAY_TEST_CARD_NUMBER',''],['K6_VNPAY_TEST_CARDHOLDER',''],['K6_VNPAY_TEST_ISSUE_DATE',''],['K6_VNPAY_TEST_OTP','']])assert.match(env,new RegExp(`^${key}=${value.replace(/[.*+?^${}()|[\\]\\]/g,'\\$&')}\\s*$`,'m'));
 assert.doesNotMatch(env,/K6_VNPAY_(?:LIVE|MERCHANT|HASH|SECRET)/i);
});
