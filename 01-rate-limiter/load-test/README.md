# Load tests

Both scripts are k6 and hit `rate-limiter-service` through the `X-API-Key` header.

| Script | Purpose | Keys file |
|---|---|---|
| `smoke.js` | 3 tiers at fixed rates for 3 minutes; feeds the Grafana dashboard | `api-keys.yaml` (default) |
| `capacity.js` | NFR1: 1,000 keys, ramp to 5,000 req/s, 45s warm-up, 60s steady state | `api-keys-load.yaml` |

```bash
# capacity test against a chosen algorithm
RATELIMITER_ALGORITHM=token-bucket API_KEYS_FILE=api-keys-load.yaml docker compose up -d --force-recreate rate-limiter-service
k6 run load-test/capacity.js
```

Measure the **last 45s of the steady stage** only. The ramp and warm-up stages exist to let
the JVM's JIT compile the hot paths; a cold JVM at 1 CPU sustained ~1,000 req/s where the
same JVM warm sustained ~4,250 (see `SOLUTION.md`). Decision latency (NFR2) is read
server-side from Prometheus, not from k6, because k6's `http_req_duration` includes the
backend call.

## Phase 2 (Redis, several instances)

```bash
load-test/run-phase2.sh <algorithm> [instances=3] [gateway_cpus=2.0] [rate=5000]
```

Recreates the stack in Redis mode with the 1,000-key file seeded into Redis, runs `capacity.js`
through nginx, and prints decisions/s, decision p50/p99/mean, Redis errors, GC pause time,
`evalsha` µs per call, k6 dropped iterations and `docker stats`, all over the **last 45 s of the
steady stage**. A run takes ~4 minutes. Results: `SOLUTION.md` §10.7.

Two things to know before trusting a number: percentiles at 5,000 req/s vary a lot between
identical runs on a laptop (repeat a configuration before comparing algorithms), and k6's own
`http_req_duration` includes the cold-JVM ramp, so use the Prometheus figures for latency.

The images must be rebuilt (`./build-local.sh`) after adding an algorithm, or selecting it
fails at startup with no `RateLimiter` bean.
