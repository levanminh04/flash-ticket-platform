import test from 'node:test';
import assert from 'node:assert/strict';
import * as models from '../shared/model.js';
test('browser smoke retains workload and hard three-journey cap without throughput target',()=>{
 const model=models.buildBrowserHybridSmokeModel({runId:'r',browser:{vus:2,rate:2}});
 assert.equal(model.runId,'r-fb-smoke');assert.equal(model.workloadVersion,'full-flow-browser-v1');
 assert.equal(model.level,0);assert.equal(model.maxJourneys,3);assert.equal(model.bookingIntentBound,3);assert.equal(model.readIntentBound,3);
 assert.equal(model.totalSeconds,180);assert.equal(model.graceSeconds,60);assert.equal(model.bookingRate,null);assert.equal(model.readRate,null);assert.equal(model.browserVUs,1);
});
import { LEVELS, buildRunModel, buildFullFlowModel, buildBrowserHybridModel, phaseAt, makeWeightedCycle, allocateSeat } from '../shared/model.js';

test('level 9 budgets every ramp and starts from zero', () => {
  const m = buildRunModel({ runId: 'campaign', maxLevel: 9 }, 9);
  assert.equal(m.totalSeconds, 140);
  assert.equal(m.bookingIntentBound, 75225);
  assert.equal(m.readIntentBound, 754500);
  assert.equal(m.startRate, 0);
  assert.deepEqual(m.stagesBooking, [
    { duration: '10s', target: 5 }, { duration: '10s', target: 5 },
    { duration: '60s', target: 1000 }, { duration: '30s', target: 1000 }, { duration: '30s', target: 0 },
  ]);
  assert.equal(m.runId, 'campaign-l9');
  assert.notEqual(m.runId, buildRunModel({ runId: 'campaign', maxLevel: 9 }, 1).runId);
  assert.throws(() => buildRunModel({ runId: 'campaign', maxLevel: 1 }, 2), /LEVEL/);
});
test('full-flow levels are independent from legacy hold-only levels', () => {
  const expected = [[100,5],[500,10],[1000,25],[2500,100],[5000,250],[5000,375],[5000,500]];
  for (let level = 1; level <= expected.length; level++) {
    const model = buildFullFlowModel({runId:'full',maxLevel:7}, level);
    assert.deepEqual([model.readRate,model.bookingRate], expected[level-1]);
    assert.equal(model.workloadVersion, 'full-flow-v1');
  }
  assert.deepEqual(LEVELS[4],[5000,250]);
  assert.deepEqual(LEVELS[6],[10000,500]);
});
test('full-flow model caps at level seven and preserves the ramp and drain contract', () => {
  const model = buildFullFlowModel({runId:'full',maxLevel:7}, 7);
  assert.equal(model.startRate, 0);
  assert.equal(model.totalSeconds, 140);
  assert.equal(model.bookingIntentBound, 37725);
  assert.equal(model.graceSeconds, 60);
  assert.deepEqual(model.stagesBooking, [
    {duration:'10s',target:5},{duration:'10s',target:5},
    {duration:'60s',target:500},{duration:'30s',target:500},{duration:'30s',target:0},
  ]);
  assert.throws(() => buildFullFlowModel({runId:'full',maxLevel:7}, 8), /LEVEL/);
});
test('full-flow seat intent carries the label exposed by the ticket API',()=>{
  const model=buildFullFlowModel({runId:'full',maxLevel:7},1);
  const fixtures=Array.from({length:10},(_,eventIndex)=>({eventId:`event-${eventIndex}`,sectorId:`sector-${eventIndex}`,ticketTypeId:`type-${eventIndex}`,seatIds:Array.from({length:model.eventSeatBudget[eventIndex]},(_,i)=>`seat-${eventIndex}-${i}`)}));
  const seat=allocateSeat(model,fixtures,0);
  assert.equal(seat.seatId,'seat-0-0');
  assert.equal(seat.seatLabel,'R1-1');
});
test('browser hybrid model keeps API journey rate separate from 500/s HTTP ceiling',()=>{
  const model=buildBrowserHybridModel({runId:'browser',maxLevel:7,browser:{rate:2}},7);
  assert.equal(model.runId,'browser-fb-l7');
  assert.equal(model.workloadVersion,'full-flow-browser-v1');
  assert.equal(model.readRate,5000);
  assert.equal(model.bookingRate,2);
  assert.equal(model.bookingIntentBound,281);
  assert.equal(model.startRate,0);
  assert.equal(model.graceSeconds,60);
  assert.equal(model.totalSeconds,140);
  assert.equal(model.stagesBooking.reduce((n,stage)=>n+Number(stage.duration.slice(0,-1)),0),140);
  assert.deepEqual(model.stagesBooking.map(stage=>stage.target),[1,1,2,2,0]);
  assert.throws(()=>buildBrowserHybridModel({runId:'browser',maxLevel:7,browser:{rate:2}},8),/LEVEL/);
  const fixtures=Array.from({length:10},(_,eventIndex)=>({eventId:`event-${eventIndex}`,sectorId:`sector-${eventIndex}`,ticketTypeId:`type-${eventIndex}`,seatIds:Array.from({length:model.eventSeatBudget[eventIndex]},(_,i)=>`seat-${eventIndex}-${i}`)}));
  assert.equal(allocateSeat(model,fixtures,0).seatLabel,'R1-1');
});

test('phase boundaries keep drain out of steady', () => {
  for (const [ms, expected] of [[0,'ramp_initial'],[10000,'low_hold'],[20000,'ramp_up'],[79999,'ramp_up'],[80000,'steady'],[110000,'ramp_down'],[140000,'drain'],[170000,'ended']]) {
    assert.equal(phaseAt(ms), expected);
  }
});
test('weighted seat allocation has exact hotspots and never wraps exhausted seats', () => {
  const weights = [7,7,7,2,2,2,2,2,2,2];
  const cycle = makeWeightedCycle(weights);
  assert.equal(cycle.length, 35);
  assert.deepEqual(weights.map((_, i) => cycle.filter(x => x === i).length), weights);
  const fixtures = weights.map((n, e) => ({ eventId: `event-${e}`, sectorId: `sector-${e}`, ticketTypeId: `type-${e}`, seatIds: Array.from({length:n}, (_,i)=>`seat-${e}-${i}`) }));
  const seats = Array.from({length:35}, (_,i)=>allocateSeat({}, fixtures, i));
  assert.equal(new Set(seats.map(s=>s.seatId)).size, 35);
  assert.throws(() => allocateSeat({}, fixtures, 35), /SEATS_EXHAUSTED/);
});
