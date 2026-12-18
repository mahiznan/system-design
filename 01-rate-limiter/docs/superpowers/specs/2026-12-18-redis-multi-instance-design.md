# Phase 2 design — Redis-backed, multi-instance rate limiter

> Status: **DRAFT for approval.** Written 2026-12-18 against `PROBLEM.md` (FR7 phase 2, NFR3, NFR4, FR9)
> and the completed Phase 1 (`SOLUTION.md`). Nothing below is built yet.
> Decisions made by the course owner are marked **[decided]**; everything else is the mentor's
> call, marked **[call]**, and open to correction.

## 1. Intent

Phase 1 holds every counter in one JVM, so it can only run as a single instance. Phase 2 lets
several gateway instances enforce **one shared limit per API key** by moving the counters, and the
key→tier mapping, into Redis. The learning goal is the one `PROBLEM.md` names: Redis atomic
operations (Lua), clock skew, and what a network hop and a shared store do to each of the five
algorithms from FR9.

## 2. Goals

1. N gateway instances behind a load balancer behave as one limiter: a key with limit L is
   accepted at most L times (per the algorithm's own semantics) **no matter which instance serves
   each request**.
2. **All five algorithms ported to Redis, one at a time [decided]**: Fixed Window, Token Bucket,
   Sliding Window Log, Sliding Window Counter, Leaky Bucket. Each is a single atomic Lua script
   (read, decide, update in one round trip). Switching algorithm stays one config line.
3. The key→tier mapping lives in Redis (a hash). Updating it takes effect on every instance
   without a restart and without a file (FR7 phase 2).
4. NFR1 (5,000 req/s aggregate, 1,000 keys) and NFR2 (decision p99 < 5 ms, **now including the
   Redis round trip**) are met and measured, with the warm-up rule from `SOLUTION.md` §6.4.
5. The comparison FR9 asks for is completed for Redis: per-script Redis CPU cost, Redis memory per
   algorithm (checked against the DESIGN.md §1 estimates: ~100–130 KB vs ~68.6 MB for the Log),
   decision latency, and throughput.

## 3. Non-goals

- **Pod-level fallback when Redis is down. Documented, deliberately not built [decided]** (§7).
- Redis HA: Sentinel, Cluster, replication, TLS, Redis auth. One Redis instance.
- Multi-region (problem 12).
- An admin API for the mapping. Keys are provisioned with `redis-cli` and a seed script (PROBLEM.md
  non-goals already exclude issuance and an admin surface).
- Durability beyond NFR4: a Redis restart may reset counters; an app restart must not.

## 4. Anti-goals

- **Two implementations of one algorithm that quietly disagree.** The in-memory and Redis versions
  of an algorithm must produce identical `Decision`s for the same request sequence (§9).
- Reintroducing instance clock skew: no algorithm may read the gateway's wall clock.
- A Redis outage that stalls or kills the gateway.

## 5. Constraints

- The seam `RateLimiter.checkLimit(String apiKey, Tier tier)` and `Decision` are unchanged. The
  in-memory implementations stay, selectable.
- One Redis round trip per decision (the mapping is not read on the request path).
- Java 25, Spring Boot 4.1.2, Docker Compose, one MacBook running everything: instances, Redis,
  nginx, Prometheus, Grafana and k6 share ~10 CPUs, so the rig itself limits throughput tests
  (see `SOLUTION.md` §6.1).

## 6. Approaches considered

**Where the key→tier mapping is read** (the decision that shaped the architecture):

| | How | Round trips | Instant? | Seam | Works with the pod-level fallback |
|---|---|---|---|---|---|
| A | `HGET` on every request | 2 | yes | unchanged | no (no tier when Redis is down) |
| B | tier lookup inside each Lua script | 1 | yes | **broken** (script decides 401, tier logic ×5) | no |
| **C** | **local copy per instance, refreshed from Redis** | **1** | **ms, not instant** | unchanged | **yes** |

**C chosen [decided].** Each instance keeps an in-memory snapshot of the hash. Redis pub/sub
announces changes; a periodic full re-read of the hash is the safety net because pub/sub is
fire-and-forget and a lost message must not leave an instance stale forever. "Updates reach every
instance instantly" (FR7 phase 2) is therefore relaxed to "within milliseconds normally, and
within the re-sync interval in the worst case". That relaxation is deliberate and is recorded in
`SOLUTION.md`.

## 7. Failure behaviour

**Redis down, interim behaviour (what is built now) [call]: fail open.** A Redis error or timeout
on a decision allows the request, logs it (rate-limited), and increments
`ratelimiter.redis.errors`. Commands have a short timeout so a dead Redis cannot hold gateway
threads. Failing closed would turn a Redis outage into a total API outage. The mapping snapshot
(approach C) keeps the instance able to authenticate keys and resolve tiers throughout, and
instances reconnect automatically. On a fail-open response the headers carry placeholder values
(`Remaining` = limit, `Reset` = now + 60 s); the builder documents this.

**Redis down, intended behaviour (documented, NOT built) [decided]: pod-level counting.** When
Redis is unreachable each instance falls back to its own in-memory limiter, the Phase 1
implementation of the same algorithm, using the locally cached tier. The effective limit then
becomes up to N times the intended limit across N instances (each pod counts its own share of the
traffic), which is degraded but bounded, in contrast to fail-open which is unbounded. Open
questions for whenever it is built: dividing the limit by the instance count (needs to know N),
how and when to switch back and whether counters are reconciled, and flapping when Redis is
intermittently slow. This is why the Phase 1 in-memory implementations are kept rather than
deleted.

**Redis restart:** counters reset (NFR4: accepted); the mapping hash is reloaded by the seed step,
and instances re-sync it on their next periodic re-read.

**Instance dies:** the load balancer stops sending it traffic; no counter is lost because state is
in Redis. Other failure modes (clock skew, script contention, pub/sub loss) are covered by the
tests in §9.

## 8. Design

```
client -> [nginx :8080] -round robin-> [rate-limiter-service x3] --one EVAL per request--> [redis]
                                              |  \--pub/sub + periodic HGETALL (tier mapping)--/
                                              `--> [echo-backend]
Prometheus scrapes all 3 instances (DNS service discovery); Grafana as before.
```

- **Selection [call]:** `ratelimiter.store=memory|redis` (default `memory`) alongside the existing
  `ratelimiter.algorithm`. `redis` switches both the counters and the tier source; the file
  watcher is not started. Each Redis implementation is its own `@Component`
  (`RedisTokenBucketRateLimiter`, …) enabled by both properties; the builder picks the
  conditional mechanism (Spring's `@ConditionalOnProperty` cannot match two properties with
  different values on its own).
- **Counters:** one key per `(algorithm, apiKey)`: `rl:<algo>:<apiKey>` (a hash, or a `ZSET` for
  the log). Every write also sets `PEXPIRE` so idle keys evict themselves, which also fixes the
  "state maps never evict" limitation (SOLUTION.md §9) on the Redis side. Single-key scripts only,
  so the layout would also work on Redis Cluster.
- **Time [call]:** scripts read `redis.call('TIME')`, so instance clocks never matter. Scripts have
  an optional `now_ms` argument that production **never passes**; it exists so the equivalence
  tests (§9) can control time. This is a deliberate, minimal test seam, recorded here because the
  alternative (a Redis-time-only script) cannot be tested against `MutableClock`.
- **Same arithmetic as Phase 1** in the scripts: exact integer units (1 request = 60,000 units),
  strict "estimate including the request ≤ limit", same `Decision` field semantics per algorithm.
  Lua numbers are doubles, which are exact for integers below 2^53; the largest state value is
  `limit × 60,000 = 3.6×10^8`, well inside that. (The builder should state this bound in the code.)
- **Mapping [call]:** hash `rl:tiers` (field = API key, value = tier name). Change = `HSET` then
  `PUBLISH rl:tiers:changed`. A `set-tier.sh` helper does both. Initial load: a one-shot `redis-seed`
  Compose service loads `api-keys.yaml` / `api-keys-load.yaml` into the hash. Same validation
  rules as the Phase 1 file reader (reject whole bad input, keep the previous snapshot, mask keys
  in logs). Re-sync interval: 30 s [call].
- **Client [call]:** Lettuce via `spring-boot-starter-data-redis`, scripts via `RedisScript`
  (`EVALSHA` with automatic fallback). Command timeout 50 ms [call]; revisit with measurements.
  **Tests [call]:** the Lua scripts run against a real Redis through Testcontainers (a mock cannot
  check a script), so Docker must be running for `mvn test`; the in-memory tests stay Docker-free.
- **Topology [call]:** `docker compose up --scale rate-limiter-service=3`, nginx round-robin with
  Docker DNS re-resolution, Redis 256 MB limit, Prometheus `dns_sd_configs`. Per-instance CPU limit
  chosen from measurements; the three instances plus everything else must fit the machine.
- **Metrics:** decision latency timer now includes the Redis call (that is what NFR2 constrains),
  plus `ratelimiter.redis.errors`, and Redis-side cost read from `INFO commandstats` / `SLOWLOG`.

## 9. Verification

| Claim | How it is checked |
|---|---|
| One limit across instances | Integration test: 3 instances (or 3 Redis clients), one FREE key, requests spread round-robin → accepted count equals what a single in-memory limiter accepts. Per algorithm. |
| Redis port = Phase 1 semantics | Randomized equivalence test, same technique as Leaky vs Token Bucket: identical `Decision` records for the same sequence (time controlled via `now_ms`), per algorithm, against the in-memory implementation. |
| Atomicity under contention | 16 threads × 20,000 calls on one key → exactly `limit` accepts, per algorithm (as in Phase 1). |
| Mapping propagation | Change a tier → all instances see it within a bounded time; suppress pub/sub → seen within the re-sync interval; bad input rejected. |
| Redis down / up | Stop Redis: requests still served (fail open), error counter rises, latency bounded by the timeout; restart Redis: recovers without restarting instances; counters reset (NFR4). |
| NFR1 / NFR2 | `capacity.js` against the load balancer, warmed up, 3 instances; server-side p99 including the Redis call; each algorithm. |
| FR9 comparison in Redis | Per-script `usec_per_call`, Redis memory (`MEMORY USAGE`) vs the DESIGN.md §1 estimates, decisions/s, p99, all five. |
| Chaos | Kill one instance under load, kill Redis under load (feeds DESIGN.md §6 and §7). |

## 10. Order of work (one algorithm at a time [decided])

1. **Foundations:** Redis + seed + client + mapping source (approach C) + fail-open wrapper + nginx
   + 3 instances + Prometheus discovery. Verified with one trivial algorithm path before porting
   the rest.
2. **Fixed Window → Token Bucket → Sliding Window Log → Sliding Window Counter → Leaky Bucket**
   (Phase 1 order). Each: failing tests first, Lua script, equivalence test, cross-instance test,
   isolated and Docker measurements, commit.
3. Cross-instance load test and chaos tests, all five compared.
4. `SOLUTION.md` Phase 2 sections; `DESIGN.md` §2, §4, §6, §7 updated.

## 11. Calls left to the builder

Conditional-bean mechanism; Lua script layout and how `now_ms` is passed; exact Redis key names and
TTL values (TTL must exceed the longest state lifetime, a full window plus slack); header values on
a fail-open response; connection-pool sizing; how `redis-seed` is sequenced with instance startup.
None changes what is built.
