package com.systemdesign.ratelimiter.redis;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** What every Redis-backed limiter inherits: script execution, the key layout, and fail-open. */
@Testcontainers(disabledWithoutDocker = true)
class RedisRateLimiterTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");
    private static final long TTL = 90_000;

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final MeterRegistry meters = new SimpleMeterRegistry();
    private final StringRedisTemplate redis = RedisTestSupport.template(Duration.ofMillis(50));

    /** The smallest possible limiter: a script, an algorithm name for the key, and a TTL. */
    private static final class TestLimiter extends RedisRateLimiter {
        TestLimiter(StringRedisTemplate redis, RedisScript<List> script, MeterRegistry meters, Clock clock) {
            super(redis, script, "test", TTL, meters, clock);
        }

        TestLimiter(StringRedisTemplate redis, RedisScript<List> script, MeterRegistry meters, Clock clock,
                    LongSupplier nowMillis) {
            super(redis, script, "test", TTL, meters, clock, nowMillis);
        }
    }

    @BeforeEach
    void emptyRedis() {
        RedisTestSupport.flushAll();
    }

    @Test
    void aWellFormedReplyBecomesTheDecision() {
        Decision d = new TestLimiter(redis, echoScript(), meters, clock).checkLimit("key-a", Tier.FREE);
        assertEquals(new Decision(true, 60, 59, 1_700_000_000L, 0), d);
        assertEquals(0, errors());
    }

    @Test
    void theCounterKeyIsPrefixedByAlgorithmAndCarriesTheRequestedTtl() {
        new TestLimiter(redis, echoScript(), meters, clock).checkLimit("key-a", Tier.FREE);
        Long ttl = redis.getExpire("rl:test:key-a", TimeUnit.MILLISECONDS);
        assertNotNull(ttl);
        assertTrue(ttl > TTL - 2_000 && ttl <= TTL, "ttl was " + ttl);
    }

    @Test
    void awkwardKeysFormValidDistinctRedisKeys() {
        RedisRateLimiter limiter = new TestLimiter(redis, echoScript(), meters, clock);
        List<String> keys = List.of("a", "a:", "a b", "ключ", "k".repeat(500));
        keys.forEach(k -> assertTrue(limiter.checkLimit(k, Tier.FREE).allowed()));
        Set<String> stored = redis.keys("rl:test:*");
        assertEquals(keys.size(), stored.size());
        assertEquals(0, errors());
    }

    @Test
    void aMissingOrMalformedReplyFailsOpenAndIsCounted() {
        for (String body : List.of("return nil", "return {}", "return {1, 60}")) {
            Decision d = new TestLimiter(redis, new DefaultRedisScript<>(body, List.class), meters, clock)
                    .checkLimit("key-a", Tier.STANDARD);
            assertEquals(new Decision(true, 600, 600, NOW.getEpochSecond() + 60, 0), d, body);
        }
        assertEquals(3, errors());
    }

    @Test
    void aHungRedisCostsAboutTheCommandTimeoutPerCallNeverBlocksAndRecovers() {
        RedisRateLimiter limiter = new TestLimiter(redis, echoScript(), meters, clock);
        assertEquals(59, limiter.checkLimit("warm", Tier.FREE).remaining());     // connection established

        RedisTestSupport.pause();
        try {
            long start = System.nanoTime();
            for (int i = 0; i < 20; i++) {
                Decision d = limiter.checkLimit("key-a", Tier.FREE);
                assertTrue(d.allowed());
                assertEquals(60, d.remaining());                                  // the fail-open placeholder
            }
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 3, "20 calls must not pile up");
        } finally {
            RedisTestSupport.unpause();
        }
        assertEquals(20, errors());
        assertEquals(59, limiter.checkLimit("key-a", Tier.FREE).remaining());    // real replies resume
    }

    @Test
    void theProductionConstructorNeverPassesATimeAndTheTestSeamDoes() {
        RedisScript<List> echoTime = new DefaultRedisScript<>(
                "return {1, tonumber(ARGV[1]), 0, tonumber(ARGV[3] or '-1'), 0}", List.class);
        assertEquals(-1, new TestLimiter(redis, echoTime, meters, clock).checkLimit("k", Tier.FREE).resetEpochSeconds());
        assertEquals(1234, new TestLimiter(redis, echoTime, meters, clock, () -> 1234)
                .checkLimit("k", Tier.FREE).resetEpochSeconds());
    }

    private double errors() {
        var counter = meters.find("ratelimiter.redis.errors").counter();
        return counter == null ? 0 : counter.count();
    }

    private static RedisScript<List> echoScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("redis/echo.lua"));
        script.setResultType(List.class);
        return script;
    }
}
