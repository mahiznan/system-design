# Redis-backed Multi-Instance Rate Limiter Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let several gateway instances enforce one shared per-key limit by moving all five algorithms' counters and the key→tier mapping into Redis.

**Architecture:** Each algorithm gets a Redis twin: one atomic Lua script per decision, one round trip, Redis `TIME` as the only clock. The tier mapping is a Redis hash mirrored into a per-instance snapshot (pub/sub plus periodic resync). Redis errors fail open. nginx fronts three instances.

**Tech Stack:** Java 25, Spring Boot 4.1.2, Spring Data Redis (Lettuce), Lua, Testcontainers (`redis:7-alpine`), Docker Compose, nginx, k6.

**Spec:** `01-rate-limiter/docs/superpowers/specs/2026-12-18-redis-multi-instance-design.md` (approved 2026-12-18). Paths below are relative to `01-rate-limiter/`; Java is under `rate-limiter-service/src/{main,test}/java/com/systemdesign/ratelimiter/`, shortened to `…/`.

## Global Constraints

- Selection: `ratelimiter.store=memory|redis` (default `memory`) plus the existing `ratelimiter.algorithm` (`fixed-window`, `token-bucket`, `sliding-window-log`, `sliding-window-counter`, `leaky-bucket`).
- Seam unchanged: `RateLimiter.checkLimit(String apiKey, Tier tier)` returning `Decision`. Phase 1 in-memory classes stay.
- One Redis round trip per decision; the mapping is never read on the request path.
- Redis keys: counters `rl:<algorithm>:<apiKey>`; mapping hash `rl:tiers` (field = API key, value = tier name); pub/sub channel `rl:tiers:changed`.
- Redis command timeout 50 ms. Mapping resync interval 30 s. Every counter write sets `PEXPIRE`.
- Fail open on any Redis error: allow, log (at most once per 5 s), count `ratelimiter.redis.errors`; placeholder headers `Remaining` = limit, `Reset` = now + 60 s.
- No algorithm reads the gateway's wall clock in Redis mode; scripts use `redis.call('TIME')`. The optional `now_ms` script argument is a test seam that production code never passes.
- Same exact-integer arithmetic as Phase 1 (1 request = 60,000 units); largest state value `limit × 60,000 = 3.6×10^8`, far below 2^53.
- Topology: three instances behind nginx round-robin, Redis limited to 256 MB, image `redis:7-alpine`.
- Phase 1 tests must stay green and Docker-free; only the new Redis tests need Docker.
- **Never commit.** No `git commit` unless the user asks for that specific commit in their latest message; each request covers exactly one commit. A task ends by reporting the work as ready for review.

## Review Focus

- A script reply that is missing, `nil`, or the wrong length must be treated as an error and fail open, not throw. Pinned in Task 5.
- API keys containing `:`, spaces, unicode, or 500 characters must form valid Redis keys and never collide. Pinned in Task 7.
- A counter TTL shorter than the algorithm's state lifetime silently resets quotas mid-window. Pinned per algorithm (Tasks 7–11).
- A paused (hung, not dead) Redis must cost at most about the command timeout per request, never block a thread. Pinned in Task 5.
- A tier downgrade mid-stream must behave exactly as in Phase 1 for each algorithm. Pinned by the equivalence tests (Tasks 7–11).

---

## Foundations

### Task 1: Redis dependencies and the Testcontainers harness

**Files:**
- Modify: `rate-limiter-service/pom.xml` (add `spring-boot-starter-data-redis`; test scope: Testcontainers JUnit support; use the BOM-managed versions)
- Create: `rate-limiter-service/src/test/java/com/systemdesign/ratelimiter/redis/RedisTestSupport.java`
- Test: `rate-limiter-service/src/test/java/com/systemdesign/ratelimiter/redis/RedisHarnessTest.java`

**Interfaces:**
- Produces: `RedisTestSupport` with `static GenericContainer<?> container()` (started once per JVM, `redis:7-alpine`, port 6379), `static StringRedisTemplate template(Duration commandTimeout)` (a fresh Lettuce-backed template on the container), `static void flushAll()`, `static void pause()` and `static void unpause()` (docker pause/unpause of the container).

