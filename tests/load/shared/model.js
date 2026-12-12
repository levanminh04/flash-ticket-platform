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

export function paymentSchedule(rate, steadySeconds) {
  if (!Number.isSafeInteger(rate) || rate < 1 || rate > 1000
    || !Number.isSafeInteger(steadySeconds) || steadySeconds < 1 || steadySeconds > 300) {
    throw Error('PAYMENT_SCHEDULE_INPUT_INVALID');
  }
  const warm = Math.min(rate, 50);
  return {
    stages: [{ duration: '30s', target: warm }, { duration: '60s', target: rate },
      { duration: `${steadySeconds}s`, target: rate }],
    phases: [{ name: 'warm', startSeconds: 0, endSeconds: 30 },
      { name: 'ramp', startSeconds: 30, endSeconds: 90 },
      { name: 'steady', startSeconds: 90, endSeconds: 90 + steadySeconds }],
    durationSeconds: 90 + steadySeconds,
    requestBudget: Math.ceil(30 * warm + 60 * (warm + rate) / 2 + steadySeconds * rate) + 10,
  };
}

export function arrivalScenario(exec, target, initialRate, steadySeconds, vus, drainSeconds, slowRamp = exec === 'readRequest', maxVUs = vus) {
  if (!slowRamp) {
    return {
      executor: 'ramping-arrival-rate', exec, startRate: 0, timeUnit: '1s',
      preAllocatedVUs: vus, maxVUs, gracefulStop: drainSeconds + 's',
      stages: bookingSchedule(target, steadySeconds).stages,
    };
  }
  const lowRate = Math.min(target, initialRate);
  const steps = Math.ceil(target / 500);
  const ramp = Array.from({ length: steps }, (_, index) => {
    const start = Math.floor(index * GET_ONLY_RAMP_SECONDS / steps);
    const end = Math.floor((index + 1) * GET_ONLY_RAMP_SECONDS / steps);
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
      { duration: `${GET_ONLY_RAMP_DOWN_SECONDS}s`, target: 0 },
    ],
  };
}

export function bookingSeatBudget(rate, steadySeconds) {
  return bookingSchedule(rate, steadySeconds).requestBudget;
}

export function bookingSchedule(rate, steadySeconds) {
  if (!Number.isSafeInteger(rate) || rate < 1 || rate > 500
    || !Number.isSafeInteger(steadySeconds) || steadySeconds < 1 || steadySeconds > 300) {
    throw new Error('BOOKING_SCHEDULE_INPUT_INVALID');
  }
  const stages = [];
  const phases = [];
  let elapsed = 0;
  let previousRate = 0;
  let area = 0;
  const add = (name, duration, target, ramp = false) => {
    stages.push({ duration: `${duration}s`, target });
    phases.push({ name, startSeconds: elapsed, endSeconds: elapsed + duration });
    area += duration * (ramp ? (previousRate + target) / 2 : target);
    previousRate = target;
    elapsed += duration;
  };
  const first = Math.min(rate, 10);
  add(`ramp_${first}`, 10, first, true);
  add(`hold_${first}`, 30, first);
  for (const target of [25, 50, 75, 100]) {
    if (target <= first || target >= rate) continue;
    add(`ramp_${target}`, 15, target, true);
    add(`hold_${target}`, 30, target);
  }
  if (rate > first) {
    add(`ramp_${rate}`, 15, rate, true);
  }
  const steadyStartSeconds = elapsed;
  add('steady', steadySeconds, rate);
  const steadyEndSeconds = elapsed;
  add('ramp_down', 30, 0, true);
  phases.push({ name: 'drain', startSeconds: elapsed, endSeconds: elapsed + 120 });
  return {
    stages,
    phases,
    requestBudget: Math.ceil(area * 1.1),
    durationSeconds: elapsed,
    steadyStartSeconds,
    steadyEndSeconds,
  };
}

export function phaseAt(elapsedMs, steadySeconds, rampSeconds = 60, rampDownSeconds = 30, phases = null) {
  if (phases) {
    const seconds = elapsedMs / 1000;
    return phases.find(phase => seconds >= phase.startSeconds && seconds < phase.endSeconds)?.name ?? 'drain';
  }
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
