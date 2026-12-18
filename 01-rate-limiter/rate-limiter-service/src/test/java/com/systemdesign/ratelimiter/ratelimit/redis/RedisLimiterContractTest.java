package com.systemdesign.ratelimiter.ratelimit.redis;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.MutableClock;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import com.systemdesign.ratelimiter.redis.RedisRateLimiter;
import com.systemdesign.ratelimiter.redis.RedisTestSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What every Redis port must prove about itself. A subclass names the algorithm and how to build
 * its Phase 1 (in-memory) and Redis limiters. Time is driven through the script's test seam, so a
 * Redis limiter and its Phase 1 twin can be fed the exact same instants.
 */
@Testcontainers(disabledWithoutDocker = true)
abstract class RedisLimiterContractTest {

    protected static final Instant T0 = Instant.parse("2026-01-01T12:00:00Z");
    /** A Redis call costs ~0.2 ms, so 20,000 steps (not Phase 1's 200,000) keep each algorithm to seconds. */
    private static final int EQUIVALENCE_STEPS = 20_000;

    protected abstract String algorithm();

    protected abstract RateLimiter memoryLimiter(Clock clock);

    protected abstract RedisRateLimiter redisLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock,
                                                     LongSupplier nowMillis);

    protected abstract Class<? extends RedisRateLimiter> redisClass();

    /** The longest a key's state still matters; its Redis TTL must be at least this. */
    protected abstract long minimumStateLifetimeMillis();

    @BeforeEach
    void emptyRedis() {
        RedisTestSupport.flushAll();
    }

    @Test
    void makesTheSameDecisionsAsThePhase1LimiterForAnyTraffic() {
        MutableClock clock = new MutableClock(T0);
        MeterRegistry meters = new SimpleMeterRegistry();
        RateLimiter memory = memoryLimiter(clock);
        RateLimiter redis = redisLimiter(slowOkTemplate(), meters, clock, clock::millis);
        Random random = new Random(42);
        for (int i = 0; i < EQUIVALENCE_STEPS; i++) {
            clock.set(clock.instant().plusMillis(random.nextInt(400)));
            Tier tier = Tier.values()[random.nextInt(Tier.values().length)];   // tiers change mid-stream
            String key = "k" + random.nextInt(6);
            assertEquals(memory.checkLimit(key, tier), redis.checkLimit(key, tier), "diverged at step " + i);
        }
        assertEquals(0, errors(meters), "a Redis error would have failed open and hidden a divergence");
    }

    @Test
    void twoInstancesSharingRedisDecideExactlyLikeOneInMemoryLimiter() {
        MutableClock clock = new MutableClock(T0);
        MeterRegistry meters = new SimpleMeterRegistry();
        RateLimiter memory = memoryLimiter(clock);
        RateLimiter first = redisLimiter(slowOkTemplate(), meters, clock, clock::millis);
        RateLimiter second = redisLimiter(slowOkTemplate(), meters, clock, clock::millis);
        Random random = new Random(7);
        for (int i = 0; i < 300; i++) {
            clock.set(clock.instant().plusMillis(random.nextInt(900)));
            RateLimiter instance = (i % 2 == 0) ? first : second;           // alternate instances on ONE key
            assertEquals(memory.checkLimit("shared", Tier.FREE), instance.checkLimit("shared", Tier.FREE), "step " + i);
        }
        assertEquals(0, errors(meters));
    }

    @Test
    void acceptsExactlyTheLimitWhenManyThreadsHitOneKey() throws Exception {
        long frozen = T0.toEpochMilli();                                     // no refill or window change mid-round
        for (int round = 0; round < 20; round++) {
            RateLimiter limiter = redisLimiter(slowOkTemplate(), new SimpleMeterRegistry(), Clock.systemUTC(), () -> frozen);
            String key = "round-" + round;
            var tasks = new ArrayList<Callable<Boolean>>();
            for (int i = 0; i < 2_000; i++) {
                tasks.add(() -> limiter.checkLimit(key, Tier.FREE).allowed());
            }
            int allowed = 0;
            try (var pool = Executors.newFixedThreadPool(16)) {
                for (var f : pool.invokeAll(tasks)) {
                    if (f.get()) allowed++;
                }
            }
            assertEquals(Tier.FREE.limitPerMinute(), allowed, "round " + round);
        }
    }

    @Test
    void theKeyIsNamedAfterTheAlgorithmAndItsTtlCoversTheStateLifetime() {
        StringRedisTemplate redis = slowOkTemplate();
        redisLimiter(redis, new SimpleMeterRegistry(), Clock.systemUTC(), () -> T0.toEpochMilli())
                .checkLimit("key-a", Tier.FREE);
        Long ttl = redis.getExpire("rl:" + algorithm() + ":key-a", TimeUnit.MILLISECONDS);
        assertNotNull(ttl);
        assertTrue(ttl >= minimumStateLifetimeMillis(),
                "ttl " + ttl + " ms is shorter than the " + minimumStateLifetimeMillis() + " ms the state matters for");
    }

    @Test
    void anExpiredKeyBehavesLikeAKeyNeverSeen() throws Exception {
        StringRedisTemplate redis = slowOkTemplate();
        MutableClock clock = new MutableClock(T0);
        RateLimiter limiter = redisLimiter(redis, new SimpleMeterRegistry(), clock, clock::millis);
        for (int i = 0; i < 10; i++) {
            limiter.checkLimit("key-a", Tier.FREE);
        }
        redis.expire("rl:" + algorithm() + ":key-a", Duration.ofMillis(1));
        Thread.sleep(50);
        assertEquals(memoryLimiter(new MutableClock(T0)).checkLimit("key-a", Tier.FREE),
                limiter.checkLimit("key-a", Tier.FREE));
    }

    @Test
    void wiringPicksTheRedisClassOnlyForTheRedisStore() {
        var runner = new ApplicationContextRunner()
                .withBean(Clock.class, Clock::systemUTC)
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(StringRedisTemplate.class, this::slowOkTemplate)
                .withUserConfiguration(redisClass());
        runner.withPropertyValues("ratelimiter.store=redis", "ratelimiter.algorithm=" + algorithm()).run(ctx -> {
            assertEquals(1, ctx.getBeansOfType(RateLimiter.class).size());
            assertInstanceOf(redisClass(), ctx.getBean(RateLimiter.class));
        });
        runner.withPropertyValues("ratelimiter.store=memory", "ratelimiter.algorithm=" + algorithm()).run(ctx ->
                assertEquals(0, ctx.getBeansOfType(RateLimiter.class).size()));
    }

    /** A generous timeout: these tests check decisions, and a slow CI box must not turn one into a fail-open. */
    private StringRedisTemplate slowOkTemplate() {
        return RedisTestSupport.template(Duration.ofSeconds(5));
    }

    private static double errors(MeterRegistry meters) {
        var counter = meters.find("ratelimiter.redis.errors").counter();
        return counter == null ? 0 : counter.count();
    }
}
