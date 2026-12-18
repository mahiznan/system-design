// Capacity test modelled on DESIGN.md section 1 / NFR1:
//   1,000 keys (700 Free / 200 Standard / 100 Premium), ~5,000 req/s aggregate.
// Keys come from rate-limiter-service/config/api-keys-load.yaml
//   (run the stack with API_KEYS_FILE=api-keys-load.yaml).
// Traffic is uniform across keys, i.e. 5 req/s per key = 300/min: Free keys are mostly
// rejected, Standard/Premium mostly allowed. Both paths get exercised.
// NFR2 (decision p99 < 5ms) is measured server-side from Prometheus, not from k6, because
// k6's http_req_duration includes the backend call and network.
import http from 'k6/http';

const base = __ENV.BASE_URL || 'http://localhost:8080';
const RATE = Number(__ENV.RATE || 5000);

const keys = [];
for (let i = 0; i < 700; i++) keys.push(`load-free-${i}`);
for (let i = 0; i < 200; i++) keys.push(`load-standard-${i}`);
for (let i = 0; i < 100; i++) keys.push(`load-premium-${i}`);

export const options = {
  scenarios: {
    capacity: {
      executor: 'ramping-arrival-rate',
      startRate: 500, timeUnit: '1s',
      preAllocatedVUs: 300, maxVUs: 1500,
      stages: [
        { target: RATE, duration: '15s' },  // ramp
        { target: RATE, duration: '45s' },  // warm-up: let the JIT compile the hot paths (not measured)
        { target: RATE, duration: '60s' },  // steady: measure the last 45s of this
      ],
    },
  },
};

export default function () {
  const key = keys[Math.floor(Math.random() * keys.length)];
  http.get(`${base}/hello`, {
    headers: { 'X-API-Key': key },
    responseCallback: http.expectedStatuses(200, 429),
  });
}
