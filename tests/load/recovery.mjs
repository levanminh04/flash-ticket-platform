import {buildRunModel,buildFullFlowModel,buildBrowserHybridModel,buildBrowserHybridSmokeModel} from './shared/model.js';
export function selectedRunModel(config){
 const selected=config.recoveryRun??(config.workload==='full-flow-browser'?`full-flow-browser-level-${config.maxLevel}`:config.workload==='full-flow'?`full-flow-level-${config.maxLevel}`:`level-${config.maxLevel}`);
 if(selected==='smoke'&&config.workload==='full-flow-browser')return buildBrowserHybridSmokeModel(config);
 if(selected==='smoke'){
  const stages=[{duration:'2s',target:1},{duration:'2s',target:1},{duration:'2s',target:0}];
  return {runId:`${config.runId}-smoke`,level:0,startRate:0,readRate:1,bookingRate:1,totalSeconds:6,graceSeconds:10,readIntentBound:4,bookingIntentBound:4,eventSeatBudget:Array(10).fill(2),stagesRead:stages,stagesBooking:stages};
 }
 if(config.workload==='full-flow-browser'){
  const level=Number(/^full-flow-browser-level-([1-7])$/.exec(selected)?.[1]);
  return buildBrowserHybridModel({...config,maxLevel:7},level);
 }
 if(config.workload==='full-flow'){
  const level=Number(/^full-flow-level-([1-7])$/.exec(selected)?.[1]);
  return buildFullFlowModel({...config,maxLevel:7},level);
 }
 const level=Number(/^level-([1-9])$/.exec(selected)?.[1]);
 return buildRunModel({...config,maxLevel:9},level);
}
export function recoverIntents(manifest,text,runId,buyerCount){
 if(text&&!text.endsWith('\n'))throw Error('RECOVERY_JOURNAL_TRUNCATED');
 const byIndex=new Map(),outcomes=new Map(),flowStates=new Map(),flowEvents=new Map(),terminalOutcomes=new Map();
 const fullFlowTypes=new Set(['journey_started','booking_started','booking_outcome','booking_accepted','payment_attempt_started','payment_attempt_created','payment_confirmed','transaction_completed','journey_ambiguous','journey_failed']);
 const browserUiTypes=new Set(['browser_ui_started','browser_ui_finished']);
 for(const line of text.split('\n').filter(Boolean)){
  let record;try{record=JSON.parse(line);}catch{throw Error('RECOVERY_JOURNAL_INVALID');}
  const expected=manifest[record.iterationIndex];
  if(!expected||record.runId!==runId)throw Error('RECOVERY_RECORD_MISMATCH');
  if(['full-flow-v1','full-flow-browser-v1'].includes(expected.workloadVersion)){
   const browserFlow=expected.workloadVersion==='full-flow-browser-v1';
   if((!fullFlowTypes.has(record.type)&&!(browserFlow&&browserUiTypes.has(record.type)))||(browserFlow&&record.workloadVersion!==expected.workloadVersion))throw Error('RECOVERY_RECORD_MISMATCH');
   if(browserFlow&&['journey_started','browser_ui_started','browser_ui_finished','transaction_completed','journey_ambiguous','journey_failed'].includes(record.type)&&record.lane!=='browser')throw Error('RECOVERY_RECORD_MISMATCH');
   for(const key of ['key','paymentKey','eventId','seatId','sectorId','ticketTypeId','seatLabel'])if(record[key]!==expected[key])throw Error('RECOVERY_RECORD_MISMATCH');
   if(!Number.isInteger(record.buyerIndex)||record.buyerIndex<0||record.buyerIndex>=buyerCount)throw Error('RECOVERY_BUYER_INVALID');
   let state=flowStates.get(record.iterationIndex);
   let seenTypes=flowEvents.get(record.iterationIndex);
   if(!state){
    seenTypes=new Set();flowEvents.set(record.iterationIndex,seenTypes);
    if(record.type!=='journey_started')throw Error('RECOVERY_JOURNEY_WITHOUT_START');
    state={...record,workloadVersion:'full-flow-v1',paymentAttemptStarted:false};flowStates.set(record.iterationIndex,state);
   }else if(record.type==='journey_started'||state.buyerIndex!==record.buyerIndex){throw Error('RECOVERY_JOURNEY_CONFLICT');}
   if(seenTypes.has(record.type))throw Error('RECOVERY_EVENT_CONFLICT');
   seenTypes.add(record.type);
   if(['transaction_completed','journey_ambiguous','journey_failed'].includes(record.type)){
    const previousTerminal=terminalOutcomes.get(record.iterationIndex);
    if(previousTerminal&&previousTerminal!==record.type)throw Error('RECOVERY_TERMINAL_OUTCOME_CONFLICT');
    terminalOutcomes.set(record.iterationIndex,record.type);
   }
   if(record.type==='payment_attempt_started'){
    if(state.paymentAttemptStarted)throw Error('RECOVERY_PAYMENT_START_CONFLICT');
    state.paymentAttemptStarted=true;
   }
   if(['booking_accepted','payment_attempt_started','payment_attempt_created','payment_confirmed','transaction_completed','journey_ambiguous','journey_failed'].includes(record.type)){
    for(const field of ['orderId','attemptId','amount'])if(record[field]&&state[field]&&record[field]!==state[field])throw Error('RECOVERY_PAYMENT_IDENTITY_CONFLICT');
    if(record.orderId)state.orderId=record.orderId;
    if(record.attemptId)state.attemptId=record.attemptId;
    if(record.amount)state.amount=record.amount;
   }
   if(record.type==='transaction_completed')state.outcome='success';
   if(record.type==='journey_ambiguous')state.outcome='ambiguous';
   if(record.type==='journey_failed')state.outcome='failed';
   Object.assign(state,record);
   if(record.type==='payment_attempt_started')state.paymentAttemptStarted=true;
   continue;
  }
  if(!['sent','outcome'].includes(record.type))throw Error('RECOVERY_RECORD_MISMATCH');
  for(const key of ['key','eventId','seatId','sectorId','ticketTypeId'])if(record[key]!==expected[key])throw Error('RECOVERY_RECORD_MISMATCH');
  if(!Number.isInteger(record.buyerIndex)||record.buyerIndex<0||record.buyerIndex>=buyerCount)throw Error('RECOVERY_BUYER_INVALID');
  const previous=byIndex.get(record.iterationIndex);
  if(record.type==='sent'){
   if(previous&&JSON.stringify(previous)!==JSON.stringify(record))throw Error('RECOVERY_SENT_CONFLICT');
   byIndex.set(record.iterationIndex,record);
  }else{
   if(!previous||previous.buyerIndex!==record.buyerIndex)throw Error('RECOVERY_OUTCOME_WITHOUT_SENT');
   const old=outcomes.get(record.iterationIndex);
   if(old&&JSON.stringify(old)!==JSON.stringify(record))throw Error('RECOVERY_OUTCOME_CONFLICT');
   outcomes.set(record.iterationIndex,record);
  }
 }
 return [...byIndex].map(([index,sent])=>({...sent,...outcomes.get(index)})).concat([...flowStates.values()]);
}
