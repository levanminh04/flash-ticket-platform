#!/usr/bin/env bash
set -Eeuo pipefail

# Chạy từ Git Bash: ./test.sh <GET/s> <lượt mua/s> [giây giữ tải]
if (( $# < 2 || $# > 3 )); then
  echo "Usage: $0 <GET/s:0..5000> <purchases/s:0..500> [seconds:1..300]" >&2
  exit 2
fi
reads=$1
buys=$2
seconds=${3:-300}
for value in "$reads" "$buys" "$seconds"; do
  [[ $value =~ ^(0|[1-9][0-9]{0,4})$ ]] || { echo 'Parameters must be integers' >&2; exit 2; }
done
(( reads <= 5000 && buys <= 500 && seconds >= 1 && seconds <= 300 && reads + buys > 0 )) || {
  echo 'GET: 0..5000; purchases: 0..500; seconds: 1..300' >&2
  exit 2
}
command -v ssh >/dev/null
key="$HOME/.ssh/ft-workers-20261128"
[[ -f $key ]] || { echo "SSH key missing: $key" >&2; exit 1; }

# Tham số đã được giới hạn thành số trước khi đưa vào remote command.
command -v node >/dev/null
# Luôn ghi báo cáo tại repo chứa script, kể cả gọi từ thư mục khác.
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
node --input-type=module - "$reads" "$buys" "$seconds" <<'JS'
import {spawn,execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {homedir} from 'node:os';
import {createConnection, createServer} from 'node:net';
import {writeFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import {createBenchmarkReport} from './tests/load/markdown-report.mjs';
const run=promisify(execFile),[reads,buys,seconds]=process.argv.slice(2);
const report=createBenchmarkReport({reads:Number(reads),buys:Number(buys),seconds:Number(seconds),loadHost:process.env.K6_HOST||'10.90.1.67',preflightOnly:process.env.K6_PREFLIGHT_ONLY==='1',startedAt:new Date().toISOString()});
const console=report.console;
let dashboardTunnel=null;
const stopTunnel=()=>{if(dashboardTunnel){dashboardTunnel.kill();dashboardTunnel=null;}};
const finish=code=>{const link=report.finish(code);if(link)process.stdout.write(link+'\n');};
// Lỗi preflight hoặc exception vẫn có một báo cáo thay vì mất toàn bộ kết quả.
process.once('exit',code=>{stopTunnel();finish(code);});
process.once('SIGINT',()=>{console.error('Bài test bị ngắt bởi người dùng.');process.exit(130);});
try{process.exitCode=await executeTest();}
catch(error){console.error(error.stack||error.message);process.exitCode=1;}
finally{stopTunnel();finish(process.exitCode??0);}
async function executeTest(){
const common=['-o','BatchMode=yes','-o','ConnectTimeout=8','-o','IdentitiesOnly=yes'];
const loadHost=process.env.K6_HOST||'10.90.1.67';
if(!/^[a-zA-Z0-9.-]+$/.test(loadHost))throw Error('K6_HOST không hợp lệ');
const load=[...common,'-J','ft84','-i',homedir()+'/.ssh/ft-workers-20261128','ubuntu@'+loadHost];
const ssh=async(args,cmd,timeout=20000)=>(await run('ssh',[...args,cmd],{timeout,maxBuffer:67108864})).stdout;
try{
 await ssh(load,'test -x /opt/k6/test.sh');
 console.log('SSH k6 sẵn sàng: '+loadHost);
}catch(e){
 console.error('Không kết nối được máy k6 '+loadHost+'. Kiểm tra EC2 running, SSH ft84 và IP mới; có thể đặt K6_HOST=<IP>. '+(e.stderr||e.message));
 return 1;
}
if(Number(buys)>0){
 const inspectFixture=`cd /opt/k6 && node --input-type=module <<'CHECK'
import {bookingSeatBudget} from './tests/load/shared/model.js';
import {readFileSync} from 'node:fs';
import {createHash} from 'node:crypto';
const f=JSON.parse(readFileSync('private/fixture.json','utf8'));
if(f.purchaseMode!=='QUANTITY')console.log('null');
else{
 const need=bookingSeatBudget(${buys},${seconds});
 const first=f.purchases[0];
 if(f.purchases.length<need||!f.buyers.length||f.purchases.slice(0,need).some(x=>x.quantity!==1||x.eventId!==first.eventId||x.ticketTypeId!==first.ticketTypeId))
   throw Error('Fixture cần đủ lượt mua cùng loại vé QUANTITY, mỗi lượt 1 vé.');
 const ids=f.buyers.map(b=>JSON.parse(Buffer.from(b.accessToken.split('.')[1],'base64url')).sub).sort();
 if(new Set(ids).size!==ids.length||ids.some(id=>!id))throw Error('Buyer bị trùng hoặc thiếu sub');
 console.log(JSON.stringify({event:first.eventId,type:first.ticketTypeId,need,count:ids.length,hash:createHash('md5').update(ids.join(',')).digest('hex')}));
}
CHECK`;
 const info=JSON.parse(await ssh(load,inspectFixture));
 if(info){
  const {event,type,need,count,hash}=info;
  if(![event,type].every(v=>/^[a-f0-9-]{36}$/i.test(v))||!/^\w{32}$/.test(hash))throw Error('Fixture không hợp lệ');
  const query=`BEGIN READ ONLY;
  SET LOCAL statement_timeout='8s';
  SET LOCAL search_path=booking_schema;
  SELECT json_build_object('limit',s.purchase_limit,'buyers',count(*),
   'hash',md5(string_agg(buyer_subject::text,',' ORDER BY buyer_subject::text)),
   'remaining',min(least(s.purchase_limit,l.configured_limit)-l.held-l.purchased),
   'stock',(SELECT sum(configured_capacity-held-purchased) FROM tbl_ticket_type_inventory_buckets WHERE event_id='${event}' AND ticket_type_id='${type}'))
  FROM tbl_event_sales_snapshots s JOIN tbl_purchase_limits l USING(event_id)
  WHERE s.event_id='${event}' AND s.event_status='PUBLISHED' AND now() BETWEEN sale_starts_at AND sale_ends_at
  GROUP BY s.purchase_limit;
  ROLLBACK;`;
  const db=[...common,'-J','ft84','-i',homedir()+'/.ssh/ft-workers-20261128','ubuntu@10.90.1.222'];
  const raw=await ssh(db,`sudo docker exec -i -u postgres flash-ticket-postgresql-booking psql -X -qAt -v ON_ERROR_STOP=1 -d booking_db <<'SQL'
${query}
SQL`);
  if(!raw.trim())throw Error('Kiểm tra lại cửa sổ bán vé và dữ liệu hạn mức buyer.');
  const row=JSON.parse(raw),perBuyer=Math.ceil(need/count);
  if(row.hash!==hash||row.buyers!==count)throw Error('Danh sách hạn mức không khớp fixture chuyên dụng.');
  console.log('Vé khả dụng '+row.stock+'/'+need+' cần cho cả ramp. Hạn mức còn ít nhất '+row.remaining+'/'+perBuyer+' cần mỗi buyer.');
  if(!(row.stock>=need&&row.remaining>=perBuyer))throw Error('Thiếu vé hoặc hạn mức buyer. Chưa phát tải.');
 }
}
if(process.env.K6_PREFLIGHT_ONLY==='1'){
 console.log(await ssh(load,'cd /opt/k6 && K6_PREFLIGHT_ONLY=1 ./test.sh '+reads+' '+buys+' '+seconds,300000));
 console.log('PREFLIGHT_OK: chưa phát tải benchmark.');
 return 0;
}
const dashboardEnabled=process.env.K6_DASHBOARD!=='0';
const dashboardPort=process.env.K6_DASHBOARD_PORT||'5665';
if(!/^\d{1,5}$/.test(dashboardPort)||Number(dashboardPort)<1024||Number(dashboardPort)>65535)throw Error('K6_DASHBOARD_PORT phải từ1024 đến65535');
const dashboardStamp=new Date().toISOString().replaceAll(':','-')+'-'+process.pid;
const dashboardRemote='/opt/k6/results/dashboard-'+dashboardStamp+'.html';
const dashboardLocal=resolve('test-results/k6/dashboard-'+dashboardStamp+'.html');
const dashboardUrl='http://127.0.0.1:'+dashboardPort;
if(dashboardEnabled){
 // Không chiếm cổng đang được chương trình khác dùng; có thể đổi cổng local bằng env.
 await new Promise((done,reject)=>{const server=createServer();server.once('error',()=>reject(Error('Cổng dashboard '+dashboardPort+' đang bận; đặt K6_DASHBOARD_PORT khác.')));server.listen(Number(dashboardPort),'127.0.0.1',()=>server.close(done));});
 let closed=false,tunnelError='';
 dashboardTunnel=spawn('ssh',[...load.slice(0,-1),'-o','ConnectTimeout=20','-o','ExitOnForwardFailure=yes','-o','ServerAliveInterval=15','-N','-L','127.0.0.1:'+dashboardPort+':127.0.0.1:5665',load.at(-1)],{stdio:['ignore','ignore','pipe']});
 dashboardTunnel.stderr.on('data',b=>{tunnelError=(tunnelError+b).slice(-1500);});
 dashboardTunnel.on('error',e=>{closed=true;tunnelError=e.message;});dashboardTunnel.on('exit',()=>{closed=true;});
 let listening=false;
 for(let attempt=0;attempt<300;attempt++){
  if(closed)throw Error('Không mở được tunnel dashboard: '+tunnelError);
  listening=await new Promise(done=>{const socket=createConnection({host:'127.0.0.1',port:Number(dashboardPort)});socket.setTimeout(200);socket.once('connect',()=>{socket.destroy();done(true);});socket.once('error',()=>done(false));socket.once('timeout',()=>{socket.destroy();done(false);});});
  if(listening)break;
  await new Promise(done=>setTimeout(done,100));
 }
 if(!listening)throw Error('Tunnel dashboard chưa sẵn sàng; chưa phát tải.');
 report.setDashboard({url:dashboardUrl,remoteHtml:dashboardRemote,status:'Đang chờ k6 khởi chạy'});
 process.stderr.write('Dashboard k6: '+dashboardUrl+' (xuất hiện sau khi k6 bắt đầu). Đóng tab dashboard khi test hoàn tất để k6 thoát và lưu báo cáo.\n');
}
const samples=[],failures={};let ended=false,exitCode=1,businessInputPath=null,outputTail='';
// Đo delta /proc trong 1 giây, không dùng bộ đếm tích lũy làm tốc độ.
const diagnosticSamples=[],diagnosticFailures=[];
report.setResources({samples,failures,diagnosticSamples,diagnosticFailures});
const probePython=String.raw`
import time,json,os,socket,subprocess,datetime,concurrent.futures
def snapshot():
 cpu={}
 for line in open('/proc/stat'):
  a=line.split()
  if a and a[0].startswith('cpu'):cpu[a[0]]=list(map(int,a[1:9]))
 disks={}
 for line in open('/proc/diskstats'):
  a=line.split();name=a[2]
  if os.path.exists('/sys/block/'+name) and not name.startswith(('loop','ram','dm-')):disks[name]=list(map(int,a[3:]))
 return cpu,disks
def resp(sock):
 data=b''
 while not data.endswith(b'\r\n'):
  part=sock.recv(1)
  if not part:raise RuntimeError('REDIS_CONNECTION_CLOSED')
  data+=part
  if len(data)>4096:raise RuntimeError('REDIS_REPLY_TOO_LONG')
 return data
def redis_ping():
 # Password chỉ ở bộ nhớ máy broker; không trả inspect/env hoặc key ra báo cáo.
 info=json.loads(subprocess.check_output(['sudo','docker','inspect','flash-ticket-redis'],timeout=4))[0]
 env=dict(x.split('=',1) for x in info['Config'].get('Env',[]) if '=' in x)
 password=env.get('REDIS_PASSWORD')
 if not password:raise RuntimeError('REDIS_PASSWORD_ENV_MISSING')
 values=[];errors=0
 with socket.create_connection(('127.0.0.1',6379),timeout=1) as sock:
  sock.settimeout(1)
  fields=[b'AUTH',password.encode()]
  sock.sendall(b'*2\r\n'+b''.join(b'$'+str(len(v)).encode()+b'\r\n'+v+b'\r\n' for v in fields))
  if resp(sock)!=b'+OK\r\n':raise RuntimeError('REDIS_AUTH_FAILED')
  for _ in range(10):
   start=time.perf_counter()
   try:
    sock.sendall(b'*1\r\n$4\r\nPING\r\n')
    if resp(sock)!=b'+PONG\r\n':raise RuntimeError('REDIS_PING_FAILED')
    values.append((time.perf_counter()-start)*1000)
   except (OSError,RuntimeError):errors+=1;break
   time.sleep(.05)
 return {'kind':'redis-ping','scope':'broker-loopback','latenciesMs':values,'errors':errors}
def tcp_probe():
 values=[];errors=0
 for _ in range(3):
  start=time.perf_counter()
  try:
   with socket.create_connection(('10.110.1.13',6379),timeout=1):values.append((time.perf_counter()-start)*1000)
  except OSError:errors+=1
 return {'kind':'redis-tcp','scope':'worker-to-broker','latenciesMs':values,'errors':errors}
mode=MODE
with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
 job=pool.submit(redis_ping if mode=='broker' else tcp_probe) if mode!='host' else None
 measuredAt=datetime.datetime.now(datetime.timezone.utc).isoformat()
 first=snapshot();start=time.monotonic();time.sleep(1);last=snapshot();elapsed=time.monotonic()-start
 rows=[]
 for name,b in last[0].items():
  if name not in first[0]:continue
  a=first[0][name];d=[y-x for x,y in zip(a,b)];total=sum(d)
  if total>0:rows.append({'kind':'worker-cpu' if mode=='worker' else 'host-cpu','cpu':name,'cpuPct':sum(d[:3]+d[5:7])/total*100,'ioWaitPct':d[4]/total*100,'stealPct':d[7]/total*100})
 for name,b in last[1].items():
  if name not in first[1]:continue
  d=[y-x for x,y in zip(first[1][name],b)]
  if min(d[:11])<0:continue
  rows.append({'kind':'disk-io','device':name,'windowSeconds':elapsed,'readIops':d[0]/elapsed,'writeIops':d[4]/elapsed,'readMiBs':d[2]*512/1048576/elapsed,'writeMiBs':d[6]*512/1048576/elapsed,'readAwaitMs':d[3]/d[0] if d[0] else None,'writeAwaitMs':d[7]/d[4] if d[4] else None,'utilPct':d[9]/(elapsed*10),'avgQueueDepth':d[10]/(elapsed*1000)})
 try:
  if job:rows.append(job.result())
 except Exception as e:rows.append({'kind':'probe-error','error':type(e).__name__+':'+str(e)[:100]})
 for row in rows:row['measuredAt']=measuredAt
 print(json.dumps(rows))
`;
async function diagnostics(args,name,mode,at){
 try{
  const text=await ssh(args,"python3 - <<'FT_DIAGNOSTICS'\n"+probePython.replace('mode=MODE','mode='+JSON.stringify(mode))+"\nFT_DIAGNOSTICS",15000);
  for(const row of JSON.parse(text)){
   if(row.kind==='probe-error')diagnosticFailures.push({at,name,error:row.error});
   else diagnosticSamples.push({at,observedAt:new Date().toISOString(),name,...row});
  }
 }catch(e){diagnosticFailures.push({at,name,error:(e.killed?'SSH_PROBE_TIMEOUT':e.message).slice(0,180)});}
}
// Giới hạn SSH chẩn đoán để không làm quá tải cổng SSH control plane.
let activeDiagnostics=0;const diagnosticWaiters=[];
async function queuedDiagnostics(...args){
 if(activeDiagnostics>=3)await new Promise(resolve=>diagnosticWaiters.push(resolve));
 else activeDiagnostics++;
 try{await diagnostics(...args);}finally{const next=diagnosticWaiters.shift();if(next)next();else activeDiagnostics--;}
}
let workerTargets=[];
try{
 const nodes=JSON.parse(await ssh(['ft84'],'sudo k3s kubectl get nodes -o json'));
 workerTargets=nodes.items.filter(n=>!Object.keys(n.metadata.labels||{}).some(k=>/^node-role.kubernetes.io\/(control-plane|master)$/.test(k))&&n.status.conditions.some(c=>c.type==='Ready'&&c.status==='True')).map(n=>({name:n.metadata.name,ip:n.status.addresses.find(a=>a.type==='InternalIP')?.address})).filter(n=>n.ip);
}catch(e){diagnosticFailures.push({at:new Date().toISOString(),name:'worker-discovery',error:e.message.slice(0,180)});}
async function hostStats(args,name,at){
 const text=await ssh(args,'vmstat 1 2; free -m');
 const lines=text.trim().split('\n');
 const cpu=lines.filter(l=>/^\s*\d/.test(l)).at(-1)?.trim().split(/\s+/);
 const mem=lines.find(l=>l.startsWith('Mem:'))?.trim().split(/\s+/);
 if(!cpu||!mem)throw Error('HOST_METRICS_INVALID');
 const used=Number(mem[1])-Number(mem[6]);
 samples.push({at,name,kind:'host',cpuPct:Number(cpu[12])+Number(cpu[13]),ioWaitPct:Number(cpu[15]),stealPct:Number(cpu[16]),memoryMi:used,memoryPct:used/Number(mem[1])*100});
}
const mi=text=>{const m=text.trim().match(/^([\d.]+)\s*([KMGT]?i?B)/i);if(!m)return null;const u=m[2].toLowerCase();return Number(m[1])*({b:1/1048576,kb:1/1024,kib:1/1024,mb:1,mib:1,gb:1024,gib:1024,tb:1048576,tib:1048576}[u]??1);};
async function collect(){
 try{await ssh(load,"pgrep -f '^k6 run .*load-continue.js' >/dev/null");}catch{return;}
 const at=new Date().toISOString();
 const diagnosticJobs=workerTargets.map(({name,ip})=>{
  const key=ip.startsWith('10.90.')?'ree-investigation.pem':'ft-workers-20261128';
  return queuedDiagnostics([...common,'-J','ft84','-i',homedir()+'/.ssh/'+key,'ubuntu@'+ip],name,'worker',at);
 });
 diagnosticJobs.push(queuedDiagnostics([...common,'-J','ft84','-i',homedir()+'/.ssh/ft-workers-20261128','ubuntu@10.110.1.13'],'redis-rabbit-mongo','broker',at));
 const jobs=[(async()=>{const text=await ssh(['ft84'],'sudo k3s kubectl top nodes --no-headers');for(const line of text.trim().split('\n')){const [name,cpu,cpuPct,mem,memPct]=line.trim().split(/\s+/);if(!cpu||cpu.includes('unknown'))continue;samples.push({at,name,kind:'k8s-node',cpuPct:parseFloat(cpuPct),memoryMi:mi(mem+'B'),memoryPct:parseFloat(memPct)});}})()];
 jobs.push((async()=>{
  const text=await ssh(['ft84'],'sudo k3s kubectl -n flash-ticket top pods --no-headers');
  for(const line of text.trim().split('\n')){
   const [name,cpu,mem]=line.trim().split(/\s+/);
   if(!cpu||cpu.includes('unknown'))continue;
   const milli=cpu.endsWith('m')?parseFloat(cpu):parseFloat(cpu)*1000;
   samples.push({at,name,kind:'k8s-pod',cpuPct:milli/10,cpuMilli:milli,memoryMi:mi(mem+'B')});
  }
 })());
 const k6host=hostStats(load,'k6-host',at).catch(()=>{failures.k6=(failures.k6??0)+1;});
 for(const [name,ip,user] of [['postgres-primary','10.110.1.11','ubuntu'],['postgres-booking','10.90.1.222','ubuntu'],['postgres-payment','10.90.1.125','ubuntu'],['postgres-ticket','172.31.32.23','ec2-user'],['postgres-standby','10.110.1.12','ubuntu'],['redis-rabbit-mongo','10.110.1.13','ubuntu']])jobs.push((async()=>{
  const args=[...common,'-J','ft84','-i',homedir()+'/.ssh/ft-workers-20261128',user+'@'+ip];
  if(name!=='redis-rabbit-mongo')diagnosticJobs.push(queuedDiagnostics(args,name,'host',at));
  await hostStats(args,name+'-host',at);
  const text=await ssh(args,"sudo docker stats --no-stream --format '{{json .}}'");
  for(const line of text.trim().split('\n')){const d=JSON.parse(line);samples.push({at,name:name+'/'+d.Name,kind:'container',cpuPct:parseFloat(d.CPUPerc),memoryMi:mi(d.MemUsage.split('/')[0]),memoryPct:parseFloat(d.MemPerc)});}
 })());
 const results=await Promise.allSettled(jobs);results.forEach((r,i)=>{if(r.status==='rejected')failures[i]=(failures[i]??0)+1;});
 await k6host;
 await Promise.allSettled(diagnosticJobs);
}
console.log('Thu thập CPU/RAM khoảng mỗi 15 giây khi k6 phát tải; cần SSH key ft-workers-20261128 cho datastore.');
const dashboardEnv=dashboardEnabled?`K6_WEB_DASHBOARD=true K6_WEB_DASHBOARD_HOST=127.0.0.1 K6_WEB_DASHBOARD_PORT=5665 K6_WEB_DASHBOARD_PERIOD=5s K6_WEB_DASHBOARD_EXPORT=${dashboardRemote} `:'';
const child=spawn('ssh',[...load,`cd /opt/k6 && ${dashboardEnv}./test.sh ${reads} ${buys} ${seconds}`],{stdio:['inherit','pipe','pipe']});
let summaryPath;
child.stdout.on('data',chunk=>{
 report.appendStdout(chunk);
 outputTail+=chunk.toString();
 const lines=outputTail.split('\n');
 outputTail=lines.pop();
 for(const line of lines){
  if(line.startsWith('BUSINESS_INPUT='))businessInputPath=line.slice(15).trim();
  const match=line.trim().match(/^Summary: (\/opt\/k6\/results\/test-[\w-]+-summary\.json)$/);
  if(match)summaryPath=match[1];
 }
});
child.stderr.on('data',chunk=>report.appendStderr(chunk));
child.on('error',error=>{console.error('Không chạy được SSH k6: '+error.message);ended=true;});child.on('close',code=>{exitCode=code??1;ended=true;});
const wait=ms=>new Promise(r=>setTimeout(r,ms));
while(!ended){await collect();for(let i=0;i<15&&!ended;i++)await wait(1000);}
stopTunnel();
if(dashboardEnabled){
 try{
  const html=await ssh(load,'cat '+dashboardRemote,30000);
  if(!/<(?:!doctype\s+html|html)[\s>]/i.test(html))throw Error('Không nhận được HTML dashboard hợp lệ');
  writeFileSync(dashboardLocal,html,'utf8');
  report.setDashboard({url:dashboardUrl,htmlUrl:pathToFileURL(dashboardLocal).href,status:'Đã lưu HTML; dashboard live chỉ có trong lúc chạy'});
 }catch(e){console.error('Không lấy được HTML dashboard: '+e.message);report.setDashboard({url:dashboardUrl,remoteHtml:dashboardRemote,status:'Thiếu HTML; có thể k6 chưa chạy hoặc bị ngắt'});}
}

if(summaryPath){
 try{
  const raw=await ssh(load,'cat '+summaryPath);
  const summary=JSON.parse(raw);
  if(!summary.metrics?.http_reqs)throw Error('Thiếu metric http_reqs');
  report.setSummary(summary);
 }catch(e){console.error('Không đọc được summary k6: '+e.message);if(exitCode===0)exitCode=1;}
}else{console.error('Không tìm thấy đường dẫn summary k6; số liệu thiếu là N/A.');if(exitCode===0)exitCode=1;}
// Đọc timestamp nghiệp vụ sau khi đã ngừng phát tải; không giữ VU chờ vé.
async function businessReport(){
 if(!businessInputPath||!/^\/opt\/k6\/results\/test-[\w-]+-business-input\.json$/.test(businessInputPath))throw Error('Không tìm thấy artifact nghiệp vụ của lượt test.');
 const input=JSON.parse(await ssh(load,'cat '+businessInputPath));
 const records=input.records,uuid=/^[0-9a-f-]{36}$/i;
 if(records.some(r=>!uuid.test(r.orderId)))throw Error('Order ID không hợp lệ');
 if(!records.length){console.log('Không có đơn tạo payment để đối soát; thanh toán/phát vé=0 trong cohort này.');return;}
 const ids=[...new Set(records.map(r=>r.orderId))].map(id=>"'"+id+"'::uuid").join(',');
 const databases={
  booking_db:{host:'10.90.1.222',user:'ubuntu',container:'flash-ticket-postgresql-booking'},
  payment_db:{host:'10.90.1.125',user:'ubuntu',container:'flash-ticket-postgresql-payment'},
  ticket_db:{host:'172.31.32.23',user:'ec2-user',container:'flash-ticket-postgresql-ticket'}
 };
 const sql=async(db,query)=>new Promise((resolve,reject)=>{
  const target=databases[db];if(!target)return reject(Error('DB không được hỗ trợ'));
  const dbargs=[...common,'-J','ft84','-i',homedir()+'/.ssh/ft-workers-20261128',target.user+'@'+target.host];
  const proc=spawn('ssh',[...dbargs,'sudo docker exec -i -u postgres '+target.container+' psql -X -qAt -v ON_ERROR_STOP=1 -d '+db],{stdio:['pipe','pipe','pipe']});
  let out='',err='';const timer=setTimeout(()=>{proc.kill();reject(Error('DB report timeout'));},90000);
  proc.stdout.on('data',b=>out+=b);proc.stderr.on('data',b=>err+=b);
  proc.on('error',reject);proc.stdin.on('error',()=>{});
  proc.on('close',code=>{clearTimeout(timer);if(code!==0)return reject(Error('DB report failed: '+err.slice(0,500)));try{resolve(out.trim()?out.trim().split('\n').map(line=>JSON.parse(line)):[]);}catch(e){reject(e);}});
  proc.stdin.end("BEGIN READ ONLY; SET LOCAL statement_timeout='60s';\n"+query+";\nROLLBACK;\n");
 });
 console.log('\nĐối soát timestamp payment/ticket trên primary (read-only)...');
 const orders=await sql('booking_db',`SELECT row_to_json(r) FROM (SELECT id FROM booking_schema.tbl_orders WHERE id=ANY(ARRAY[${ids}])) r`);
 console.log('Đối soát Booking primary: '+orders.length+'/'+records.length+' order trong cohort.');
 const payments=await sql('payment_db',`SELECT row_to_json(r) FROM (SELECT order_id,extract(epoch FROM confirmed_at)*1000 AS confirmed_ms FROM payment_schema.tbl_payment_confirmations WHERE order_id=ANY(ARRAY[${ids}])) r`);
 const issuances=await sql('ticket_db',`SELECT row_to_json(r) FROM (SELECT i.order_id,i.state,extract(epoch FROM i.completed_at)*1000 AS completed_ms,count(t.id) AS tickets FROM ticket_schema.tbl_issuances i LEFT JOIN ticket_schema.tbl_tickets t ON t.issuance_id=i.id WHERE i.order_id=ANY(ARRAY[${ids}]) GROUP BY i.id) r`);
 const pay=new Map(payments.map(r=>[r.order_id,r])),issue=new Map(issuances.map(r=>[r.order_id,r]));
 const start=Number(records[0].steadyStart),end=start+input.steadySeconds*1000;
 if(!Number.isFinite(start)||!input.steadySeconds)throw Error('Thiếu mốc steady trong artifact');
 let paid=0,completed=0,tickets=0,paidWindow=0,completedWindow=0,ticketsWindow=0,invalidTimes=0;
 const paymentTimes=[],issuanceTimes=[],journeyTimes=[];
 const inWindow=t=>t>=start&&t<end;
 const add=(a,n)=>{if(Number.isFinite(n)&&n>=0)a.push(n);else invalidTimes++;};
 for(const r of records){const p=pay.get(r.orderId),i=issue.get(r.orderId);const done=i?.state==='COMPLETED'&&i.completed_ms!=null;
  if(p){paid++;if(inWindow(Number(p.confirmed_ms)))paidWindow++;if(r.phase==='steady')add(paymentTimes,Number(p.confirmed_ms)-r.checkoutStartedAt);}
  if(done){completed++;tickets+=Number(i.tickets);if(inWindow(Number(i.completed_ms))){completedWindow++;ticketsWindow+=Number(i.tickets);}
   if(r.phase==='steady'){add(journeyTimes,Number(i.completed_ms)-r.startedAt);if(p)add(issuanceTimes,Number(i.completed_ms)-Number(p.confirmed_ms));}
  }
 }
 const percentile=(a,p)=>{if(!a.length)return null;const sorted=[...a].sort((x,y)=>x-y),n=(sorted.length-1)*p,lo=Math.floor(n);return sorted[lo]+(sorted[Math.ceil(n)]-sorted[lo])*(n-lo);};
 const format=n=>n==null?'N/A':Number(n).toFixed(2);
 const throughput=[['Thanh toán thành công',paidWindow,paid],['Đơn phát hành vé hoàn tất',completedWindow,completed],['Số vé đã phát hành',ticketsWindow,tickets]].map(([metric,count,total])=>({metric,'trong steady':count,'thành công/s':format(count/input.steadySeconds),'toàn lượt tại snapshot':total}));
 console.log('\n=== THROUGHPUT NGHIỆP VỤ: HOÀN TẤT TRONG CỬA SỔ STEADY ===');console.table(throughput);
 const latency=[['Checkout → xác nhận thanh toán',paymentTimes],['Xác nhận thanh toán → phát vé hoàn tất',issuanceTimes],['Bắt đầu tạo đơn → phát vé hoàn tất',journeyTimes]].map(([step,a])=>({step,samples:a.length,'p95 ms':format(percentile(a,.95)),'p99 ms':format(percentile(a,.99))}));
 console.log('\n=== LATENCY NGHIỆP VỤ: CÁC LƯỢT MUA BẮT ĐẦU TRONG STEADY ===');console.table(latency);
 const backlog={paymentCreatedOrders:records.length,notConfirmedAtSnapshot:records.length-paid,notIssuedAtSnapshot:records.length-completed,invalidTimestampSamples:invalidTimes};
 console.log('Chưa xác nhận tại snapshot (có thể còn xử lý hoặc thất bại):',backlog);
 console.log('Vé đếm bằng ID trong DB, không suy từ số đơn. Latency chỉ gồm mẫu thành công có timestamp; backlog không tính vào percentile. Timestamp ứng dụng cần đồng bộ đồng hồ.');
 report.setBusiness({databaseSources:databases,bookingOrdersFound:orders.length,steadyStart:new Date(start).toISOString(),steadyEnd:new Date(end).toISOString(),throughput,latency,backlog});
}
try{await businessReport();}catch(e){console.error('Không hoàn tất đối soát nghiệp vụ: '+e.message+'; các chỉ số thiếu là N/A, không coi là 0.');if(exitCode===0)exitCode=1;}

const groups=new Map();for(const s of samples){if(!groups.has(s.name))groups.set(s.name,[]);groups.get(s.name).push(s);}
const f=n=>Number.isFinite(n)?n.toFixed(1):'N/A';
const table=[...groups].map(([name,rows])=>{const avg=k=>rows.reduce((n,r)=>n+(r[k]??0),0)/rows.length;const max=k=>Math.max(...rows.map(r=>r[k]??0));return {name,samples:rows.length,'CPU avg %':f(avg('cpuPct')),'CPU max %':f(max('cpuPct')),'IO wait avg %':rows.some(r=>r.ioWaitPct!==undefined)?f(avg('ioWaitPct')):'N/A','IO wait max %':rows.some(r=>r.ioWaitPct!==undefined)?f(max('ioWaitPct')):'N/A','RAM avg MiB':f(avg('memoryMi')),'RAM max MiB':f(max('memoryMi')),'RAM last MiB':f(rows.at(-1).memoryMi)};});
console.log('\n=== CPU / RAM TRONG BÀI TEST ===');console.table(table);
console.log('CPU host = user+system, tách I/O wait. CPU node từ metrics-server; CPU container: 100%=1 vCPU. Đỉnh là đỉnh các mẫu, không phải đỉnh tuyệt đối.');
if(!samples.length)console.log('Không lấy được mẫu trong khoảng k6 chạy.');
if(Object.keys(failures).length)console.log('Lỗi lấy mẫu theo nguồn (0=node,1=pod,2=primary cũ,3=Booking,4=Payment,5=Ticket,6=reader,7=broker):',failures);
const percentile=(values,p)=>{const a=values.filter(Number.isFinite).sort((x,y)=>x-y);return a.length?a[Math.max(0,Math.ceil(a.length*p)-1)]:null;};
const diagnosticGroups=new Map();
for(const row of diagnosticSamples){const key=[row.kind,row.name,row.device||row.cpu||row.scope].join('/');if(!diagnosticGroups.has(key))diagnosticGroups.set(key,[]);diagnosticGroups.get(key).push(row);}
const diagnosticSummary=[...diagnosticGroups].map(([source,rows])=>{
 const result={source,samples:rows.length};
 if(rows[0].latenciesMs){const v=rows.flatMap(r=>r.latenciesMs);Object.assign(result,{probes:v.length,errors:rows.reduce((n,r)=>n+r.errors,0),'latency p95 ms':percentile(v,.95),'latency p99 ms':percentile(v,.99),'latency max ms':v.length?Math.max(...v):null});}
 for(const key of ['cpuPct','ioWaitPct','stealPct','readIops','writeIops','readMiBs','writeMiBs','readAwaitMs','writeAwaitMs','utilPct','avgQueueDepth']){
  const v=rows.map(r=>r[key]).filter(Number.isFinite);if(v.length){result[key+' avg']=v.reduce((a,b)=>a+b,0)/v.length;result[key+' max']=Math.max(...v);}
 }
 return result;
});
console.log('\n=== REDIS LATENCY / DISK I/O / CPU WORKER ===');console.table(diagnosticSummary);
console.log('Redis PING = RTT tại broker qua loopback, không gồm đường mạng worker. TCP = bắt tay worker→Redis, không phải latency lệnh Redis. CPU/I/O lấy cửa sổ 1 giây mỗi vòng (~15s + thời gian thu thập); await là ms/I/O, util không đồng nghĩa % giới hạn EBS. p95/p99 chỉ tính probe thành công; lỗi và mẫu thiếu báo riêng. Timestamp at/observedAt dùng để đối chiếu với k6.');
if(diagnosticFailures.length)console.log('Lỗi đo chẩn đoán (không coi mẫu thiếu là 0):',diagnosticFailures);
report.setResources({samples,summary:table,failures,diagnosticSamples,diagnosticSummary,diagnosticFailures});
return exitCode;
}
JS
