import {readFile,access} from 'node:fs/promises';
import {join} from 'node:path';
import {parseEnv} from 'node:util';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {readConfig,readProviderUiContract} from './config.mjs';
import {readJson} from './state.mjs';
import {calibrationMatches} from './calibrate.mjs';
import {observeBaseline,evaluateObservation} from './observe.mjs';
const execute=promisify(execFile);
export async function doctor(root,{exec=execute,observe=observeBaseline}={}){
 const env=parseEnv(await readFile(join(root,'.env'),'utf8'));
 const groups={
  run:['K6_FIXTURE_ID','K6_RUN_ID','K6_READ_PREALLOCATED_VUS','K6_BOOKING_PREALLOCATED_VUS','K6_MAX_TOTAL_SEATS','K6_MAX_BUYERS','K6_MAX_PRIVATE_OUTPUT_MIB','K6_KUBECONFIG_FILE','K6_KUBE_CONTEXT','K6_NETWORK_ADAPTER','K6_OIDC_ISSUER','K6_OIDC_REDIRECT_URI'],
  seed:['K6_VENUE_ID','K6_APPROVAL_FEE_RATE','K6_SALE_STARTS_AT','K6_SALE_ENDS_AT','K6_EVENT_STARTS_AT','K6_EVENT_ENDS_AT','K6_PROVISION_CLIENT_ID','K6_PROVISION_CLIENT_SECRET','K6_ORGANIZER_USERNAME','K6_ORGANIZER_PASSWORD','K6_APP_ADMIN_USERNAME','K6_APP_ADMIN_PASSWORD'],
 };
 const browserHybrid=env.K6_WORKLOAD_MODE==='full-flow-browser';
 if(browserHybrid)groups.browser=['K6_BROWSER_PREALLOCATED_VUS','K6_BROWSER_JOURNEY_RATE'];
 const missing=[...new Set(Object.values(groups).flat())].filter(key=>!env[key]);
 if(browserHybrid){
  const checks=['BROWSER_NETWORK_CONTAINMENT_UNVERIFIED'];
  if(env.K6_VNPAY_SANDBOX_ENABLED!=='true')checks.push('FULL_FLOW_SANDBOX_REQUIRED');
  if(env.K6_TEST_EMAIL_ROUTE_CONFIRMED!=='true')checks.push('TEST_EMAIL_ROUTE_UNCONFIRMED');
  try{const runtime=await exec('k6',['version'],{windowsHide:true,timeout:5000});if(!/v1\.7\.1\b/.test(runtime.stdout))throw Error();await access(env.K6_BROWSER_EXECUTABLE_PATH||join(process.env.PROGRAMFILES||'C:/Program Files','Google/Chrome/Application/chrome.exe'));}catch{checks.push('BROWSER_RUNTIME_UNAVAILABLE');}
  try{await readProviderUiContract(await readConfig(root,'plan'));}catch{checks.push('BROWSER_UI_UNVERIFIED');}
  let config;try{config=await readConfig(root,'plan');const proof=await readJson(join(config.paths.fixture,'calibration.json'),null);if(!calibrationMatches(config,proof))checks.push('BROWSER_CALIBRATION_REQUIRED');}catch{checks.push('BROWSER_CALIBRATION_REQUIRED');}
  const result={ready:false,workloadVersion:'full-flow-browser-v1',missing,groups:Object.fromEntries(Object.entries(groups).map(([name,keys])=>[name,{missing:keys.filter(key=>!env[key])}])),checks,note:'Read-only; local proof does not verify provider UI or Internet capacity.'};
  if(missing.length||checks.length)return result;
  try{
   await access(config.observation.kubeconfig);const sample=await observe(config),gate=evaluateObservation(config,sample,sample);checks.push(...gate.reasons);
   result.loadEnabled=config.enableLoad;result.writesEnabled=config.enableWrites;
   if(!config.enableLoad)checks.push('K6_ENABLE_PROD_LOAD_REQUIRED');if(!config.enableWrites)checks.push('K6_ENABLE_PROD_WRITES_REQUIRED');
   result.ready=checks.length===0;
  }catch{checks.push('READINESS_CHECK_FAILED');}
  return result;
 }
 const workloadBlockers=env.K6_WORKLOAD_MODE==='full-flow'?[
  ...(env.K6_VNPAY_SANDBOX_ENABLED==='true'?[]:['FULL_FLOW_SANDBOX_REQUIRED']),
  ...(env.K6_TEST_EMAIL_ROUTE_CONFIRMED==='true'?[]:['TEST_EMAIL_ROUTE_UNCONFIRMED']),
  'CHECKOUT_PROTOCOL_UNVERIFIED','GENERATOR_CALIBRATION_REQUIRED','FULL_FLOW_FIXTURE_CAPACITY_UNVERIFIED',
 ]:[];
 const result={ready:false,workloadVersion:env.K6_WORKLOAD_MODE==='full-flow'?'full-flow-v1':'booking-hold-v1',missing,groups:Object.fromEntries(Object.entries(groups).map(([name,keys])=>[name,{missing:keys.filter(key=>!env[key])}])),checks:workloadBlockers,note:'Read-only readiness; no seed or load. Local calibration is not proof of production capacity.'};
 if(missing.length||workloadBlockers.length)return result;
 try{
  const config=await readConfig(root,'plan');
  const version=await exec('k6',['version'],{windowsHide:true,timeout:5000});
  if(!/v1\.7\.1\b/.test(version.stdout))throw Error('K6_VERSION_MISMATCH');
  if(process.versions.node.localeCompare('22.23.1',undefined,{numeric:true})<0)throw Error('NODE_VERSION_UNSUPPORTED');
  await access(config.observation.kubeconfig);
  const sample=await observe(config),gate=evaluateObservation(config,sample,sample);
  result.checks.push(...gate.reasons);
  result.loadEnabled=config.enableLoad;result.writesEnabled=config.enableWrites;
  if(!config.enableLoad)result.checks.push('K6_ENABLE_PROD_LOAD_REQUIRED');
  if(!config.enableWrites)result.checks.push('K6_ENABLE_PROD_WRITES_REQUIRED');
  result.ready=gate.allowed&&config.enableLoad&&config.enableWrites&&result.checks.length===0;
 }catch(error){result.checks.push(/^[A-Z][A-Z0-9_,: ]+$/.test(error.message)?error.message:'READINESS_CHECK_FAILED');}
 return result;
}
