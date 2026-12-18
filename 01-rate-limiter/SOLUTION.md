# Solution — 01 Rate Limiter

> Status: **Phase 1 complete (single instance, in-memory). Phase 2 (Redis, multi-instance) pending.**
> Last updated 2026-12-18. Requirements: `PROBLEM.md` (locked). Reasoning before building: `DESIGN.md`.
> This document is the result: what was built, the arithmetic behind every sizing figure, and the
> measured data behind every comparison. Each number is marked **derived** (calculated from
> assumptions) or **measured** (observed on the rig described in §6.1).

---

## 1. Summary

A standalone, gateway-style rate limiter (Spring Boot 4.1.2, Java 25) in front of a stub echo
backend. Callers identify themselves with `X-API-Key`; each key maps to one of three tiers
(Free 60 / Standard 600 / Premium 6,000 requests per minute). Over-limit requests get `429` with
`Retry-After`; every response carries `X-RateLimit-Limit/Remaining/Reset`.

**All five algorithms from FR9 are implemented behind one interface and swapped with one config
line** (`ratelimiter.algorithm`): Fixed Window Counter, Sliding Window Log, Sliding Window Counter,
Token Bucket, Leaky Bucket.

| Requirement | Result | Evidence |
|---|---|---|
| NFR1: ~5,000 req/s, 1,000 keys | **Met at 2.0 CPUs** (all five algorithms sustained ~5,000 decisions/s; 4,675 for Leaky Bucket in one noisy run) | §6.4 |
| NFR2: decision p99 < 5 ms | **Met** (server-side p99 ≤ 1 ms in every Docker run; isolated p99 in nanoseconds–microseconds) | §6.2, §6.4 |
| FR9: five algorithms, same load | **Done**; isolated benchmark + memory test for all five, Docker capacity run for all five | §5, §6 |
| NFR5: Prometheus + Grafana | Done, with one cardinality caveat | §7 |
| NFR1/NFR2 in Redis mode, 3 instances | **Partly met**: 4,520–4,940 of 5,000 req/s served; decision p99 < 5 ms in 2 of 7 runs at 5,000/s and at 2,000/s (the tail is JVM-pause noise on a shared laptop); 0 failed requests | §10.7 |
| NFR3/FR7 phase 2: Redis, multi-instance | **Built and measured** (pod-level fallback not built) | §10 |

**Headline findings**
1. The algorithm is not the performance bottleneck: one decision costs ~0.04–0.06 µs, the gateway
   spends ~250–340 µs of CPU per proxied request. The algorithm is ~0.02% of the cost (§4.3).
2. The algorithms differ in **behaviour and memory**, not speed (§5): boundary burst, accuracy,
   and per-key state from 16 bytes to ~6.5 KB.
3. With Redis the limit is truly shared (60 accepted of 400 across 3 instances, against 180 in
   memory); one decision costs ~0.5–1 ms at the median and the Redis script itself 24–36 µs (§10).
   Seven of the problems in Phase 2 were found only by measuring, not by tests (§10.8).
4. A cold JVM at 1 CPU sustained ~1,065 req/s; the same JVM warm sustained ~4,256. Benchmarking a
   freshly started container measures JIT warm-up, not the system (§6.4).

---

## 2. Architecture

```
client --(X-API-Key)--> [rate-limiter-service :8080] --allowed--> [echo-backend :8081]
                              |   rejected -> 429 + Retry-After
                              |-- config/api-keys.yaml (key -> tier, hot-reloaded)
                              `-- /actuator/prometheus  <-- Prometheus (5s scrape) <-- Grafana
```

Two Spring Boot processes (Maven multi-module). Docker Compose runs both plus Prometheus and
Grafana with explicit CPU/memory limits: gateway 2.0 CPU / 512 MB, echo 0.5 CPU / 256 MB.

**Request path** (`GatewayController`): missing/unknown key → `401`; otherwise look up the tier,
call the limiter, record metrics, add the three `X-RateLimit-*` headers; if rejected return `429`
with `Retry-After`, else proxy to the backend and relay its response.

```java
Decision decision = rateLimiter.checkLimit(apiKey, tier);          // the only algorithm-specific call
...
if (!decision.allowed()) {
    rateLimitHeaders.add("Retry-After", String.valueOf(decision.retryAfterSeconds()));
    return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).headers(rateLimitHeaders).build();
}
ResponseEntity<byte[]> backendResponse = forward(request, body);
```

### 2.1 The swap seam

```java
public interface RateLimiter {
    Decision checkLimit(String apiKey, Tier tier);
}

public record Decision(boolean allowed, int limit, int remaining,
                       long resetEpochSeconds, long retryAfterSeconds) {}
```

Each algorithm is a Spring `@Component` guarded by
`@ConditionalOnProperty(name = "ratelimiter.algorithm", havingValue = "<name>")`, so exactly one is
live. Switch with `ratelimiter.algorithm` in `application.yml` or the env var
`RATELIMITER_ALGORITHM`. Valid values: `fixed-window`, `sliding-window-log`,
`sliding-window-counter`, `token-bucket` (default), `leaky-bucket`.

A `Clock` bean is injected into every algorithm, so tests move time by hand (`MutableClock`) and
never sleep.

### 2.2 Gateway details that were bugs first

- **Duplicated `Transfer-Encoding: chunked`.** Relaying the backend's framing headers made every
  `200` response malformed (curl exit 56). Found by the end-to-end run, pinned by a failing
  `GatewayControllerTest` first, fixed by dropping `Transfer-Encoding`, `Content-Length`,
  `Connection`, `Keep-Alive` from the relayed response (`SKIP_RESPONSE_HEADERS`).
- **Unknown keys never reach the limiter.** The `401` happens first. This is what bounds the
  per-key state maps (§9, item 6).

### 2.3 Config hot reload (FR7, phase 1)

`api-keys.yaml` maps key → tier and is reloaded by a filesystem watcher; tier limits are
constants in the `Tier` enum (per-client overrides are an explicit non-goal).

---

## 3. Common design rules (all five algorithms)

1. **One lock per key, no global lock.** Each key's state is an inner class whose `synchronized`
   monitor is the atomicity boundary. Keys never contend with each other; only concurrent callers
   of the *same* key serialize. State lives in a `ConcurrentHashMap<String, State>`.
2. **Read the clock inside the lock**, so a decision, its headers, and the state update all use one
   instant.
3. **Time only moves forward.** If NTP steps the clock back, the limiter ignores the step (`>`
   guard or `Math.max`) instead of minting a fresh quota.
4. **Exact integer arithmetic.** Where a fraction of a request matters (Token Bucket, Leaky Bucket,
   Sliding Window Counter) the state is scaled to integers (1 request = 60,000 units), so there is
   no `double` rounding at the decision boundary.
5. **Header semantics** (they differ per algorithm and are pinned by tests):
   `Remaining` = whole requests left; `Retry-After` = whole seconds until a request would be
   allowed, minimum 1; `Reset` = the instant the algorithm's state returns to "fresh"
   (§5 lists each meaning).
6. **Tier change keeps what was already accepted.** Behaviour on a downgrade differs and is
   documented per algorithm.

---

## 4. Capacity and resource calculations

### 4.1 Assumptions

| Assumption | Value | Source |
|---|---|---|
| Distinct API keys | 1,000 | NFR1 |
| Peak aggregate traffic | 5,000 req/s | NFR1 |
| Tier split | 700 Free / 200 Standard / 100 Premium | assumption (DESIGN.md §1); inverted-pyramid client base |
| Tier limits | 60 / 600 / 6,000 per minute | FR2 |
| Traffic distribution across keys | uniform in the load test | simplification: no hot keys |
| Decision type | every request needs exactly one decision, no read/write split | design |

### 4.2 Throughput and the accepted/rejected mix (derived)

```
per-key rate          = 5,000 req/s ÷ 1,000 keys        = 5 req/s  = 300 req/min per key

