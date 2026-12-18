# Chaos tests

Three scenarios against the Redis-backed stack (3 gateways behind nginx, one Redis). Each script
brings the stack up itself, runs k6 in the background, injects the fault 75 s in (after ramp and
warm-up), and prints a per-10 s timeline from Prometheus plus the k6 summary. Results and analysis:
`SOLUTION.md` §10.9.

| Script | Fault | What it proves |
|---|---|---|
| `redis-down.sh [algo] [rate]` | `docker pause redis` for 30 s, then unpause | requests keep flowing (fail open), `ratelimiter_redis_errors_total` climbs, p99 sits at the 50 ms Redis timeout, recovery needs no gateway restart. **During the outage nothing is rate limited.** |
| `instance-down.sh [algo] [rate]` | `docker kill` one of three gateways | nginx fails over (1 s connect timeout), the survivors keep serving, the limit stays shared |
| `redis-restart.sh [algo]` | `docker compose restart redis` (no persistence) | counters reset (NFR4); the key→tier snapshot keeps keys valid; reseed restores the hash |

`lib.sh` holds the shared bring-up and Prometheus helpers. Output goes to `$OUT` (default
`/tmp/chaos`). Not covered: network partition between a gateway and Redis, clock skew between
instances (time comes from Redis `TIME`, so skew should not matter, but it is untested), and the
pod-level fallback (designed in `DESIGN.md` §6, not built).