- [ ] **Step 1: Write the failing test** `RedisHarnessTest.pingsTheContainer`: `RedisTestSupport.template(Duration.ofMillis(500)).execute(c -> c.ping())` equals `"PONG"`. Also `pausedRedisTimesOut`: after `pause()`, a `PING` with a 50 ms timeout throws within 1 s; `unpause()` in `finally`, then `PING` succeeds again.
- [ ] **Step 2: Run** `mvn test -pl rate-limiter-service -Dtest=RedisHarnessTest` — Expected: compile error (support class missing).
- [ ] **Step 3: Add the dependencies and implement `RedisTestSupport`** (a `GenericContainer`, no extra Redis module; mark tests `@Testcontainers(disabledWithoutDocker = true)`).
- [ ] **Step 4: Run the same command** — Expected: 2 tests pass.
- [ ] **Step 5: Run `mvn test`** — Expected: all earlier tests still green.
- [ ] **Step 6: Do not commit.** Leave the work uncommitted and report it ready for review (suggested message if asked: `Add Redis and Testcontainers test harness`).

### Task 2: The store switch (`memory` | `redis`)

**Files:**
- Create: `…/ratelimit/ConditionalOnLimiter.java`, `…/ratelimit/OnLimiterCondition.java`
- Modify: the five Phase 1 limiters in `…/ratelimit/{fixedwindow,tokenbucket,slidingwindowlog,slidingwindowcounter,leakybucket}/` (replace their `@ConditionalOnProperty` with `@ConditionalOnLimiter(store = "memory", algorithm = "<name>")`)
- Test: `…/ratelimit/LimiterSelectionTest.java`

**Interfaces:**
- Produces: annotation `@ConditionalOnLimiter(String store(), String algorithm())`. It matches when `ratelimiter.store` (default `memory`) equals `store` and `ratelimiter.algorithm` equals `algorithm` (a missing algorithm never matches, as today).

- [ ] **Step 1: Write the failing test** with `ApplicationContextRunner` and a `Clock` bean: with `ratelimiter.algorithm=token-bucket` and no store → exactly one `RateLimiter`, a `TokenBucketRateLimiter`; with `ratelimiter.store=redis` and the same algorithm → zero `RateLimiter` beans (no Redis twin exists yet); with `store=memory` explicit → same as default.
- [ ] **Step 2: Run it** — Expected: compile error (annotation missing).
- [ ] **Step 3: Implement the annotation and `OnLimiterCondition implements Condition`** reading the two properties from the `Environment`; apply it to the five classes.
- [ ] **Step 4: Run `mvn test`** — Expected: the five existing wiring tests and the new one pass.
- [ ] **Step 5: Do not commit.** Leave the work uncommitted and report it ready for review (suggested message if asked: `Select limiters by store and algorithm`).

### Task 3: `TierLookup` and shared tier validation

**Files:**
- Create: `…/TierLookup.java`, `…/TierNames.java`
- Modify: `…/ApiKeyRegistry.java` (implements `TierLookup`; use `TierNames`; bean only when `ratelimiter.store` is `memory` or missing), `…/gateway/GatewayController.java` (depend on `TierLookup`)
- Test: `…/TierNamesTest.java`; the existing `ApiKeyRegistryTest` and `GatewayControllerTest` must stay green

**Interfaces:**
- Produces: `interface TierLookup { Optional<Tier> tierFor(String apiKey); }` and `final class TierNames { static Tier parse(String apiKey, Object value) }` which throws `IllegalArgumentException` with the Phase 1 messages (key masked to 4 characters) for a non-string, null, or unknown tier, and trims and upper-cases valid names.

- [ ] **Step 1: Write `TierNamesTest`**: `parse("key-a", " premium ")` is `PREMIUM`; `parse("key-a", null)`, `parse("key-a", 5)` and `parse("key-a", "FREEE")` each throw, and the message contains `key-` and not `key-a`.
- [ ] **Step 2: Run it** — Expected: compile error.
- [ ] **Step 3: Implement `TierNames`; make `ApiKeyRegistry.parse` call it** (behaviour unchanged); switch the controller to `TierLookup`; condition `ApiKeyRegistry` on the store property.
- [ ] **Step 4: Run `mvn test`** — Expected: all green (the 10 registry tests prove no behaviour change).
- [ ] **Step 5: Do not commit.** Leave the work uncommitted and report it ready for review (suggested message if asked: `Extract TierLookup and shared tier validation`).

### Task 4: `RedisTierLookup` (snapshot, pub/sub, periodic resync)

**Files:**
- Create: `…/redis/RedisTierLookup.java`, `…/redis/RedisConfig.java` (a `RedisMessageListenerContainer` bean and the lookup bean, both only when `ratelimiter.store=redis`; properties `ratelimiter.tiers.resync-interval`, default `30s`)
- Test: `…/redis/RedisTierLookupTest.java`