Free     (limit  60/min):  300 > 60   → steady state accepts 60/min  = 1 req/s per key
Standard (limit 600/min):  300 < 600  → accepts all                  = 5 req/s per key
Premium  (limit 6,000/min):300 < 6000 → accepts all                  = 5 req/s per key

accepted  = 700×1 + 200×5 + 100×5       = 700 + 1,000 + 500 = 2,200 req/s   (→ backend)
rejected  = 700×(5−1)                   = 2,800 req/s                       (→ 429, 56%)
total     = 2,200 + 2,800               = 5,000 req/s
```

So at the test load the backend sees 2,200 req/s and 56% of traffic is rejected: both the allow path
(proxy) and the reject path (cheap 429) are exercised.

**Sum of tier limits vs aggregate demand (derived):**
`700×60 + 200×600 + 100×6,000 = 762,000 req/min = 12,700 req/s`, which exceeds the 5,000 req/s
peak. That is expected: tier limits are per-client ceilings, not a traffic forecast. Per-key memory
is sized against the **worst case** (every key simultaneously at its own limit), because the limiter
exists to survive exactly that.

*Not re-measured in the final run:* the allowed/rejected split above is derived. The
`ratelimiter_requests_total{result}` counter in Prometheus verifies it.

### 4.3 CPU per request and headroom

```
CPU per request = (gateway CPU cores used) ÷ (requests/s)

measured, warm, 2.0 CPU limit, 5,000 req/s:
    125% … 168% across the five runs → 1.25 … 1.68 cores
    1.25 ÷ 5,000 = 0.25 ms         1.68 ÷ 5,000 = 0.34 ms     → 250 … 340 µs per request

measured, warm, 1.0 CPU limit:   4,256 decisions/s at 97% → 0.97 ÷ 4,256 = 0.23 ms
measured, cold, 1.0 CPU limit:   1,065 decisions/s at 100% → 0.94 ms   (JIT still compiling)

headroom at the 2.0 CPU limit (derived, assumes CPU cost scales linearly with load):
    saturation ≈ 2.0 ÷ 0.34 ms = 5,900 req/s   to   2.0 ÷ 0.25 ms = 8,000 req/s
    i.e. 1.2×–1.6× the NFR1 peak, NOT a measured maximum.
