import { createHash } from 'node:crypto';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { dirname,join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { wait } from './api.mjs';
const runFile=promisify(execFile);
const canonical=v=>Array.isArray(v)?v.map(canonical):v&&typeof v==='object'?Object.fromEntries(Object.keys(v).sort().map(k=>[k,canonical(v[k])])):v;
export const baselineFingerprint=value=>createHash('sha256').update(JSON.stringify(canonical(value))).digest('hex');
export function evaluateObservation(config,baseline,sample,now=Date.now()) {
 const reasons=[];
 if(!sample||!sample.healthy)reasons.push('CLUSTER_NOT_HEALTHY');
 if(!sample||!Number.isFinite(sample.at)||now-sample.at>config.observation.maxAgeSeconds*1000)reasons.push('OBSERVATION_STALE');
 if(sample?.revisionHash!==baseline.revisionHash)reasons.push('REVISION_DRIFT');
 if(Object.entries(sample?.podRestarts??{}).some(([k,v])=>v>(baseline.podRestarts[k]??0)))reasons.push('POD_RESTARTED');
 for(const [key,max] of [['hostCpuPct',config.observation.cpuMax],['hostMemoryPct',config.observation.memoryMax]])if(!Number.isFinite(sample?.[key])||sample[key]>=max)reasons.push(`GENERATOR_${key}`);
 if(!Number.isFinite(sample?.networkCapacityBytesPerSecond)||sample.networkCapacityBytesPerSecond<=0||!Number.isFinite(sample.networkBytesPerSecond)||sample.networkBytesPerSecond>=sample.networkCapacityBytesPerSecond)reasons.push('GENERATOR_NETWORK_UNKNOWN_OR_SATURATED');
 return {allowed:reasons.length===0,reasons};
}
export async function observeBaseline(config,{exec=runFile}={}) {
 const o=config.observation;
 if(!o.context||!o.kubeconfig||!o.networkAdapter)throw Error('OBSERVATION_CONFIG_REQUIRED');
 if(process.platform!=='win32')throw Error('WINDOWS_OBSERVATION_REQUIRED');
 const args=['--kubeconfig',o.kubeconfig,'--context',o.context];
 const kubectl=async tail=>{const r=await exec('kubectl',[...args,...tail],{windowsHide:true,timeout:8000,maxBuffer:16*1024*1024});return r.stdout;};
 const [podsText,nodesText,workloadsText,topNodes,topPods,host]=await Promise.all([
  kubectl(['-n','flash-ticket','get','pods','-o','json']),kubectl(['get','nodes','-o','json']),kubectl(['-n','flash-ticket','get','deployments,statefulsets,hpa','-o','json']),
  kubectl(['top','nodes','--no-headers']),kubectl(['-n','flash-ticket','top','pods','--no-headers']),
  exec(join(process.env.SystemRoot,'System32/WindowsPowerShell/v1.0/powershell.exe'),['-NoProfile','-NonInteractive','-File',join(dirname(fileURLToPath(import.meta.url)),'observe-local.ps1'),'-AdapterName',o.networkAdapter],{windowsHide:true,timeout:8000}),
 ]);
 const pods=JSON.parse(podsText).items,nodes=JSON.parse(nodesText).items,workloads=JSON.parse(workloadsText).items;
 const ready=p=>p.status?.phase==='Running'&&p.status.conditions?.some(c=>c.type==='Ready'&&c.status==='True');
 const unhealthyNode=n=>!n.status.conditions.some(c=>c.type==='Ready'&&c.status==='True')||n.status.conditions.some(c=>['MemoryPressure','DiskPressure','PIDPressure'].includes(c.type)&&c.status==='True');
 const h=JSON.parse(host.stdout),podRestarts=Object.fromEntries(pods.map(p=>[p.metadata.uid,(p.status.containerStatuses??[]).reduce((n,c)=>n+c.restartCount,0)]));
 const fingerprint=workloads.map(w=>({kind:w.kind,name:w.metadata.name,replicas:w.spec.replicas,min:w.spec.minReplicas,max:w.spec.maxReplicas,template:w.spec.template})).sort((a,b)=>a.name.localeCompare(b.name));
 return {at:Date.now(),healthy:pods.length>0&&nodes.length>0&&pods.every(ready)&&!nodes.some(unhealthyNode)&&!!topNodes.trim()&&!!topPods.trim(),revisionHash:baselineFingerprint(fingerprint),podRestarts,nodeStates:nodes.map(n=>({name:n.metadata.name,healthy:!unhealthyNode(n)})),...h,topNodes,topPods};
}
export async function watchObservations(config,baseline,onSample,signal) {
 while(!signal.aborted){
  const sample=await observeBaseline(config);await onSample(sample,evaluateObservation(config,baseline,sample));
  if(!signal.aborted)await wait(config.observation.intervalSeconds*1000);
 }
}
