import { readFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { parseEnv } from 'node:util';
import { resolve,relative,isAbsolute,join } from 'node:path';
import { assertNoLinks } from './state.mjs';
const TARGET='https://flashticket.sondimid.cloud';
const required = {
 plan:[],
 calibrate:['K6_FIXTURE_ID','K6_READ_PREALLOCATED_VUS','K6_BOOKING_PREALLOCATED_VUS','K6_MAX_PRIVATE_OUTPUT_MIB','K6_NETWORK_ADAPTER'],
 seed:['K6_FIXTURE_ID','K6_MAX_TOTAL_SEATS','K6_MAX_BUYERS','K6_MAX_PRIVATE_OUTPUT_MIB','K6_OIDC_ISSUER','K6_OIDC_REDIRECT_URI'],
 prepare:['K6_FIXTURE_ID','K6_RUN_ID','K6_OIDC_ISSUER','K6_OIDC_REDIRECT_URI','K6_BOOKING_PREALLOCATED_VUS','K6_READ_PREALLOCATED_VUS','K6_MAX_BUYERS','K6_MAX_PRIVATE_OUTPUT_MIB'],
 run:['K6_NETWORK_ADAPTER','K6_FIXTURE_ID','K6_RUN_ID','K6_READ_PREALLOCATED_VUS','K6_BOOKING_PREALLOCATED_VUS','K6_MAX_TOTAL_SEATS','K6_MAX_BUYERS','K6_MAX_PRIVATE_OUTPUT_MIB','K6_KUBECONFIG_FILE','K6_KUBE_CONTEXT','K6_OIDC_ISSUER','K6_OIDC_REDIRECT_URI'],
 cleanup:['K6_FIXTURE_ID','K6_RUN_ID','K6_OIDC_ISSUER','K6_OIDC_REDIRECT_URI','K6_MAX_PRIVATE_OUTPUT_MIB'],
};
export async function readConfig(root,purpose='plan') {
 if(!required[purpose]) throw Error('INVALID_PURPOSE');
 root=resolve(root);const env=parseEnv(await readFile(resolve(root,'.env'),'utf8'));
 const missing=required[purpose].filter(k=>!env[k]);if(missing.length)throw Error(`MISSING_CONFIG: ${missing.join(', ')}`);
 const number=(k,d)=>{const v=env[k]===''||env[k]===undefined?d:Number(env[k]);if(v!==undefined&&(!Number.isFinite(v)||v<=0))throw Error(`INVALID_CONFIG: ${k}`);return v;};
 const baseUrl=env.K6_BASE_URL||TARGET;
 if(baseUrl!==TARGET)throw Error('TARGET_NOT_ALLOWED');
 for(const k of ['K6_FIXTURE_ID','K6_RUN_ID'])if(env[k]&&!/^[a-z0-9-]{1,48}$/i.test(env[k]))throw Error(`INVALID_CONFIG: ${k}`);
 for(const [k,v] of Object.entries({K6_RAMP_INITIAL_SECONDS:10,K6_LOW_HOLD_SECONDS:10,K6_RAMP_SECONDS:60,K6_STEADY_SECONDS:30,K6_RAMP_DOWN_SECONDS:30,K6_DRAIN_SECONDS:30}))if(number(k,v)!==v)throw Error(`TIMING_NOT_APPROVED: ${k}`);
 for(const k of ['K6_MAX_SEED_PAYLOAD_KIB','K6_READ_PREALLOCATED_VUS','K6_BOOKING_PREALLOCATED_VUS','K6_MAX_TOTAL_SEATS','K6_MAX_BUYERS','K6_MAX_PRIVATE_OUTPUT_MIB'])if(env[k]&&!Number.isSafeInteger(number(k)))throw Error(`INVALID_CONFIG: ${k}`);
 if(number('K6_READ_CONTENT_SAMPLE_EVERY',100)!==100)throw Error('SAMPLING_NOT_APPROVED');
 const maxLevel=number('K6_MAX_LEVEL',9);if(!Number.isInteger(maxLevel)||maxLevel>9)throw Error('INVALID_LEVEL');
 const workload=env.K6_WORKLOAD_MODE||'booking-hold';
 if(!['booking-hold','full-flow','full-flow-browser'].includes(workload))throw Error('INVALID_WORKLOAD_MODE');
 let journey,browser,providerInput;
 if(['full-flow','full-flow-browser'].includes(workload)){
  if(env.K6_VNPAY_SANDBOX_ENABLED!=='true')throw Error('FULL_FLOW_SANDBOX_REQUIRED');
  if(maxLevel>7)throw Error('FULL_FLOW_LEVEL_NOT_ALLOWED');
  const journeyKeys=['K6_JOURNEY_TIMEOUT_SECONDS','K6_PAYMENT_POLL_INTERVAL_SECONDS','K6_MAX_PAYMENT_POLL_ATTEMPTS','K6_FULL_FLOW_DRAIN_SECONDS'];
  const missingJourney=journeyKeys.filter(k=>!env[k]);if(missingJourney.length)throw Error(`MISSING_CONFIG: ${missingJourney.join(', ')}`);
  const deadlineSeconds=number('K6_JOURNEY_TIMEOUT_SECONDS'),pollIntervalSeconds=number('K6_PAYMENT_POLL_INTERVAL_SECONDS'),maxPollAttempts=number('K6_MAX_PAYMENT_POLL_ATTEMPTS'),drainSeconds=number('K6_FULL_FLOW_DRAIN_SECONDS');
  if(deadlineSeconds!==60||pollIntervalSeconds!==2||maxPollAttempts!==30||drainSeconds!==60)throw Error('JOURNEY_BUDGET_NOT_APPROVED');
  journey={deadlineSeconds,pollIntervalSeconds,maxPollAttempts,drainSeconds,emailRouteConfirmed:env.K6_TEST_EMAIL_ROUTE_CONFIRMED==='true'};
  if(workload==='full-flow-browser'){
   if(env.K6_TEST_EMAIL_ROUTE_CONFIRMED!=='true')throw Error('TEST_EMAIL_ROUTE_UNCONFIRMED');
   if(env.K6_BROWSER_ENABLED!=='true')throw Error('BROWSER_LANE_DISABLED');
   const browserKeys=['K6_BROWSER_PREALLOCATED_VUS','K6_BROWSER_JOURNEY_RATE','K6_BOOKING_PREALLOCATED_VUS','K6_MAX_BUYERS'];
   const missingBrowser=browserKeys.filter(k=>!env[k]);if(missingBrowser.length)throw Error(`MISSING_CONFIG: ${missingBrowser.join(', ')}`);
   const browserVUs=Number(env.K6_BROWSER_PREALLOCATED_VUS),browserRate=Number(env.K6_BROWSER_JOURNEY_RATE),bookingVUs=Number(env.K6_BOOKING_PREALLOCATED_VUS),maxBrowserBuyers=Number(env.K6_MAX_BUYERS);
   if(!Number.isSafeInteger(browserVUs)||browserVUs<1||!Number.isSafeInteger(bookingVUs)||bookingVUs<1||!Number.isSafeInteger(maxBrowserBuyers)||maxBrowserBuyers<1||browserVUs>bookingVUs||browserVUs>maxBrowserBuyers)throw Error('BROWSER_VU_BUDGET_INVALID');
   if(!Number.isSafeInteger(browserRate)||browserRate<1||browserRate>500)throw Error('BROWSER_RATE_INVALID');
   browser={enabled:true,vus:browserVUs,rate:browserRate,executablePath:env.K6_BROWSER_EXECUTABLE_PATH||undefined};
   providerInput={cardNumber:env.K6_VNPAY_TEST_CARD_NUMBER??'',cardholder:env.K6_VNPAY_TEST_CARDHOLDER??'',issueDate:env.K6_VNPAY_TEST_ISSUE_DATE??'',otp:env.K6_VNPAY_TEST_OTP??''};
  }
 }
 if(env.K6_RECOVERY_RUN&&!/^(smoke|level-[1-9])$/.test(env.K6_RECOVERY_RUN)&&!(workload==='full-flow'&&/^full-flow-level-[1-7]$/.test(env.K6_RECOVERY_RUN))&&!(workload==='full-flow-browser'&&/^full-flow-browser-level-[1-7]$/.test(env.K6_RECOVERY_RUN)))throw Error('INVALID_RECOVERY_RUN');
 const outputDir=resolve(root,env.K6_OUTPUT_DIR||'test-results/k6');
 const rel=relative(resolve(root,'test-results/k6'),outputDir);if(rel.startsWith('..')||isAbsolute(rel))throw Error('UNSAFE_OUTPUT_PATH');await assertNoLinks(outputDir);
 const controls=[env.K6_READ_CONTROL_ADDRESS||'127.0.0.1:6565',env.K6_BOOKING_CONTROL_ADDRESS||'127.0.0.1:6566'];
 if(controls[0]!=='127.0.0.1:6565'||controls[1]!=='127.0.0.1:6566')throw Error('CONTROL_PORT_NOT_APPROVED');
 const issuer=env.K6_OIDC_ISSUER?.replace(/\/$/,'');
 if(issuer){const u=new URL(issuer);if(u.protocol!=='https:'||u.username||u.password||u.search||u.hash||!u.pathname.match(/^\/realms\/[a-zA-Z0-9_-]+$/))throw Error('INVALID_ISSUER');}
 if(env.K6_OIDC_REDIRECT_URI){const u=new URL(env.K6_OIDC_REDIRECT_URI);if(u.origin!==TARGET||u.username||u.password||u.hash)throw Error('INVALID_REDIRECT');}
 const maxBuyers=number('K6_MAX_BUYERS'),bookingVUs=number('K6_BOOKING_PREALLOCATED_VUS');
 if(maxBuyers&&bookingVUs>maxBuyers)throw Error('BUYER_BUDGET_EXCEEDED');
 const config={root,baseUrl,issuer,calibrationPort:18090,recoveryRun:env.K6_RECOVERY_RUN,clientId:env.K6_OIDC_CLIENT_ID||'frontend',redirectUri:env.K6_OIDC_REDIRECT_URI,fixtureId:env.K6_FIXTURE_ID,runId:env.K6_RUN_ID,maxLevel,workload,sandboxEnabled:env.K6_VNPAY_SANDBOX_ENABLED==='true',checkoutProtocolVerified:false,...(journey?{journey}:{}),...(browser?{browser}:{}),...(providerInput?{providerInput}:{}),runner:env.K6_RUNNER||'native',
 paths:{outputDir,fixture:resolve(outputDir,env.K6_FIXTURE_ID||'unconfigured')},
 controls,requestTimeoutSeconds:number('K6_REQUEST_TIMEOUT_SECONDS',10),authTimeoutSeconds:number('K6_AUTH_TIMEOUT_SECONDS',15),sampleEvery:number('K6_READ_CONTENT_SAMPLE_EVERY',100),
 limits:{maxSeedPayloadKiB:number('K6_MAX_SEED_PAYLOAD_KIB'),maxSeats:number('K6_MAX_TOTAL_SEATS'),maxBuyers,maxOutputMiB:number('K6_MAX_PRIVATE_OUTPUT_MIB'),readVUs:number('K6_READ_PREALLOCATED_VUS'),bookingVUs},
 pacing:{seed:number('K6_SEED_RPS',1),login:number('K6_LOGIN_RPS',2),cleanup:number('K6_CLEANUP_RPS',10),pollSeconds:number('K6_POLL_INTERVAL_SECONDS',2),reconcileSeconds:number('K6_RECONCILE_TIMEOUT_SECONDS',1800)},
 observation:{kubeconfig:env.K6_KUBECONFIG_FILE,context:env.K6_KUBE_CONTEXT,intervalSeconds:number('K6_OBSERVE_INTERVAL_SECONDS',2),maxAgeSeconds:number('K6_OBSERVE_MAX_AGE_SECONDS',10),cpuMax:number('K6_GENERATOR_CPU_MAX_PCT',80),memoryMax:number('K6_GENERATOR_MEMORY_MAX_PCT',85),networkAdapter:env.K6_NETWORK_ADAPTER},
 fixture:{venueId:env.K6_VENUE_ID,feeRate:env.K6_APPROVAL_FEE_RATE,unitPrice:env.K6_TEST_UNIT_PRICE||'1000',saleStartsAt:env.K6_SALE_STARTS_AT,saleEndsAt:env.K6_SALE_ENDS_AT,startsAt:env.K6_EVENT_STARTS_AT,endsAt:env.K6_EVENT_ENDS_AT},
 credentials:{provisionId:env.K6_PROVISION_CLIENT_ID,provisionSecret:env.K6_PROVISION_CLIENT_SECRET,organizer:{username:env.K6_ORGANIZER_USERNAME,password:env.K6_ORGANIZER_PASSWORD},admin:{username:env.K6_APP_ADMIN_USERNAME,password:env.K6_APP_ADMIN_PASSWORD}},
 enableWrites:env.K6_ENABLE_PROD_WRITES==='true',enableLoad:env.K6_ENABLE_PROD_LOAD==='true'};
 if(purpose==='seed'||purpose==='cleanup'||purpose==='prepare')if(!config.enableWrites)throw Error('K6_ENABLE_PROD_WRITES_REQUIRED');
 if(purpose==='run'&&(!config.enableLoad||!config.enableWrites))throw Error('K6_ENABLE_PROD_LOAD_AND_WRITES_REQUIRED');
 if(config.requestTimeoutSeconds>10||config.authTimeoutSeconds>15||config.observation.cpuMax>80||config.observation.memoryMax>85)throw Error('SAFETY_LIMIT_NOT_APPROVED');
 if(workload==='full-flow-browser'&&['seed','prepare','run'].includes(purpose))throw Error('BROWSER_NETWORK_CONTAINMENT_UNVERIFIED');
 if(!['native','compose'].includes(config.runner))throw Error('INVALID_RUNNER');
 return config;
}
export function workerConfig(c,model,fixtures,sessionsPath) {
 const browserHybrid=model?.workloadVersion==='full-flow-browser-v1';
 const browser=browserHybrid&&c.browser?{enabled:c.browser.enabled,vus:c.browser.vus,rate:c.browser.rate}:null;
 return {baseUrl:c.baseUrl,model,fixtures,sessionsPath,requestTimeoutSeconds:c.requestTimeoutSeconds,sampleEvery:c.sampleEvery,limits:{readVUs:c.limits?.readVUs,bookingVUs:browserHybrid?(model.level===0?1:c.browser?.vus):c.limits?.bookingVUs},workload:c.workload,sandboxEnabled:c.sandboxEnabled,checkoutProtocolVerified:c.checkoutProtocolVerified,journey:c.journey,...(browser?{browser}:{})};
}

export async function readProviderUiContract(config,{now=Date.now()}={}) {
 const fixtureRoot=resolve(config.paths.fixture),contractPath=join(fixtureRoot,'vnpay-ui-contract.json'),proofPath=join(fixtureRoot,'vnpay-ui-proof.json');
 let contractText,contract,proof;
 try{
  await assertNoLinks(contractPath);await assertNoLinks(proofPath);
  contractText=await readFile(contractPath,'utf8');contract=JSON.parse(contractText);proof=JSON.parse(await readFile(proofPath,'utf8'));
 }catch{throw Error('BROWSER_UI_PROOF_INVALID');}
 const providerOrigin='https://sandbox.vnpayment.vn',appOrigin=config.baseUrl,returnPath='/api/v1/payments/vnpay/return';
 const requiredSelectors=['cardNumber','cardholder','issueDate','next','confirm'];
 const validSelectors=requiredSelectors.every(key=>typeof contract?.[key]==='string'&&contract[key].trim())&&(!('otp' in contract)||typeof contract.otp==='string')&&(!('bankChoice' in contract)||typeof contract.bankChoice==='string');
 const contractHash=createHash('sha256').update(contractText).digest('hex');
 const evidencePath=typeof proof?.evidencePath==='string'&&!isAbsolute(proof.evidencePath)?resolve(fixtureRoot,proof.evidencePath):'';
 const evidenceRel=evidencePath?relative(fixtureRoot,evidencePath):'';
 const evidenceInside=Boolean(evidencePath)&&evidenceRel!==''&&!evidenceRel.startsWith('..')&&!isAbsolute(evidenceRel);
 let evidenceBytes=0;
 if(evidenceInside){try{await assertNoLinks(evidencePath);evidenceBytes=(await readFile(evidencePath)).length;}catch{}}
 if(contract?.version==null||typeof contract.version!=='string'||!contract.version.trim()||contract.sandboxOrigin!==providerOrigin||contract.appOrigin!==appOrigin||contract.returnPath!==returnPath||!Array.isArray(contract.allowedOrigins)||contract.allowedOrigins.length!==1||contract.allowedOrigins[0]!==providerOrigin||!validSelectors||proof?.scope!=='vnpay-sandbox-ui'||proof.contractHash!==contractHash||proof.contractVersion!==contract.version||proof.sandboxOrigin!==providerOrigin||proof.appOrigin!==appOrigin||!Number.isFinite(proof.at)||proof.at>now||now-proof.at>86400000||!evidenceInside||evidenceBytes<1)throw Error('BROWSER_UI_PROOF_INVALID');
 return {uiContract:contract,policy:{mode:'production',providerOrigin,appOrigin,returnPath}};
}