```

The five per-run CPU figures are noise-dominated (the rig was under heavy load, §6.4): the spread
does not track algorithm cost, so treat 250–340 µs as the per-request range, not as a ranking.

**Decision cost vs request cost (derived from §6.2):**
single-thread throughput 17.1M–23.0M decisions/s → 1 ÷ 23.0M = 43 ns … 1 ÷ 17.1M = 58 ns.
`0.05 µs ÷ 250 µs ≈ 0.02%` of the per-request cost.

### 4.4 Concurrency (Little's law, derived)

`in-flight requests L = λ × W`.
At λ = 5,000 req/s and a measured k6 p50 of 1 ms: `L = 5,000 × 0.001 = 5`.
At a p99 of 20 ms (the 4-CPU run): `L = 5,000 × 0.020 = 100`.
Spring Boot's default Tomcat pool is 200 threads, so the pool is not the limit at these latencies.

### 4.5 Memory (per-key state)

Worst case = every key holds as much state as its tier permits.

| Algorithm | State per key | 1,000-key total (derived) | Measured |
|---|---|---|---|
| Fixed Window | `startMillis` + `count` (16 B payload) | ~180 KB incl. object + map overhead | below noise floor |
| Token Bucket | `units` + `lastRefill` + flag | ~180 KB | below noise floor |
| Leaky Bucket | `level` + `lastLeak` + flag | ~180 KB | below noise floor (−5 KB) |
| Sliding Window Counter | `current` + `previous` + 2 longs (24 B payload) | ~190 KB | below noise floor |
| **Sliding Window Log** | up to `limit` timestamps × 8 B (`long[]` ring) | **6.1 MB** | **6.3–6.5 MB** (≈6.5 KB/key) |

Sliding Window Log arithmetic: worst-case live entries = `700×60 + 200×600 + 100×6,000 = 762,000`;
`762,000 × 8 B = 6.1 MB`. A boxed `Deque<Long>` would cost ~32 B per entry:
`762,000 × 32 B ≈ 24.4 MB` (4× more), which is why the implementation uses a primitive ring.
The measured 6.3–6.5 MB matches the estimate within ~7%.

*Honesty note:* the four small algorithms retain too little heap to measure with a heap-delta
method (the readings came out slightly negative); their figures above are estimates, not
measurements.

**Phase 2 (Redis), estimated, not built:** O(1) algorithms ≈ 100–130 KB; Sliding Window Log
≈ `762,000 × ~90 B ≈ 68.6 MB` (skiplist-encoded `ZSET`).

**Container sizing:** the gateway's 512 MB limit held in every run, with `docker stats` showing
~480–500 MiB used (this includes non-heap and page cache; JVM heap in use was ~80–100 MB). The
margin is thin; see §9.

### 4.6 Bandwidth

A rate-limit decision adds three small response headers. At 5,000 req/s this is noise and is not
sized further.

---

## 5. The five algorithms

### 5.1 The guarantee each one actually gives

"At most N requests per minute" can be read as "in any 60-second span". Measured against that
definition:

| Algorithm | Max requests in any 60 s span | Shortest burst |
|---|---|---|
| Fixed Window | up to **2×N** — N at the end of one window + N at the start of the next, **within ~1 ms** | 2N instantly |
| Token Bucket / Leaky Bucket | up to **~2×N** — N from a full bucket + N refilled during the span (e.g. 60 at once, then 1/s for 59 s = 119 in <60 s) | **N** instantly, then smoothed |
| Sliding Window Counter | up to **~1.5×N** (tested); under-admits when the previous window was front-loaded | smoothed |
| Sliding Window Log | **exactly N** | N |

Token and Leaky Bucket enforce a *rate* (N/min sustained) plus a *burst* allowance (N), which is a
different contract from "N per any minute". They never emit more than N instantly, but over a full
minute they can emit nearly twice N. That is by design, not a defect, and it matters when choosing.

### 5.2 Fixed Window Counter — `fixed-window`

One counter per key per epoch-aligned 60 s window; the counter resets lazily when a later window
begins.

```java
long now = clock.millis();                                    // inside the lock
long currentStart = now - Math.floorMod(now, WINDOW_MILLIS);
if (currentStart > startMillis) { startMillis = currentStart; count = 0; }   // ">" not "!=" : clock-step safe
boolean allowed = count < limit;
if (allowed) count++;
```

- `Remaining` = `limit − count`; `Reset` = window end; `Retry-After` = time to window end.
- **Pros:** simplest; fastest (22.9M decisions/s single-thread, measured); 16 B of state; trivially
  portable to Redis (`INCR` + `EXPIRE`).
- **Cons:** the 2× boundary burst (60 at 12:00:59.999 + 60 at 12:01:00.000 = 120 in 1 ms).
- **Tier downgrade:** the counter keeps its value; the new limit applies immediately.

### 5.3 Token Bucket — `token-bucket` (default)

A bucket of capacity `limit` tokens; each request costs one; tokens refill continuously at
`limit/60 s`. A new key starts full. No timer: refill is computed lazily from elapsed time.

```java
// 1 token = 60,000 units; refill per ms = limit units; capacity = limit * 60,000
long elapsed = Math.max(0, now - lastRefillMillis);
lastRefillMillis = Math.max(lastRefillMillis, now);
units = Math.min(capacity, units + elapsed * limit);          // min() caps an idle bucket and trims a downgrade
boolean allowed = units >= UNITS_PER_TOKEN;
if (allowed) units -= UNITS_PER_TOKEN;
```

- `Remaining` = whole tokens; `Reset` = when the bucket is full again; `Retry-After` = time to
  one token (min 1 s).
- **Pros:** no boundary artefact; allows a legitimate burst of `limit` then smooths; 16 B of state;
  idle keys accumulate nothing beyond capacity; exact integer math.
- **Cons:** "N per minute" is not a hard cap over a span (§5.1, up to ~2N); a fresh key can spend
  its whole quota at once.
- **Tier downgrade:** spare credit is trimmed to the new capacity (`min`), so a downgraded key can
  still spend up to the new limit immediately.

### 5.4 Leaky Bucket (meter) — `leaky-bucket`

A bucket holding up to `limit` requests that leaks at `limit/60 s`. An accepted request pours one
in; a request that would overflow is rejected and pours nothing.

```java
long elapsed = Math.max(0, now - lastLeakMillis);
lastLeakMillis = Math.max(lastLeakMillis, now);
level = Math.max(0, level - elapsed * limit);
boolean allowed = level + UNITS_PER_REQUEST <= capacity;
if (allowed) level += UNITS_PER_REQUEST;
```

- **This is the meter form** (allow/reject). The other form — a queue drained at a fixed rate to
  *shape* output — needs the gateway to hold requests and is not expressible through `Decision`
  (there is no "allowed, after N ms"). It was deliberately not built.
- **As a meter it is the mirror image of Token Bucket** (`level = capacity − tokens`) and makes
  identical decisions: pinned by a 200,000-step randomized test comparing full `Decision` records
  (headers included) for 6 keys across all tiers.
- **The one real difference is a tier downgrade.** Token Bucket trims spare credit; Leaky Bucket
  keeps the water in. A key holding 100 requests in a 600-bucket, downgraded to a 60-bucket, is
  *rejected* until it has leaked below the new line. Stricter, and consistent with "a tier change
  never forgets what was accepted".
- **Pros/cons:** same as Token Bucket; speed and memory identical (§6).

### 5.5 Sliding Window Log — `sliding-window-log`

Each key keeps the timestamp of every *accepted* request in the last 60 s in a primitive `long[]`
ring buffer (grows by doubling from 16 up to `limit`).

```java
long now = Math.max(clock.millis(), lastMillis);             // ring must stay sorted
long cutoff = now - WINDOW_MILLIS;
while (size > 0 && ring[head] <= cutoff) { head = (head + 1) % ring.length; size--; }
boolean allowed = size < limit;
if (allowed) { ensureRoomForOneMore(limit); ring[(head + size) % ring.length] = now; size++; }
long expiresMillis = ring[head] + WINDOW_MILLIS;             // when the oldest counted request leaves
```

- `Retry-After` = until the oldest counted request expires; `Reset` likewise.
- Rejected requests are not logged, so a client hammering past its limit cannot grow its own log.
- **Pros:** the exact definition of "N in any 60 s"; no boundary burst, no approximation. Verified
  against an `ArrayDeque` reference model over 200,000 random steps.
- **Cons:** memory is O(limit) per key — ~6.5 KB/key worst case measured (vs 16–24 B), 6.3–6.5 MB
  total here; slowest single-thread (16.8M–17.5M decisions/s); in Redis it becomes a `ZSET` with
  O(log n) prune/add (~68.6 MB estimated).
- **Tier downgrade:** keeps its log; rejected while `size > limit` until entries age out.

### 5.6 Sliding Window Counter — `sliding-window-counter`

Fixed Window's two counters plus a weighted estimate of the trailing minute:

```
estimate = previous × (share of previous window still inside the last 60 s) + current
```

```java
// usage is scaled by W = 60,000 so fractions of a request are exact integers
long usage = previous * (W - elapsed) + current * W;
long capacity = limit * W;
boolean allowed = usage + W <= capacity;     // does the estimate INCLUDING this request still fit?
```

The strict rule ("estimate including the request ≤ limit") means a key is never over its limit by
its own estimate. `Retry-After` has two regimes: blocked only by the previous window (wait for its
weight to decay) versus the current window itself full (wait for it to end, then for the decay).
`Reset` = two window-starts out at most.

- **Pros:** O(1) state (24 B payload); removes the Fixed Window boundary burst; speed in the
  Token Bucket class (19.1M decisions/s).
- **Cons:** it is an approximation that assumes the previous window's requests were evenly spread.
  - Accuracy under uniform overload (300,000 random requests): admitted **58,443 vs 58,800** for
    the exact log — **0.61%** apart (the test fails if >5%).
  - **Over-admits** when the previous window was back-loaded: 60 requests at T0+59 s, then at
    T0+90 s the exact log rejects while this admits 30 more → **90 requests in 60 s = 1.5×N**
    (tested). I have not searched for a worse case.
  - **Under-admits** when the previous window was front-loaded.
- **Tier downgrade:** counts continue; the new limit applies immediately.

### 5.7 Comparison

| | Fixed Window | Token Bucket | Leaky Bucket (meter) | Sliding Window Counter | Sliding Window Log |
|---|---|---|---|---|---|
| Max in any 60 s | 2N | ~2N | ~2N | ~1.5N | **N** |
| Burst instantly | 2N | N | N | smoothed | N |
| State per key | 16 B | 16 B | 16 B | 24 B | up to 8 B × limit |
| Memory, 1,000 keys | ~180 KB | ~180 KB | ~180 KB | ~190 KB | **6.3–6.5 MB** (measured) |
| 1-thread decisions/s | **22.9–23.1M** | 19.5–20.0M | 19.4–19.5M | 19.1–19.2M | 16.8–17.5M |
| 10-thread decisions/s | 12.7–12.9M | 12.5–12.7M | 12.6M | 12.6–12.8M | 12.4–12.5M |
| Redis port (phase 2) | `INCR`+`EXPIRE`, easiest | Lua, O(1) | Lua, O(1) | Lua, O(1) | Lua + `ZSET`, O(log n) |
| Exactness | boundary 2× | rate + burst | rate + burst | approximate | exact |

### 5.8 Recommendation

> *Mentor's recommendation from the data; the decision and the reasoning in `DESIGN.md` §5 are the
> course owner's to finalize.*

Speed cannot decide this: every algorithm is ≥12M decisions/s at 10 threads against a 5,000 req/s
requirement (≥2,400× headroom).

- **Ship Token Bucket (the current default)** if the contract is a *rate with a bounded burst*,
  which is how most API products describe limits. It is O(1) in memory, trivially atomic in a Lua
  script, and has no boundary artefact.
- **Ship Sliding Window Counter** if the contract must read as "about N in any minute" with the
  tightest O(1) state and a 1.5N worst case is acceptable.
- **Ship Sliding Window Log** only if "exactly N in any 60 s" is a hard requirement. At 1,000 keys
  the 6.5 MB in phase 1 is irrelevant; in Redis (≈69 MB, O(log n) scripts) it is the one that costs.
- **Do not ship Fixed Window** for anything abuse-sensitive: the 2× burst in ~1 ms is the exact
  behaviour a rate limiter exists to prevent.
- Leaky Bucket as a meter adds nothing over Token Bucket; its value is the shaper form, which
  needs a delaying gateway.

---

## 6. Measurement

### 6.1 Rig (what the numbers were measured on)

MacBook, Docker VM with 10 CPUs and ~8 GB. k6, Prometheus, Grafana, the gateway and the echo
backend all share that one machine, so heavy tests are partly limited by the rig itself (k6 used
more than a full core at 5,000 req/s; the host load average reached ~15 during the Docker runs).
Gateway container: 2.0 CPU / 512 MB. Echo: 0.5 CPU / 256 MB (2 CPU for the scaling experiment).
Java 25, Spring Boot 4.1.2.

### 6.2 Isolated decision benchmark (measured)

`LimiterBenchmarkTest` (opt-in `-Dbench=<algo>`): a hand-rolled harness, not JMH. 1,000 keys
(700/200/100), uniform random key per call, 1 / 4 / 10 threads, ~4 s each.

*Why a sped-up clock:* in real time a key exhausts its quota within a fraction of a second and the
rest of the run measures only the reject path. A `SpedUpClock` (scale 12,000) maps the ~60k real
calls/key/s onto ~5 virtual req/s per key (NFR1), so quotas refill and both allow and reject paths
run. The share of allowed calls varies with thread count (≈72% at 1 thread, ≈93% at 10), so compare
algorithms **at the same thread count**, not across thread counts.

Decisions/sec, two runs each, all five measured in one session:

| threads | Fixed Window | Token Bucket | Leaky Bucket | Sliding Window Counter | Sliding Window Log |
|---|---|---|---|---|---|
| 1 | 22.9M / 23.1M | 19.5M / 20.0M | 19.5M / 19.4M | 19.1M / 19.2M | 17.5M / 16.8M |
| 4 | 18.6M / 18.0M | 18.1M / 17.7M | 17.9M / 18.3M | 18.6M / 17.7M | 17.5M / 18.4M |
| 10 | 12.9M / 12.7M | 12.7M / 12.5M | 12.6M / 12.6M | 12.8M / 12.6M | 12.4M / 12.5M |

Decision latency p99 (ns, run 1): 1 thread 167 / 167 / 167 / 167 / 209; 4 threads 791 / 791 / 791 /
750 / 792; 10 threads 2,291 / 2,417 / 2,417 / 2,333 / 2,458 (same column order).

Reading it: at 1 thread the ordering Fixed Window > {Token, Leaky, Counter} > Log is real (the
two-run spreads do not overlap). At 4 and 10 threads all five are within noise. Absolute numbers
drift between sessions (the same Fixed Window code measured ~21M and ~16M at 4 threads in
different sessions), so compare only within one table.

### 6.3 Memory test (measured)

`LimiterMemoryTest` (opt-in `-Dmem=<algo>`): 1,000 keys each sent exactly their tier limit (762,000
accepted requests), forced GCs, retained-heap delta. Sliding Window Log: 6.3–6.5 MB. The other four
produce slightly negative deltas (below the method's noise floor), so their figures in §4.5 are
estimates.

### 6.4 Docker end-to-end capacity (measured)

Test: `load-test/capacity.js`, 1,000 keys, `ramping-arrival-rate` to 5,000 req/s: 15 s ramp, 45 s
warm-up, 60 s steady. Decision latency and decisions/s are read server-side from Prometheus over
the last 45 s of the steady stage; gateway CPU is the average of 4 `docker stats` samples in that
window.

**(a) CPU scaling and the cold-JVM effect** (token-bucket):

| run | gateway CPUs | decisions/s | gateway CPU used | CPU / request | k6 p50 / p99 |
|---|---|---|---|---|---|
| cold JVM (fresh container) | 1 | 1,065 | 100% | 0.94 ms | 1.6 s / 5.8 s |
| warm JVM | 1 | 4,256 | 97% | 0.23 ms | 321 ms / 684 ms |
| warm JVM | 2 | 5,000 | 168% | 0.34 ms | 1 ms / 211 ms |
| warm JVM | 4 | 4,996 | 141% | 0.28 ms | 1 ms / 19 ms |

The cold run was a freshly started container measured from its first seconds: at 1 CPU the JIT
compiler threads compete with request handling for the one core, so the JVM never reached steady
state. **Every Docker run before the warm-up stage was added suffered this**, including the earlier
Token Bucket vs Sliding Window Log comparison (a 7–9% gap that did not reproduce, §6.4b). The
4-CPU run mostly shows the rig's limit: the gateway needed only 141% and k6 was near a full core.
Warm-JVM GC share was 16% at 1 CPU and 2–3% at 2–4 CPUs (Serial GC at 1 CPU).

**(b) All five algorithms, 2.0 CPU, warm** (fresh container each, `API_KEYS_FILE=api-keys-load.yaml`):

| algorithm | decisions/s | gateway CPU (avg of 4) | decision p50 / p99 | GC share |
|---|---|---|---|---|
| Fixed Window | 5,000 | 125% | ≤ 1 ms | 2.3% |
| Token Bucket | 5,000 | 147% | ≤ 1 ms | 2.8% |
| Leaky Bucket | 4,675 | 159% | ≤ 1 ms | 4.1% |
| Sliding Window Counter | 5,000 | 168% | ≤ 1 ms | 4.1% |
| Sliding Window Log | 4,981 | 142% | ≤ 1 ms | 5.2% |

The "≤ 1 ms" is the lowest histogram bucket edge: p50 was 0.5 ms and p99 0.99 ms, i.e. at the
bucket boundary, so the resolution here is 1 ms. The isolated benchmark (§6.2) is the instrument for
sub-millisecond differences.

Caveats, stated plainly:
- The CPU column is noise, not algorithm cost: Sliding Window Counter is highest while Sliding
  Window Log is lower than Token Bucket, the reverse of the isolated ranking.
- Leaky Bucket's 4,675 is unexplained and was not repeated. Its code is the mirror of Token
  Bucket's, which reached 5,000.
- k6 reported 75k–100k dropped iterations per run: k6 itself could not always start requests on
  time on this one machine. Trust the server-side steady-state rate.
- Each algorithm was run once in this configuration.

### 6.5 NFR check

| NFR | Target | Result |
|---|---|---|
| NFR1 throughput | 5,000 req/s | ~5,000 decisions/s sustained at 2.0 CPU, warm (§6.4); ~4,250 at 1.0 CPU warm |
| NFR2 decision p99 | < 5 ms | ≤ 1 ms server-side in every Docker run; 99.96–99.97% of decisions < 5 ms in earlier runs |

---

## 7. Observability (NFR5)

- `ratelimiter.decision.latency` (Micrometer `Timer`, tag `tier`) with histogram buckets
  `1,2,5,10,25 ms` (`management.metrics.distribution.slo`) so `histogram_quantile` yields p99 and
  5 ms is an explicit bucket edge.
- `ratelimiter.requests` counter tagged `result` (allowed/rejected), `tier`, `key`.
- Prometheus scrapes `/actuator/prometheus` every 5 s; a Grafana dashboard (4 panels) is
  provisioned from `observability/grafana/dashboards/rate-limiter.json` via a read-only mount.
- **Caveat:** the `key` label is the raw API key. That is one series per key (1,000 here) and the
  keys are secrets that end up in metrics and Grafana. Fix: label by tier only, or hash the key
  (§9).

---

## 8. Correctness evidence

80 tests run, 2 opt-in (benchmark and memory) skipped, all green.

| Suite | Tests | What it pins |
|---|---|---|
| Fixed Window | 10 | window reset, boundary, clock stepping back, concurrency, wiring |
| Token Bucket | 13 | burst, continuous refill, partial refill kept, idle cap, tier downgrade, concurrency |
| Sliding Window Log | 14 | exact expiry, growth, rejected not logged, 200k-step reference-model equivalence |
| Sliding Window Counter | 16 | hand-computed estimates and `Retry-After`, accuracy vs the exact log, the 1.5× over-admission |
| Leaky Bucket | 15 | leak, downgrade, 200k-step equivalence with Token Bucket |
| Key registry (hot reload) | 10 | a bad edit (unknown tier, malformed YAML, missing tier, numeric key, list root, missing file) keeps the previous mapping, one bad entry rejects the whole file, a later good edit is applied |
| Gateway | 1 | backend framing headers are not relayed (the `Transfer-Encoding` bug) |
| Context | 1 | the application context loads |

Concurrency tests hammer one key with 16 threads × 20,000 calls over 20 rounds and require exactly
`limit` accepts. Writing each suite first against a throwing stub and watching it fail (14–15
errors) before implementing was the working method.

---

## 9. Known limitations and open items

1. ~~`ApiKeyRegistry.reload()` caught only `IOException`, so a typo such as `FREEE` killed the
   watcher thread and silently stopped hot reload.~~ **Fixed.** The file is now validated in full
   first; any problem keeps the previous mapping, logs why (keys masked to a 4-character prefix),
   and the next good edit applies. Still open around it: an editor that truncates before writing
   can briefly present an empty file, which is treated as a valid empty mapping and would reject
   every key until the write completes; and a bad file at *startup* leaves an empty mapping
   (every request `401`) instead of failing fast.
2. No connect or read timeouts on the backend call; a slow backend ties up gateway threads.
3. `RestClient.uri(String)` double-encodes the request URL.
4. Raw API keys are a Prometheus label (§7).
5. Container memory sits at ~480–500 MiB of 512 MiB; the margin is thin.
6. State maps never evict (in-memory store only). Safe today because unknown keys get `401` before
   the limiter. The Redis store has TTLs (§10.3).
7. The CPU split inside the gateway's ~250–340 µs per request has not been profiled (a JFR profile
   was planned).
8. `.idea/misc.xml` references a `homebrew-24` JDK.
9. `DESIGN.md` §5–7 are still to be written by the course owner.

---

## 10. Phase 2 — Redis, multiple instances

**Status:** built and measured on the rig in §6.1: one laptop, whose Docker VM has 10 CPUs shared by
every container (3 gateways, nginx, backend, Redis, Prometheus, Grafana); k6 runs on the host. **Not built:** the
pod-level fallback when Redis is down (documented in `DESIGN.md` §6; the interim policy is fail open).

### 10.1 Why Redis at all (measured)

Three in-memory instances behind nginx, one FREE key (limit 60/min), 400 requests:

| Counters | Accepted | Why |
|---|---|---|
| per instance, in memory | **180** (3 × 60) | each instance counts only what it saw |
| shared in Redis | **60** (all five algorithms) | one atomic decision per request |

Sticky routing would also give 60, but only until an instance dies (its keys re-route and restart
at zero) and it needs a stateful load balancer. Redis keeps the instances stateless.

### 10.2 Topology

```
k6 ──> nginx (2 workers, round-robin, 1 s connect timeout, retries 3)
          ├─> rate-limiter-service ×N (2 CPU, 1 GiB, G1) ─┬─> echo-backend
          │                                              └─> Redis 7 (no persistence)
          └─ Prometheus finds the N instances by DNS (dns_sd_configs, refresh 5 s)