**Interfaces:**
- Consumes: `TierLookup`, `TierNames` (Task 3), `RedisTestSupport` (Task 1).
- Produces: `class RedisTierLookup implements TierLookup, AutoCloseable` with constructor `(StringRedisTemplate redis, RedisMessageListenerContainer listeners, Duration resyncInterval)`, `void resync()` (public), constants `HASH = "rl:tiers"` and `CHANNEL = "rl:tiers:changed"`. `resync()` is all-or-nothing: `HGETALL` and validate every entry with `TierNames.parse`; on any problem keep the previous snapshot and log (never throw). A published message triggers `resync()`. A background loop calls `resync()` every `resyncInterval`.

- [ ] **Step 1: Write the failing tests** (flush Redis first, short resync of 200 ms except where noted): loads the initial hash (`key-a`→`FREE`); `HSET` + `PUBLISH` is visible within 2 s; `HSET` **without** publish is visible within one resync interval; a hash with one bad tier keeps the previous snapshot and applies nothing; a lowercase `" premium "` value is accepted; with Redis paused `tierFor` still answers from the snapshot, and after `unpause()` a later `HSET` is picked up.
- [ ] **Step 2: Run it** — Expected: compile error.
- [ ] **Step 3: Implement `RedisTierLookup`** with a `volatile Map<String,Tier>` snapshot swapped atomically; the resync loop on a virtual thread; `close()` stops it. Initial `resync()` runs in the constructor and tolerates Redis being down.
- [ ] **Step 4: Run it** — Expected: all pass.
- [ ] **Step 5: Do not commit.** Leave the work uncommitted and report it ready for review (suggested message if asked: `Add Redis-backed tier lookup with pub/sub and resync`).

### Task 5: `RedisRateLimiter` base class (script runner, fail-open, metrics)

**Files:**
- Create: `…/redis/RedisRateLimiter.java`
- Test: `…/redis/RedisRateLimiterTest.java`; `rate-limiter-service/src/test/resources/redis/echo.lua`

**Interfaces:**
- Consumes: `RedisTestSupport` (Task 1).
- Produces: `abstract class RedisRateLimiter implements RateLimiter` with constructor `(StringRedisTemplate redis, RedisScript<List> script, String algorithm, long stateTtlMillis, MeterRegistry meters, Clock clock)`. `checkLimit` builds `KEYS[1] = "rl:" + algorithm + ":" + apiKey`, `ARGV = [limit, stateTtlMillis]`, runs the script, and maps the reply `{allowed(0|1), limit, remaining, resetEpochSeconds, retryAfterSeconds}` to a `Decision`. Any exception, `null`, or a reply that is not 5 numbers fails open (see Global Constraints) and increments the `ratelimiter.redis.errors` counter. A package-private constructor overload also takes a `LongSupplier nowMillis`; when present it is appended as `ARGV[3]` (the test seam; the Spring constructor never uses it).
- `echo.lua` (test resource) returns `{1, tonumber(ARGV[1]), tonumber(ARGV[1]) - 1, 1700000000, 0}` and sets `PEXPIRE KEYS[1] ARGV[2]`.

- [ ] **Step 1: Write the failing tests** using a trivial test subclass over `echo.lua`: the reply becomes the expected `Decision` for `Tier.FREE`; the key is `rl:test:key-a` and its TTL is within 1 s of the requested TTL; odd reply shapes (a script returning `{}` and one returning `nil`) fail open and count one error each; with Redis paused (50 ms timeout) 20 calls all return a fail-open `Decision` and the whole batch takes under 3 s; after `unpause()` real replies resume.
- [ ] **Step 2: Run it** — Expected: compile error.
- [ ] **Step 3: Implement `RedisRateLimiter`.** Use `DefaultRedisScript<List>` loaded from the classpath; log fail-open at most once per 5 s with a timestamp guard; the fail-open `Reset` uses the injected `Clock`.
- [ ] **Step 4: Run it** — Expected: all pass.
- [ ] **Step 5: Do not commit.** Leave the work uncommitted and report it ready for review (suggested message if asked: `Add Redis limiter base with fail-open and error metric`).

### Task 6: Compose topology — Redis, seed, nginx, three instances, Prometheus discovery

**Files:**
- Modify: `docker-compose.yml`, `observability/prometheus.yml`, `run-local.sh`, `rate-limiter-service/src/main/resources/application.yml` (add `ratelimiter.store: memory`, `spring.data.redis.timeout: 50ms`, `ratelimiter.tiers.resync-interval: 30s`, `management.health.redis.enabled: false`)
- Create: `nginx/nginx.conf`, `redis/seed-tiers.sh`

