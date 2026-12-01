import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {execFile,execFileSync} from 'node:child_process';
import {promisify} from 'node:util';
import {mkdtemp,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
const execute=promisify(execFile);

// Chỉ loopback: localhost cùng port là origin chưa được policy cho phép.
// Đây là characterization test; PASS xác nhận giới hạn k6, không chứng nhận containment.
test('pinned k6 page route does not contain first popup and service worker requests',{timeout:60000},async()=>{
 const requests=[],directory=await mkdtemp(join(tmpdir(),'k6-containment-'));
 const server=createServer((req,res)=>{
  requests.push({host:req.headers.host,path:req.url});
  res.setHeader('Content-Type','text/html');
  if(req.url==='/popup-source'){res.end('<button id="open" onclick="window.open(\'http://localhost:18090/popup-leak\')">Open</button>');return;}
  if(req.url==='/worker-source'){res.end(`<script>navigator.serviceWorker.register('/worker.js').then(()=>navigator.serviceWorker.ready).then(registration=>registration.active.postMessage('probe'));</script>`);return;}
  if(req.url==='/worker.js'){
   res.setHeader('Content-Type','application/javascript');
   res.end(`self.addEventListener('install',event=>event.waitUntil(self.skipWaiting()));self.addEventListener('activate',event=>event.waitUntil(self.clients.claim()));self.addEventListener('message',event=>event.waitUntil(fetch('http://localhost:18090/worker-leak',{mode:'no-cors'})));`);return;
  }
  res.end('loopback probe');
 });
 try{
  await new Promise((resolveListen,reject)=>{server.once('error',reject);server.listen(18090,'127.0.0.1',resolveListen);});
  const script=join(directory,'probe.js');
  await writeFile(script,`import {browser} from 'k6/browser';
export const options={scenarios:{probe:{executor:'shared-iterations',vus:1,iterations:1,options:{browser:{type:'chromium'}}}}};
export default async function(){
 const context=await browser.newContext({});
 console.log('PROBE_CONTEXT_ROUTE '+typeof context.route);
 try{
  for(const path of ['/popup-source','/worker-source']){
   const page=await context.newPage();
   try{
    await page.route(/.*/,async route=>{if(route.request().url().startsWith('http://127.0.0.1:18090/'))await route.continue();else await route.abort();});
    await page.goto('http://127.0.0.1:18090'+path);
    if(path==='/popup-source')await page.locator('#open').click();
    await page.waitForTimeout(1500);
   }finally{await page.close();}
  }
 }finally{await context.close();}
}`);
  const env=Object.fromEntries(['PATH','Path','SystemRoot','WINDIR','TEMP','TMP','USERPROFILE','LOCALAPPDATA'].filter(key=>process.env[key]).map(key=>[key,process.env[key]]));
  // Resolve k6 from the parent environment before constructing the deliberately minimal child env.
  const k6Executable=execFileSync('where.exe',['k6.exe'],{encoding:'utf8',windowsHide:true}).trim().split(/\r?\n/)[0];
  const {stdout,stderr}=await execute(k6Executable,['run','--quiet','--no-usage-report','--summary-mode=disabled',script],{cwd:resolve('tests/load'),env,windowsHide:true,timeout:45000,maxBuffer:200000});
  assert.match(stdout+stderr,/PROBE_CONTEXT_ROUTE undefined/);
  assert.ok(requests.some(request=>request.host==='localhost:18090'&&request.path==='/popup-leak'),'first popup request was not observed at loopback sink');
  assert.ok(requests.some(request=>request.host==='localhost:18090'&&request.path==='/worker-leak'),'service worker request was not observed at loopback sink');
 }finally{
  server.closeAllConnections();if(server.listening)await new Promise(resolveClose=>server.close(resolveClose));await rm(directory,{recursive:true,force:true});
 }
});
