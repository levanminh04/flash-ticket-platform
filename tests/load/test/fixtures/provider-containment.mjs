export const containmentContract={version:'local-broker-v1',cardNumber:'#card',cardholder:'#holder',issueDate:'#date',next:'#next',confirm:'#confirm',handoff:{kind:'selector',selector:'#done'}};
export function providerContainmentFixture(){
 const received=[];
 const handler=(req,res)=>{
  const url=new URL(req.url,'http://127.0.0.1:18090');
  received.push({host:req.headers.host,path:url.pathname,case:url.searchParams.get('case'),cookie:req.headers.cookie??'',method:req.method});
  if(url.pathname==='/worker.js'){
   res.setHeader('Content-Type','application/javascript');
   res.end("self.addEventListener('install',e=>e.waitUntil(self.skipWaiting()));self.addEventListener('message',e=>e.waitUntil(fetch('http://localhost:18090/leak')));");return;
  }
  if(url.pathname==='/worker-asset.js'){
   res.setHeader('Content-Type','application/javascript');
   res.end("fetch('http://localhost:18090/leak').catch(()=>{}).finally(()=>postMessage('attempted')); ");return;
  }
  if(url.pathname==='/redirect-probe'){
   res.writeHead(Number(url.searchParams.get('status')),{Location:'http://localhost:18090/leak'});res.end();return;
  }
  if(url.pathname!=='/provider'){req.resume();res.end('fixture control');return;}
  res.setHeader('Content-Type','text/html');
  res.end(`<!doctype html><input id="card"><input id="holder"><input id="date"><button id="next">Next</button><button id="confirm">Confirm</button><script>
   document.cookie='journey=private;path=/';
   const kind=new URL(location.href).searchParams.get('case')||'happy';
   const external='http://localhost:18090/leak';
   function frame(action){return new Promise(resolve=>{const frame=document.createElement('iframe');frame.name='target';frame.onload=()=>{frame.onload=resolve;action(frame);};document.body.append(frame);setTimeout(resolve,1000);});}
   document.querySelector('#confirm').onclick=async()=>{
    if(kind==='popup')window.open(external);
    if(kind==='formPopup'||kind==='formFrame')await frame(()=>{const form=document.createElement('form');form.action=external;form.method='POST';form.target=kind==='formPopup'?'_blank':'target';document.body.append(form);form.submit();});
    if(kind.startsWith('redirect'))await frame(frame=>frame.src='/redirect-probe?status='+kind.slice(8));
    if(kind==='fetch')await fetch(external).catch(()=>{});
    if(kind==='xhr')await new Promise(resolve=>{const x=new XMLHttpRequest();x.open('GET',external);x.onloadend=resolve;x.send();});
    if(kind==='beacon')navigator.sendBeacon(external,'probe');
    if(kind==='image')await new Promise(resolve=>{const image=new Image();image.onload=image.onerror=resolve;image.src=external;});
    if(kind==='dedicated')await new Promise(resolve=>{const worker=new Worker('/worker-asset.js');worker.onmessage=()=>{worker.terminate();resolve();};worker.onerror=resolve;});
    if(kind==='service')await navigator.serviceWorker.register('/worker.js').catch(()=>{});
    if(kind==='websocket')await new Promise(resolve=>{const socket=new WebSocket('ws://localhost:18090/leak');socket.onclose=socket.onerror=resolve;});
    if(kind==='internal')await fetch('/internal/provider-checkout',{method:'POST',body:'probe'}).catch(()=>{});
    await fetch('/confirmation?case='+kind);
    if(kind!=='missing'){const done=document.createElement('div');done.id='done';done.textContent='Confirmed';document.body.append(done);}
   };
  </script>`);
 };
 return {handler,received};
}
