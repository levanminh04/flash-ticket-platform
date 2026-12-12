const endpoints = ['home', 'list', 'detail', 'availability', 'categories', 'venues',
  'organizers-batch', 'buyer-tickets', 'payment-status'];
const readWeights = [8, 12, 8, 4, 1, 1, 2, 2, 2];
const eventWeights = [7, 7, 7, 2, 2, 2, 2, 2, 2, 2];

function weightedCycle(weights) {
  const total = weights.reduce((sum, weight) => sum + weight, 0);
  const remaining = weights.map(() => 0);
  const cycle = [];
  for (let slot = 0; slot < total; slot++) {
    let next = 0;
    for (let index = 0; index < weights.length; index++) {
      remaining[index] += weights[index];
      if (remaining[index] > remaining[next]) next = index;
    }
    remaining[next] -= total;
    cycle.push(next);
  }
  return cycle;
}

const readCycle = weightedCycle(readWeights);
const eventCycle = weightedCycle(eventWeights);

export function readSelection(index) {
  const slot = index % readCycle.length;
  const endpoint = readCycle[slot];
  const previous = readCycle.slice(0, slot).filter(candidate => candidate === endpoint).length;
  const ordinal = Math.floor(index / readCycle.length) * readWeights[endpoint] + previous;
  return { name: endpoints[endpoint], ordinal, eventIndex: eventCycle[ordinal % eventCycle.length] };
}

export const GET_ONLY_RAMP_SECONDS = 120;
export const GET_ONLY_RAMP_DOWN_SECONDS = 15;

export function arrivalScenario(exec, target, initialRate, steadySeconds, vus, drainSeconds, slowRamp = exec === 'readRequest', maxVUs = vus) {
  const lowRate = Math.min(target, initialRate);
  const rampDownSeconds = slowRamp ? GET_ONLY_RAMP_DOWN_SECONDS : 30;
  const steps = slowRamp ? Math.ceil(target / 500) : 1;
  const rampSeconds = slowRamp ? GET_ONLY_RAMP_SECONDS : 60;
  const ramp = Array.from({ length: steps }, (_, index) => {
    const start = Math.floor(index * rampSeconds / steps);
    const end = Math.floor((index + 1) * rampSeconds / steps);
    const stepTarget = index === steps - 1 ? target : (index + 1) * 500;
    return { duration: `${end - start}s`, target: stepTarget };
  });
  return {
    executor: 'ramping-arrival-rate', exec, startRate: 0, timeUnit: '1s',
    preAllocatedVUs: vus, maxVUs, gracefulStop: drainSeconds + 's',
    stages: [
      { duration: '10s', target: lowRate },
      { duration: '10s', target: lowRate },
      ...ramp,
      { duration: steadySeconds + 's', target },
      { duration: `${rampDownSeconds}s`, target: 0 },
    ],
  };
}

export function bookingSeatBudget(rate, steadySeconds) {
  // Diện tích dưới đường tăng tải, cộng một ghế dự phòng cho mỗi phase.
  return (45 + steadySeconds) * rate + 45 * Math.min(rate, 5) + 5;
}

export function phaseAt(elapsedMs, steadySeconds, rampSeconds = 60, rampDownSeconds = 30) {
  const seconds = elapsedMs / 1000;
  if (seconds < 10) return 'ramp_initial';
  if (seconds < 20) return 'low_hold';
  const steadyStart = 20 + rampSeconds;
  const steadyEnd = steadyStart + steadySeconds;
  if (seconds < steadyStart) return 'ramp_up';
  if (seconds < steadyEnd) return 'steady';
  if (seconds < steadyEnd + rampDownSeconds) return 'ramp_down';
  return 'drain';
}