```

* `REPLICAS=N docker compose up -d` scales the gateways; nginx re-resolves the name every 5 s.
* Redis holds two kinds of data: counters `rl:<algorithm>:<apiKey>` (TTL 120 s, 180 s for
  Sliding Window Counter) and the mapping hash `rl:tiers` with pub/sub channel `rl:tiers:changed`.
* Selection: `ratelimiter.store=memory|redis` and `ratelimiter.algorithm=<name>`, both matched by
  `@ConditionalOnLimiter(store, algorithm)`.

### 10.3 One atomic Lua script per decision

Every decision is one `EVALSHA`, one round trip, atomic because Redis runs scripts on a single
thread. A client-side read-modify-write would race across instances; a `WATCH/MULTI` retry loop
needs ≥2 round trips and retries under contention (not measured here; the argument is structural).

```lua
-- fixed-window.lua (complete; the other four follow the same shape)
local limit = tonumber(ARGV[1]); local ttl = tonumber(ARGV[2]); local now = tonumber(ARGV[3])
if now == nil then local t = redis.call('TIME'); now = t[1]*1000 + math.floor(t[2]/1000) end
local WINDOW = 60000
local currentStart = now - (now % WINDOW)
local state = redis.call('HMGET', KEYS[1], 'start', 'count')
local start = tonumber(state[1]) or 0; local count = tonumber(state[2]) or 0
if currentStart > start then start = currentStart; count = 0 end
local allowed = count < limit
if allowed then count = count + 1 end
redis.call('HSET', KEYS[1], 'start', start, 'count', count)
redis.call('PEXPIRE', KEYS[1], ttl)
...
return {allowed and 1 or 0, limit, remaining, math.floor(windowEnd / 1000), retryAfter}
```

* **Time comes from Redis `TIME`**, so instances with skewed clocks agree on the window. `ARGV[3]`
  is a test seam only; production never passes it.
* The arithmetic is the Phase 1 integer arithmetic ported line for line. Lua numbers are doubles,
  exact for integers below 2^53; the largest value is `limit × 60,000 × 60,000 ≈ 2.2·10^13`.
* **State and TTL:**

| Algorithm | Redis type | Fields / members | TTL | Why that TTL |
|---|---|---|---|---|
| Fixed Window | hash | `start`, `count` | 120 s | an expired key = a fresh window |
| Token Bucket | hash | `units`, `last` | 120 s | idle for 60 s = full bucket = never seen |
| Leaky Bucket | hash | `level`, `last` | 120 s | idle for 60 s = empty = never seen |
| Sliding Window Counter | hash | `start`, `current`, `previous`, `last` | 180 s | a count still weighs for up to 120 s |
| Sliding Window Log | sorted set | member `<ms>-<size>`, score = ms | 120 s | entries live 60 s |

TTL also fixes Phase 1's never-evicting maps (§9 item 6) on the Redis side.

### 10.4 Key→tier mapping (FR7, phase 2) — approach C

Alternatives considered:

| | Lookup | Redis down | Change latency | Verdict |
|---|---|---|---|---|
| A. read `rl:tiers` per request | +1 round trip every request | cannot authenticate: **outage** | immediate | rejected: doubles Redis load |
| B. local cache with TTL | cache hit free | stale until TTL | up to TTL | acceptable, but slow change |
| **C. local snapshot + pub/sub + 30 s resync** | in-memory map | keeps serving the snapshot | pub/sub: ~immediate; missed message: ≤30 s | **chosen** |

Measured: `redis/set-tier.sh key-free-1 PREMIUM` changed the limit header (60 → 6,000) on every
instance within 1 s. Resync is all-or-nothing (one bad entry keeps the old snapshot).

**Found by the restart chaos test, fixed:** a Redis that restarts without persistence returns an
*empty* `rl:tiers`. The first version accepted that as "no keys", so every request got `401` until
someone reseeded: the counters failed open but the mapping failed closed, so losing Redis was a
full outage. An emptied hash is now treated as data loss and the previous snapshot is kept
(`RedisTierLookupTest.aHashThatBecomesEmptyIsTreatedAsLostDataAndTheSnapshotIsKept`).

### 10.5 Correctness evidence

* **Equivalence:** a shared contract test drives each Redis limiter and its Phase 1 twin with the
  same 20,000 random steps (6 keys, random tiers, random time gaps) and requires identical
  `Decision`s. A second test alternates two Redis-backed instances over one Redis against one
  in-memory limiter: identical again.
* **Atomicity:** 16 threads × 2,000 calls × 20 rounds on one frozen-time key accept exactly 60.
* **The test can fail:** changing `count < limit` to `count <= limit` in the Fixed Window script
  failed 4 of 7 tests (61 accepted instead of 60; divergence at step 2,082).
* **End to end:** 3 instances behind nginx, one FREE key, 400 requests → exactly 60 `200`s, for
  every algorithm.
* **A bug only the real application showed:** Spring Boot's own `RedisMessageListenerContainer`
  clashed with mine (two beans, ambiguous injection), so every instance failed to start. The
  narrower wiring tests built their own contexts and could not see it; `RedisModeApplicationTest`
  boots the real app in Redis mode and now pins it.

### 10.6 Memory in Redis (measured vs §4.5 estimate)

Worst case from DESIGN.md §1: 1,000 keys each at their limit (700 FREE, 200 STANDARD, 100
PREMIUM) = 762,000 accepted requests held at one instant (`RedisMemoryTest`, `INFO memory`).

| Algorithm | `used_memory` delta, 1,000 keys | per key | `MEMORY USAGE` FREE / STANDARD / PREMIUM |
|---|---|---|---|
| Fixed Window | 246 KB | ~252 B | 104 / 112 / 112 B |
| Token Bucket | 239 KB | ~245 B | 96 / 104 / 104 B |
| Leaky Bucket | 247 KB | ~253 B | 104 / 112 / 112 B |
| Sliding Window Counter | 282 KB | ~290 B | 144 / 144 / 160 B |
| **Sliding Window Log** | **76.5 MB** | **~78 KB** | 1.9 KB / 71.7 KB / **632.8 KB** |

The O(1) algorithms cost ~250–290 B/key, so the whole 1,000-key set fits in a quarter of a
megabyte. The Log's DESIGN.md §1 estimate was ~68.6 MB; measured is 76.5 MB, **+11 %**. One
PREMIUM key costs 633 KB in the Log, and that is the price of its exactness.

### 10.7 Load: 5,000 req/s, 3 instances (measured)

**Setup.** k6 `capacity.js`: 1,000 keys (700/200/100), uniform; ramp 15 s, warm-up 45 s, steady
60 s. Every number below is read over the **last 45 s of the steady stage**. Final stack: 3
gateways × 2.0 CPU / 1 GiB (G1 GC), nginx 2 workers / 2 CPU, echo-backend 1 CPU / 512 MiB, Redis
1 CPU. `decisions/s` is the gateways' own counter, so it counts only requests that reached them.

| Algorithm | decisions/s (of 5,000) | decision p50 | decision p99 | decision mean | Redis `evalsha` µs/call | Redis errors in steady 45 s | k6 dropped |
|---|---|---|---|---|---|---|---|
| Fixed Window (run 1) | 4,523 | 0.95 ms | **189 ms** | 13.3 ms | 26.3 | **3,394** | 36,244 |
| Fixed Window (run 2) | 4,753 | 0.65 ms | 11.0 ms | 1.10 ms | 24.2 | 0 | 4,572 |
| Token Bucket (run 1) | 4,940 | 0.92 ms | 64.5 ms | 3.57 ms | 27.9 | 522 | 49,246 |
| Token Bucket (run 2) | 4,680 | 0.60 ms | 9.0 ms | 1.00 ms | 26.1 | 72 | 6,849 |
| Leaky Bucket | 4,725 | 0.56 ms | 3.5 ms | 0.65 ms | 25.7 | 0 | 2,819 |
| Sliding Window Counter | 4,773 | 0.71 ms | 11.2 ms | 1.27 ms | 28.0 | 0 | 7,668 |
| Sliding Window Log | 4,684 | 0.55 ms | **2.9 ms** | 0.59 ms | **35.7** | 0 | 2,747 |
| *Token Bucket at 2,000 req/s* | *1,917* | *0.51 ms* | *1.3 ms* | *0.36 ms* | *30.5* | *0* | *8* |

k6's end-to-end time (client → nginx → gateway → Redis → backend → back), whole 120 s including the
cold-JVM ramp, so it **overstates** steady state: median 2.5–3.6 ms for every algorithm; mean
14–42 ms; p95 59–250 ms.

**What the numbers say:**

1. **The Redis call is cheap and algorithm-independent.** Script time is 24–36 µs per call. The
   Log is ~35 % slower (35.7 µs vs ~26 µs: sorted-set prune + insert) but still ~0.03 ms. At 4.7k
   decisions/s Redis used 28–34 % of one core. Derived ceiling: 1 / 27 µs ≈ 37k scripts/s of pure
   script time; measured CPU suggests ~12–15k/s including network I/O (extrapolated, not tested).
2. **A decision costs ~0.5–1 ms at the median** (one local-network round trip plus the Spring/Tomcat
   path), against 43–58 ns for the in-memory decision in §6.2. Redis added roughly 0.5 ms.
3. **The tail is not the algorithm.** Fixed Window ran twice with p99 189 ms and 11 ms; Token
   Bucket 64 ms and 9 ms. Same code, same stack. The same Token Bucket stack at 2,000 req/s has p99
   1.3 ms and **zero** errors. The tail appears when the offered load nears what a laptop can
   serve and then comes from JVM pauses: the worst steady-state GC pause was 0.08–0.28 s, and any
   pause over the 50 ms Redis timeout fails every in-flight command on that instance open. Do not
   rank the algorithms by the table's p99 column.
4. **NFR1 (5,000 req/s) is not cleanly met on this rig.** The stack served 4,520–4,940
   decisions/s (90–99 % of target) and k6 dropped 0.5–9 % of arrivals; every gateway ran at
   130–140 % of its 2-CPU limit with nginx at ~80 % of a core. **NFR2 (p99 < 5 ms) held in 2 of the 7
   runs at 5,000/s (Leaky Bucket, Sliding Window Log) and in the 2,000/s run.** Every dropped request is a *client-side* miss; no
   request failed (k6 failure rate 0.000 in every run).
5. **Fail-open has a visible price.** A run with 3,394 errors in the steady window let those ~3.4k
   requests through unchecked (1.7 % of that window's ~204k decisions); `allowed/s` is inflated by
   exactly that. This is the interim policy's cost, and why the pod-level fallback is on the list.

### 10.8 What the measuring found (bugs and settings, in the order they were hit)

None of these show up in a unit test; each took a run to find.

| # | Symptom | Cause | Fix |
|---|---|---|---|
| 1 | 60 % of requests failed, 320k dropped, every service idle | nginx default `worker_connections 512` vs 1,500 client sockets; requests stalled to k6's 30 s timeout | `worker_connections 8192`, buffered access log |
| 2 | nginx pinned at ~97 % with a 2-CPU limit | `worker_processes` defaults to 1: one process = one core | `worker_processes 2` |
| 3 | 1,193 decisions/s, echo-backend at 99 % CPU, 255.9/256 MiB | backend heap pinned at its memory limit after 7 h uptime: GC thrash | 512 MiB, recreated |
| 4 | Redis timeouts in bursts of 130–200/s, worst GC pause 276 ms | container < ~1.8 GB makes the JVM choose **SerialGC** with a ~128 MB heap | `JAVA_TOOL_OPTIONS=-XX:+UseG1GC -XX:MaxRAMPercentage=50 -XX:MaxGCPauseMillis=20`, 1 GiB |
| 5 | killing one instance cut throughput by a third for the whole outage | a dead container's address goes silent, so nginx's default 60 s connect timeout parks each request sent to it | `proxy_connect_timeout 1s`, `proxy_next_upstream error timeout` (tries 3) |
| 6 | Redis "restart" kept all data | the image's anonymous `/data` volume reloaded an old `dump.rdb` | `--save "" --appendonly no`, and `up -V` |
| 7 | after Redis restart every key got `401` | empty mapping hash accepted as "no keys" | keep the snapshot when the hash empties (§10.4) |

Items 1–3 are rig limits, not design limits: they are the load balancer and backend running out
before the gateways did. Items 4 and 5 change the recommended deployment; 6 and 7 are behaviours.
The G1 setting did not remove the tail (§10.7 point 3); it is a mitigation, not a cure.

### 10.9 Chaos (measured, 2,000 req/s, Token Bucket, 3 instances)

**Redis paused for 30 s under load** (`chaos/redis-down.sh`):

| Time | decisions/s | Redis errors/s | decision p99 |
|---|---|---|---|
| before the pause | ~2,000 | 0 | 1.0 ms |
| pause, first 10 s | 1,994 | 1,791 | 55.8 ms |
| pause, next 20 s | ~1,993 | ~1,993 | ~55.7 ms |
| first 10 s after unpause | 2,014 | 210 | 55.2 ms |
| after | ~2,000 | 0 | 1.0 ms |

Service continued: **0 failed requests** (k6 failure rate 0), every decision failed open, p99 sat at
the 50 ms Redis timeout (+ ~5 ms), and recovery needed no gateway restart. **Cost: for those 30 s
there was no rate limiting at all** (~60,000 unchecked requests at 2,000/s).

**One of three instances killed under load** (`chaos/instance-down.sh`):

| Nginx connect timeout | Throughput after the kill | k6 dropped | Failed rate |
|---|---|---|---|
| default (60 s) | fell to ~1,250/s and stayed there | 26,426 | 0.5 % |
| 1 s + retry on another instance | held at ~2,000/s | 585 | 0.0 % |

Both survivors then took equal traffic (17,984 / 18,113 requests in 25 s). The limit stayed shared
through Redis: a fresh FREE key got 82 of 100 requests accepted. That is the 60 burst plus about
one token per second refilled while the ~22 s loop ran (Token Bucket, §5.1), not a leak.

**Redis restarted, no persistence** (`chaos/redis-restart.sh`): counters reset (NFR4, the accepted
trade-off); the mapping hash vanishes; with the §10.4 fix requests keep returning `200`, and the
reseed (or the next resync) restores the mapping.

### 10.10 Choosing among the five on Redis

| | Redis memory (worst case) | Script µs | Burst across a window boundary | Verdict |
|---|---|---|---|---|
| Fixed Window | 0.25 MB | 24–26 | up to 2N in ~1 ms | cheapest; only if the boundary burst is harmless |
| Token Bucket | 0.24 MB | 26–28 | N burst + N refill (~2N per 60 s) | **default**: smooth, allows bursts by design |
| Leaky Bucket | 0.25 MB | 26 | same as Token Bucket | same cost; reject-only meter; no reason to prefer it here |
| Sliding Window Counter | 0.28 MB | 28 | ≤ ~1.5N | best accuracy per byte |
| Sliding Window Log | **76.5 MB** | **36** | exactly N | exact, but ~300× the memory and the slowest script |

With the table's caveat that latency percentiles at 5,000/s did not separate the algorithms
(§10.7 point 3), the choice follows memory and semantics, as in Phase 1. **Recommendation
unchanged: Token Bucket, with Sliding Window Counter when the 2N burst is unacceptable.** The Log
is justified only when "exactly N in any 60 s" is a hard contract and the key set is small.

### 10.11 Limitations and open items from Phase 2

1. **Fail-open is the only Redis-down policy built.** 30 s of Redis downtime was 30 s without
   limiting. Pod-level counting (bounded at N× the limit) is designed in `DESIGN.md` §6, not built.
2. **Tail latency at 5,000 req/s on this rig is noisy** (p99 3–190 ms between identical runs). A
   proper answer needs a quieter machine or separate hosts; one clean and one bad run per
   configuration is all this report claims.
3. **Per-instance CPU:** the gateways ran at 130–140 % of 2 CPUs at ~1,600 req/s each (about 0.85
   CPU per 1,000 req/s). 2 CPUs is the smallest limit that carries the 5,000/s share with ~30 %
   headroom; at 3 CPUs the numbers did not change (checked once), so the limit is not the
   bottleneck at this load.
4. **One Redis, no replication.** A node loss resets all counters (NFR4) and, until the reseed, only
   the snapshot keeps keys alive. Redis Cluster / replicas are out of scope for this problem.
5. A single Lettuce connection serves each gateway; at higher rates a pool may be needed (not
   tested).
6. The raw API key remains a Prometheus label (§7), and there is still no backend timeout (§9).

---

## 11. Reproducing every number

```bash
./build-local.sh                      # jars + images (REQUIRED after adding an algorithm)
mvn test                              # 158 tests (3 opt-in benchmark/memory tests skipped)

