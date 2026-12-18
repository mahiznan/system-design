// Demo traffic, not the capacity test: enough to light up every panel.
// Free key  : 3 rps = 180/min  vs limit 60   -> mostly rejected
// Standard  : 12 rps = 720/min vs limit 600  -> rejected near the end of each window
// Premium   : 20 rps = 1200/min vs limit 6000 -> never rejected
import http from 'k6/http';

const base = __ENV.BASE_URL || 'http://localhost:8080';

function scenario(key, rate) {
  return {
    executor: 'constant-arrival-rate',
    rate, timeUnit: '1s', duration: '3m',
    preAllocatedVUs: 10, maxVUs: 50,
    exec: 'hit', env: { KEY: key },
  };
}

export const options = {
  scenarios: {
    free: scenario('key-free-1', 3),
    standard: scenario('key-standard-1', 12),
    premium: scenario('key-premium-1', 20),
  },
};

export function hit() {
  http.get(`${base}/hello`, { headers: { 'X-API-Key': __ENV.KEY }, responseCallback: http.expectedStatuses(200, 429) });
}