**Interfaces:**
- Produces: nginx is the only service on host port 8080 and round-robins to `rate-limiter-service:8080` re-resolving Docker DNS every 5 s; the gateway has no host port and `deploy.replicas: ${REPLICAS:-1}`, CPU `${GATEWAY_CPUS:-2.0}`, env `RATELIMITER_STORE`, `SPRING_DATA_REDIS_HOST: redis`; `redis` service (256 MB); `redis-seed` one-shot service that loads the mounted keys file into `rl:tiers` and publishes `rl:tiers:changed`; Prometheus uses `dns_sd_configs` on `rate-limiter-service` port 8080.

- [ ] **Step 1: Write `redis/seed-tiers.sh`** (reads `key: TIER` lines, skipping blanks and `#` comments, pipes `HSET rl:tiers <key> <tier>` to `redis-cli`, then `PUBLISH`) and the compose/nginx/Prometheus changes.
- [ ] **Step 2: Verify the default stack still works** (`docker compose up -d`, memory store, one replica): `http -p hb :8080/hello 'X-API-Key:key-free-1'` returns 200 with the three headers; Prometheus target count is 1.
- [ ] **Step 3: Verify scale-out in memory mode:** `REPLICAS=3 docker compose up -d --scale rate-limiter-service=3`; Prometheus shows 3 targets up; the nginx access log (add `$upstream_addr` to its log format) shows requests landing on all 3 addresses; 150 sequential requests with one FREE key are accepted at about 3× the per-instance limit. Record this as the motivating evidence: in memory mode the limit multiplies by the instance count.
- [ ] **Step 4: Verify seeding:** `docker compose run --rm redis-seed` then `redis-cli HLEN rl:tiers` equals the number of keys in the file; repeat with `API_KEYS_FILE=api-keys-load.yaml` (expect 1000).
- [ ] **Step 5: Do not commit.** Leave the work uncommitted and report it ready for review (suggested message if asked: `Add Redis, seed, nginx load balancer and multi-instance compose`).

---

## One task per algorithm (identical shape; Phase 1 order)

Each task adds `…/ratelimit/redis/Redis<Name>RateLimiter.java`, a script `rate-limiter-service/src/main/resources/redis/<algorithm>.lua`, and `…/ratelimit/redis/Redis<Name>RateLimiterTest.java`. The class extends `RedisRateLimiter`, is `@ConditionalOnLimiter(store = "redis", algorithm = "<algorithm>")`, and passes the state TTL below. The script returns the 5-number reply from Task 5, reads time from `redis.call('TIME')` unless `ARGV[3]` is present, clamps time to never run backwards, and reproduces the Phase 1 field semantics exactly (see the Phase 1 class and `SOLUTION.md` §5). Every algorithm task has these tests:

- **Equivalence:** 200,000 random steps over 6 keys across all tiers (including a tier change mid-stream) give `Decision` records identical to the Phase 1 implementation driven by a `MutableClock`, with the same time fed to the script through the test seam.
- **Atomicity:** 16 threads × 20,000 calls on one key accept exactly the limit, 20 rounds. Redis calls are slower, so use 2,000 calls × 20 rounds against a `PREMIUM` key and assert the Phase 1 count.
- **Cross-instance:** two independent `RedisRateLimiter` instances (separate templates) alternating on one key accept exactly what one in-memory limiter accepts.
- **Odd keys:** keys `"a:b"`, `"a b"`, `"ключ"`, a 500-character key, and `"a"` vs `"a:"` neither error nor collide.
- **TTL:** after a call, the Redis key's TTL is positive and at least the state lifetime below; advancing past it (`PEXPIRE` to 1 ms in the test) makes the next call behave like a fresh key.
- **Wiring:** with `store=redis, algorithm=<name>` the Redis class is the single `RateLimiter`; with `store=memory` the Phase 1 class is.

After the tests pass: run the isolated check below, then report it ready for review (no commit).

### Task 7: Fixed Window (`fixed-window`)
State: hash `start`, `count`. TTL 120,000 ms. Window start is `now - now % 60000`; reset only when the new start is greater than the stored one.
Checks: also run once through the full stack with `RATELIMITER_STORE=redis` and three instances to prove the Task 6 topology end to end (60 accepted across instances for one FREE key, then 429 from every instance).
Do not commit; report ready for review (suggested message if asked: `Add Redis Fixed Window limiter`).