# isolated decision benchmark / memory (algo = fixed-window | token-bucket | leaky-bucket |
#                                       sliding-window-log | sliding-window-counter)
mvn test -pl rate-limiter-service -Dtest=LimiterBenchmarkTest -Dbench=<algo>
mvn test -pl rate-limiter-service -Dtest=LimiterMemoryTest    -Dmem=<algo>

# Docker capacity: pick an algorithm, load the 1,000-key file, run k6
RATELIMITER_ALGORITHM=<algo> API_KEYS_FILE=api-keys-load.yaml \
    docker compose up -d --force-recreate rate-limiter-service
k6 run load-test/capacity.js          # measure the last 45 s of the steady stage

# end-to-end demo
./run-local.sh
http -p hb :8080/hello 'X-API-Key:key-free-1'
```

### Phase 2 (Redis, 3 instances)

```bash
load-test/run-phase2.sh <algo> 3 2.0 5000   # recreates the stack, seeds, runs k6, prints the §10.7 columns
mvn test -pl rate-limiter-service -Dtest=RedisMemoryTest -Dredismem=<algo>   # §10.6
chaos/redis-down.sh [algo] [rate]            # §10.9: pause Redis 30 s under load
chaos/instance-down.sh [algo] [rate]         # §10.9: kill one of three gateways under load
chaos/redis-restart.sh [algo]                # §10.9: restart Redis (no persistence)
```

Read decision latency and decisions/s from Prometheus (`localhost:9090`):
`histogram_quantile(0.99, sum by (le)(rate(ratelimiter_decision_latency_seconds_bucket[45s])))` and
`sum(rate(ratelimiter_requests_total[45s]))`. Dashboard: `localhost:3000`.
