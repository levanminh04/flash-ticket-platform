import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {parseEnv} from 'node:util';
test('browser docs preserve API-first boundaries and safe env defaults',async()=>{
 const readme=await readFile(new URL('../README.md',import.meta.url),'utf8');
 for(const text of ['full-flow-browser-v1','API/PKCE','POST /api/v1/orders','POST /api/v1/payments','browser chỉ VNPay','vnpay-ui-contract.json','vnpay-ui-proof.json','browserProcessesStopped','browser_journey_started','3 journeys','18090','6565','6566'])assert.ok(readme.includes(text),text);
 const env=parseEnv(await readFile(new URL('../../../.env.example',import.meta.url),'utf8'));
 assert.equal(env.K6_WORKLOAD_MODE,'booking-hold');assert.equal(env.K6_BROWSER_ENABLED,'false');
 for(const key of ['K6_BROWSER_PREALLOCATED_VUS','K6_BROWSER_JOURNEY_RATE','K6_BROWSER_EXECUTABLE_PATH','K6_VNPAY_TEST_CARD_NUMBER','K6_VNPAY_TEST_CARDHOLDER','K6_VNPAY_TEST_ISSUE_DATE','K6_VNPAY_TEST_OTP'])assert.equal(env[key],'',key);
 assert.equal(env.K6_ENABLE_PROD_LOAD,'false');assert.equal(env.K6_ENABLE_PROD_WRITES,'false');
 assert.doesNotMatch(readme,/500 completed transactions\/s guaranteed/);
});