### Task 8: Token Bucket (`token-bucket`)
State: hash `units`, `last` (a new key starts full). TTL 120,000 ms (a bucket is full again within 60 s of idleness, which equals a fresh key).
Do not commit; report ready for review (suggested message if asked: `Add Redis Token Bucket limiter`).

### Task 9: Sliding Window Log (`sliding-window-log`)
State: `ZSET`, score = timestamp ms; members must be unique among live entries (use `<now_ms>-<ZCARD>`; within one millisecond the size strictly grows). Prune with `ZREMRANGEBYSCORE key -inf (now-60000]`. TTL 120,000 ms. Extra check: at the 762,000-entry worst case record Redis memory (`MEMORY USAGE`, `INFO memory`) and compare with the DESIGN.md §1 estimate of ~68.6 MB.
Do not commit; report ready for review (suggested message if asked: `Add Redis Sliding Window Log limiter`).

### Task 10: Sliding Window Counter (`sliding-window-counter`)
State: hash `start`, `current`, `previous`, `last`. TTL 180,000 ms (the previous window matters until the end of the next one). Same strict "estimate including the request ≤ limit" rule and two-regime `Retry-After` as Phase 1.
Do not commit; report ready for review (suggested message if asked: `Add Redis Sliding Window Counter limiter`).

### Task 11: Leaky Bucket (`leaky-bucket`)
State: hash `level`, `last` (a new key starts empty). TTL 120,000 ms. Downgrade keeps the water in the bucket (differs from Token Bucket, as in Phase 1).
Do not commit; report ready for review (suggested message if asked: `Add Redis Leaky Bucket limiter`).

---

## Wrap-up

### Task 12: Cross-instance load, chaos, and documentation

**Files:**
- Modify: `load-test/capacity.js` (accept `BASE_URL` through nginx, unchanged otherwise), `docker-compose.yml` if limits need tuning, `SOLUTION.md` (Phase 2 sections), `DESIGN.md` (§2 Phase 2, §4 Redis data model, §7 retro as results allow), `chaos/README.md`
- Create: `chaos/redis-down.sh`, `chaos/instance-down.sh`, `observability/grafana/dashboards` panels for per-instance request rate and `ratelimiter_redis_errors_total` if missing

- [ ] **Step 1:** For each algorithm, run `capacity.js` against nginx with 3 instances, warmed up, steady-state window only. Record decisions/s, server-side p99 including the Redis call, per-instance and Redis CPU, and from `redis-cli INFO commandstats` the `usec_per_call` of `evalsha` for each algorithm. Choose per-instance CPU limits from these measurements and write them into the compose file.
- [ ] **Step 2:** Measure Redis memory per algorithm after the 762,000-request worst-case load (`INFO memory`), and compare with the DESIGN.md §1 estimates.
- [ ] **Step 3 (chaos):** under load, `docker compose pause redis` for 30 s: requests keep flowing (fail open), `ratelimiter_redis_errors_total` rises, p99 stays near the timeout; `unpause`: recovery with no instance restart. Then kill one instance under load: nginx stops sending it traffic and the limit stays shared. Then `docker compose restart redis`: counters reset (NFR4), mapping returns after the seed step and the next resync.
- [ ] **Step 4:** Write the Phase 2 sections of `SOLUTION.md` to the standard in the root README (derived vs measured, alternatives with data, caveats, reproduce commands), update `DESIGN.md`, tick problem 01 in the root README.
- [ ] **Step 5: Do not commit.** Leave the work uncommitted and report it ready for review (suggested message if asked: `Measure and document Phase 2`).

## Self-review

- **Spec coverage:** goals 1–5 map to Tasks 7–12 (shared limit, five algorithms, mapping, NFR measurement, FR9 comparison); failure behaviour to Tasks 4, 5 and 12; the verification table to the per-task tests; topology and approach C to Tasks 4 and 6. The pod-level fallback is documented in the spec and `DESIGN.md` §6 and intentionally has no task.
- **Types:** `TierLookup`, `TierNames.parse(String, Object)`, `RedisTierLookup`, `RedisRateLimiter(StringRedisTemplate, RedisScript<List>, String, long, MeterRegistry, Clock)` and `ConditionalOnLimiter(store, algorithm)` are used with the same names throughout.
- **Proportion:** foundations carry the exact interfaces; the five algorithm tasks share one test list, because their shape is identical and each Phase 1 class is the behavioural specification.
