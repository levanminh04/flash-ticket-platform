export const LEVELS = [[100,5],[500,10],[1000,25],[2500,100],[5000,250],[7500,375],[10000,500],[10000,750],[10000,1000]];
export const FULL_FLOW_LEVELS = [[100,5],[500,10],[1000,25],[2500,100],[5000,250],[5000,375],[5000,500]];
export const EVENT_WEIGHTS = [7,7,7,2,2,2,2,2,2,2];
export const READ_NAMES = ['home','list','detail','availability','categories','venues'];
export const READ_WEIGHTS = [4,12,12,10,1,1];

export function makeWeightedCycle(weights) {
  if (!weights.length || weights.some(w=>!Number.isInteger(w)||w<=0)) throw Error('INVALID_WEIGHTS');
  const total=weights.reduce((a,b)=>a+b,0), deficit=weights.map(()=>0), cycle=[];
  for(let n=0;n<total;n++) {
    weights.forEach((w,i)=>{deficit[i]+=w;});
    let best=0; for(let i=1;i<weights.length;i++) if(deficit[i]>deficit[best]) best=i;
    deficit[best]-=total; cycle.push(best);
  }
  return cycle;
}
const eventCycle=makeWeightedCycle(EVENT_WEIGHTS);
export const readCycle=makeWeightedCycle(READ_WEIGHTS);
export function phaseAt(ms) {
  const bounds=[10000,20000,80000,110000,140000,170000];
  return ['ramp_initial','low_hold','ramp_up','steady','ramp_down','drain','ended'][bounds.findIndex(b=>ms<b) < 0 ? 6 : bounds.findIndex(b=>ms<b)];
}
export function buildRunModel(config, level) {
  if (!Number.isInteger(level)||level<1||level>9||level>(config.maxLevel??9)) throw Error('LEVEL_NOT_ALLOWED');
  const [readRate,bookingRate]=LEVELS[level-1];
  const stages=(low,target)=>[{duration:'10s',target:low},{duration:'10s',target:low},{duration:'60s',target},{duration:'30s',target},{duration:'30s',target:0}];
  const bookingIntentBound=75*bookingRate+225;
  return {runId:`${config.runId}-l${level}`,level,readRate,bookingRate,startRate:0,stagesRead:stages(100,readRate),stagesBooking:stages(5,bookingRate),totalSeconds:140,graceSeconds:30,readIntentBound:75*readRate+4500,bookingIntentBound,
    eventSeatBudget:EVENT_WEIGHTS.map(w=>Math.ceil((Math.ceil(bookingIntentBound*w/35)+1)*1.2))};
}
export function buildFullFlowModel(config, level) {
  if (!Number.isInteger(level)||level<1||level>7||level>(config.maxLevel??7)) throw Error('LEVEL_NOT_ALLOWED');
  const [readRate,bookingRate]=FULL_FLOW_LEVELS[level-1];
  const stages=(low,target)=>[{duration:'10s',target:low},{duration:'10s',target:low},{duration:'60s',target},{duration:'30s',target},{duration:'30s',target:0}];
  const bookingIntentBound=75*bookingRate+225;
  return {runId:`${config.runId}-ff-l${level}`,workloadVersion:'full-flow-v1',level,readRate,bookingRate,startRate:0,stagesRead:stages(100,readRate),stagesBooking:stages(5,bookingRate),totalSeconds:140,graceSeconds:60,readIntentBound:75*readRate+4500,bookingIntentBound,
    eventSeatBudget:EVENT_WEIGHTS.map(w=>Math.ceil((Math.ceil(bookingIntentBound*w/35)+1)*1.2))};
}
export function buildBrowserHybridModel(config,level) {
  if (!Number.isInteger(level)||level<1||level>7||level>(config.maxLevel??7)) throw Error('LEVEL_NOT_ALLOWED');
  const browserRate=config.browser?.rate;
  if(!Number.isSafeInteger(browserRate)||browserRate<1||browserRate>500)throw Error('BROWSER_RATE_INVALID');
  const [readRate]=FULL_FLOW_LEVELS[level-1];
  const stages=(low,target)=>[{duration:'10s',target:low},{duration:'10s',target:low},{duration:'60s',target},{duration:'30s',target},{duration:'30s',target:0}];
  const bookingIntentBound=Math.ceil(140*browserRate)+1;
  return {runId:`${config.runId}-fb-l${level}`,workloadVersion:'full-flow-browser-v1',level,readRate,bookingRate:browserRate,browserVUs:config.browser.vus,startRate:0,stagesRead:stages(100,readRate),stagesBooking:stages(Math.min(1,browserRate),browserRate),totalSeconds:140,graceSeconds:60,readIntentBound:75*readRate+4500,bookingIntentBound,
    eventSeatBudget:EVENT_WEIGHTS.map(w=>Math.ceil((Math.ceil(bookingIntentBound*w/35)+1)*1.2))};
}
export function buildBrowserHybridSmokeModel(config){
 return {runId:`${config.runId}-fb-smoke`,workloadVersion:'full-flow-browser-v1',level:0,startRate:0,readRate:null,bookingRate:null,browserVUs:1,maxJourneys:3,bookingIntentBound:3,readIntentBound:3,totalSeconds:180,graceSeconds:60,eventSeatBudget:Array(10).fill(3)};
}
export function allocateSeat(model, fixtures, index) {
  if (!Number.isSafeInteger(index)||index<0||fixtures.length!==10) throw Error('INVALID_ALLOCATION');
  const slot=index%35, eventIndex=eventCycle[slot];
  const rank=Math.floor(index/35)*EVENT_WEIGHTS[eventIndex]+eventCycle.slice(0,slot).filter(e=>e===eventIndex).length;
  const f=fixtures[eventIndex], seatId=f.seatIds[rank];
  if (!seatId) throw Error('SEATS_EXHAUSTED');
  const allocated={eventIndex,eventId:f.eventId,sectorId:f.sectorId,ticketTypeId:f.ticketTypeId,seatId};
  if(['full-flow-v1','full-flow-browser-v1'].includes(model.workloadVersion))allocated.seatLabel=`R${Math.floor(rank/100)+1}-${rank%100+1}`;
  return allocated;
}
export function makeIntent(runId, iterationIndex, buyerIndex, seat, key) {
  if (!/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(key)) throw Error('INVALID_KEY');
  return {runId,iterationIndex,buyerIndex,...seat,key};
}
export function readSelection(index) {
  const slot=index%40, endpoint=readCycle[slot];
  const ordinal=Math.floor(index/40)*READ_WEIGHTS[endpoint]+readCycle.slice(0,slot).filter(e=>e===endpoint).length;
  return {name:READ_NAMES[endpoint],ordinal,eventIndex:eventCycle[ordinal%35]};
}
