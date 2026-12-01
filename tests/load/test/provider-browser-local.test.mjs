import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {mkdtemp,rm,readFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
import {parseEnv} from 'node:util';
import {chromium} from 'playwright-core';
import {runProviderCheckout} from '../provider-browser.mjs';
import {privateDirectory} from '../state.mjs';
import {browserProcessesStopped} from '../browser-process.mjs';
import {providerContainmentFixture,containmentContract} from './fixtures/provider-containment.mjs';

test('real provider context contains popup, redirect, worker, WS and same-origin broker traffic',{timeout:120000},async()=>{
 const env=parseEnv(await readFile(resolve(import.meta.dirname,'../../../.env'),'utf8'));
 assert.ok(env.K6_BROWSER_EXECUTABLE_PATH,'K6_BROWSER_EXECUTABLE_PATH required in root .env');
 const root=await mkdtemp(join(tmpdir(),'browser-runtime-provider-'));
 const fixture=providerContainmentFixture(),server=createServer(fixture.handler);
 let upgradeHits=0;
 server.on('upgrade',(_req,socket)=>{upgradeHits++;socket.destroy();});
 try{
  await privateDirectory(root);
  await new Promise((yes,no)=>{server.once('error',no);server.listen(18090,'127.0.0.1',yes);});
  // Positive control: cùng Chrome phải thật sự tới được denied-origin sink khi không có route.
  const control=await chromium.launchPersistentContext(join(root,'control'),{executablePath:env.K6_BROWSER_EXECUTABLE_PATH,headless:true,serviceWorkers:'block'});
  try{await control.pages()[0].goto('http://localhost:18090/control');}finally{await control.close();}
  assert.ok(fixture.received.some(r=>r.host==='localhost:18090'&&r.path==='/control'));
  for(const kind of ['happy','popup','formPopup','formFrame','redirect302','redirect303','redirect307','redirect308','fetch','xhr','beacon','image','dedicated','service','websocket','internal','missing']){
   const before=fixture.received.length;
   const result=await runProviderCheckout({
    request:{paymentUrl:`http://127.0.0.1:18090/provider?case=${kind}`,deadline:Date.now()+(kind==='missing'?6000:6000)},
    providerInput:{cardNumber:'SYNTHETIC_CARD',cardholder:'LOCAL_FIXTURE',issueDate:'01/26'},
    uiContract:containmentContract,policy:{mode:'offline',fixtureOrigin:'http://127.0.0.1:18090'},
    profileDirectory:await privateDirectory(join(root,kind)),executablePath:env.K6_BROWSER_EXECUTABLE_PATH
   });
   const requests=fixture.received.slice(before);
   assert.ok(requests.some(r=>r.path==='/provider'),`${kind}: browser never reached positive control`);
   assert.equal(requests.find(r=>r.path==='/provider').cookie,'',`${kind}: reused private session`);
   if(kind==='happy'||kind==='service')assert.equal(result.outcome,'success',`${kind}: ${result.code}`);
   else if(kind==='missing')assert.equal(result.outcome,'ambiguous');
   else assert.equal(result.outcome,'blocked',`${kind}: denied request must fail journey`);
   assert.ok(requests.some(r=>r.path==='/confirmation'&&r.case===kind),`${kind}: attack script never completed`);
   assert.equal(requests.some(r=>r.path==='/leak'||r.path==='/internal/provider-checkout'||r.path==='/worker.js'),false,`${kind}: forbidden network reached sink`);
   assert.equal(JSON.stringify(result).includes('SYNTHETIC_CARD'),false);
  }
  assert.equal(upgradeHits,0,'browser made upstream WebSocket handshake');
  assert.equal(await browserProcessesStopped(root),true,'owned Chromium remains after context close');
 }finally{
  server.closeAllConnections();if(server.listening)await new Promise(yes=>server.close(yes));
  if(await browserProcessesStopped(root))await rm(root,{recursive:true,force:true});
 }
});
