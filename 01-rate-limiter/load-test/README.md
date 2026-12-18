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

The images must be rebuilt (`./build-local.sh`) after adding an algorithm, or selecting it
fails at startup with no `RateLimiter` bean.
