import test from 'node:test';
import assert from 'node:assert/strict';
import {calibrationMatches,calibrationIdentity,calibrateGenerator} from '../calibrate.mjs';
import {mkdtemp,rm,writeFile,readFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {parseEnv} from 'node:util';
import {fixtureUiContract} from '../local-browser-fixture.mjs';
async function installedBrowser(){
 const env=parseEnv(await readFile(join(process.cwd(),'.env'),'utf8'));
 assert.ok(env.K6_BROWSER_EXECUTABLE_PATH,'root .env must configure K6_BROWSER_EXECUTABLE_PATH');
 return env.K6_BROWSER_EXECUTABLE_PATH;
}
test('real local calibration stops when host observation exceeds safety limit',{timeout:60000},async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-calibration-'));
 try{
  const config={baseUrl:'https://flashticket.sondimid.cloud',maxLevel:1,runner:'native',root:process.cwd(),paths:{fixture:dir},limits:{readVUs:2,bookingVUs:2,maxOutputMiB:20},sampleEvery:100,requestTimeoutSeconds:2,controls:['127.0.0.1:6565','127.0.0.1:6566'],observation:{networkAdapter:'fixture',cpuMax:80,memoryMax:85}};
  const proof=await calibrateGenerator(config,{sampleHost:async()=>({hostCpuPct:90,hostMemoryPct:50})});
  assert.equal(proof.verified,false);assert.equal(proof.scope,'local-generator-only');
 }finally{await rm(dir,{recursive:true,force:true});}
});
test('real local calibration writes matching evidence for a bounded two-worker run',{timeout:65000},async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-calibration-ok-'));
 try{
  const config={baseUrl:'https://flashticket.sondimid.cloud',maxLevel:1,runner:'native',root:process.cwd(),paths:{fixture:dir},limits:{readVUs:20,bookingVUs:4,maxOutputMiB:20},sampleEvery:100,requestTimeoutSeconds:2,controls:['127.0.0.1:6565','127.0.0.1:6566'],observation:{networkAdapter:'fixture',cpuMax:80,memoryMax:85}};
  const proof=await calibrateGenerator(config,{sampleHost:async()=>({hostCpuPct:10,hostMemoryPct:50})});
  assert.equal(proof.verified,true,JSON.stringify({rates:proof.rates,drops:proof.drops}));assert.equal(calibrationMatches(config,proof),true);
 }finally{await rm(dir,{recursive:true,force:true});}
});
test('browser calibration identity changes when selector contract bytes change',async()=>{
 const fixture=await mkdtemp(join(tmpdir(),'k6-contract-identity-'));
 try{
  const config={...c,workload:'full-flow-browser',paths:{fixture},browser:{vus:1,rate:1}};
  await writeFile(join(fixture,'vnpay-ui-contract.json'),'contract-one');const before=calibrationIdentity(config);
  await writeFile(join(fixture,'vnpay-ui-contract.json'),'contract-two');assert.notEqual(calibrationIdentity(config),before);
 }finally{await rm(fixture,{recursive:true,force:true});}
});
test('hold calibration cannot unlock browser; rate VU executable and UI contract bind identity',()=>{
 const browser={...c,fixtureId:'fixture',workload:'full-flow-browser',browser:{vus:1,rate:1,executablePath:'chromium'},uiContractHash:'one',journey:{deadlineSeconds:60}};
 const proof={scope:'local-generator-only',workloadVersion:'full-flow-browser-v1',verified:true,at:1000,identity:calibrationIdentity(browser),browser:{completed:3,workersStopped:true,uiContractHash:'one'},drops:0};
 assert.notEqual(calibrationIdentity(c),calibrationIdentity(browser));assert.equal(calibrationMatches(browser,proof,2000),true);
 for(const patch of [{fixtureId:'other'},{browser:{...browser.browser,vus:2}},{browser:{...browser.browser,rate:2}},{browser:{...browser.browser,executablePath:'other'}},{uiContractHash:'two'}])assert.equal(calibrationMatches({...browser,...patch},proof,2000),false);
 for(const patch of [{workloadVersion:'booking-hold-v1'},{browser:null},{browser:{completed:0,workersStopped:true}},{browser:{completed:3,workersStopped:false}},{drops:1},{at:3000}])assert.equal(calibrationMatches(browser,{...proof,...patch},2000),false);
});
test('browser local calibration executes real provider UI and API evidence without granting production proof',{timeout:90000},async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-browser-calibration-'));
 try{
  await writeFile(join(dir,'vnpay-ui-contract.json'),JSON.stringify(fixtureUiContract));
  const config={baseUrl:'https://flashticket.sondimid.cloud',fixtureId:'local',workload:'full-flow-browser',maxLevel:1,runner:'native',root:process.cwd(),paths:{fixture:dir},browser:{enabled:true,vus:2,rate:1,executablePath:await installedBrowser()},journey:{deadlineSeconds:60,pollIntervalSeconds:2,maxPollAttempts:30,drainSeconds:60},limits:{readVUs:20,bookingVUs:2,maxOutputMiB:30},sampleEvery:100,requestTimeoutSeconds:2,controls:['127.0.0.1:6565','127.0.0.1:6566'],observation:{networkAdapter:'fixture',cpuMax:80,memoryMax:85}};
  const proof=await calibrateGenerator(config,{sampleHost:async()=>({hostCpuPct:10,hostMemoryPct:30})});
  assert.equal(proof.workloadVersion,'full-flow-browser-v1');assert.equal(proof.scope,'local-generator-only');
  assert.ok(proof.browser.completed>=3,JSON.stringify({browser:proof.browser,rates:proof.rates,drops:proof.drops,reason:proof.reason}));assert.equal(proof.browser.workersStopped,true);assert.equal(proof.browser.providerSubmissions,proof.browser.completed);
  const metBudget=proof.drops===0&&proof.rates.read.startsPerSecond>=99&&proof.rates.booking.startsPerSecond>=.99;
  assert.equal(proof.verified,metBudget,JSON.stringify({rates:proof.rates,reason:proof.reason,drops:proof.drops}));
  assert.equal(calibrationMatches(config,proof),metBudget);assert.equal(proof.providerVerified,undefined);
  assert.equal(proof.bookingVUs,config.browser.vus);
 }finally{await rm(dir,{recursive:true,force:true});}
});
const c={baseUrl:'https://flashticket.sondimid.cloud',maxLevel:1,limits:{readVUs:2,bookingVUs:2},sampleEvery:100,requestTimeoutSeconds:10};
test('calibration proof identity separates hold-only and full-flow workload versions',()=>{
 const fullFlow={...c,workload:'full-flow',journey:{deadlineSeconds:60,pollIntervalSeconds:2,maxPollAttempts:30,drainSeconds:60}};
 const proof={scope:'local-generator-only',verified:true,workloadVersion:'full-flow-v1',journey:{deadlineSeconds:60,pollIntervalSeconds:2,maxPollAttempts:30,drainSeconds:60},at:1000,identity:calibrationIdentity(fullFlow)};
 assert.equal(calibrationMatches(fullFlow,proof,2000),false);
 assert.equal(calibrationMatches(fullFlow,{...proof,workloadVersion:'booking-hold-v1'},2000),false);
 assert.equal(calibrationMatches(c,proof,2000),false);
});
test('full-flow calibration remains blocked while checkout protocol is unverified',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'k6-calibration-full-flow-'));
 try{
  const fullFlow={...c,workload:'full-flow',runner:'compose',journey:{deadlineSeconds:60,pollIntervalSeconds:2,maxPollAttempts:30,drainSeconds:60},paths:{fixture:dir},observation:{networkAdapter:'fixture'}};
  await assert.rejects(calibrateGenerator(fullFlow),/CHECKOUT_PROTOCOL_UNVERIFIED/);
 }finally{await rm(dir,{recursive:true,force:true});}
});
test('calibration proof is local only, config bound and expires',()=>{
 const proof={scope:'local-generator-only',workloadVersion:'booking-hold-v1',verified:true,at:1000,identity:calibrationIdentity(c)};
 assert.equal(calibrationMatches(c,proof,2000),true);
 assert.equal(calibrationMatches({...c,maxLevel:2},proof,2000),false);
 assert.equal(calibrationMatches(c,{...proof,at:3000},2000),false);
 assert.equal(calibrationMatches(c,proof,1000+86400001),false);
 assert.equal(calibrationMatches(c,{...proof,verified:false},2000),false);
 assert.equal(calibrationMatches(c,{...proof,scope:'production'},2000),false);
});
