package com.systemdesign.ratelimiter.ratelimit.redis;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.MutableClock;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import com.systemdesign.ratelimiter.ratelimit.fixedwindow.FixedWindowCounterRateLimiter;
import com.systemdesign.ratelimiter.redis.RedisRateLimiter;
import com.systemdesign.ratelimiter.redis.RedisTestSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Duration;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;

class RedisFixedWindowRateLimiterTest extends RedisLimiterContractTest {

    @Override protected String algorithm() { return "fixed-window"; }

    @Override protected RateLimiter memoryLimiter(Clock clock) { return new FixedWindowCounterRateLimiter(clock); }

    @Override
    protected RedisRateLimiter redisLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock, LongSupplier nowMillis) {
        return new RedisFixedWindowRateLimiter(redis, meters, clock, nowMillis);
    }

    @Override protected Class<? extends RedisRateLimiter> redisClass() { return RedisFixedWindowRateLimiter.class; }

    @Override protected long minimumStateLifetimeMillis() { return 60_000; }

    /** The weakness Fixed Window is known for, preserved exactly: a full quota on each side of a boundary. */
    @Test
    void stillAllowsTheDoubleBurstAcrossAMinuteBoundary() {
        MutableClock clock = new MutableClock(T0);
        RateLimiter limiter = new RedisFixedWindowRateLimiter(RedisTestSupport.template(Duration.ofSeconds(5)),
                new SimpleMeterRegistry(), clock, clock::millis);
        clock.set(T0.plusMillis(59_999));
        for (int i = 0; i < 60; i++) assertTrue(limiter.checkLimit("a", Tier.FREE).allowed());
        assertFalse(limiter.checkLimit("a", Tier.FREE).allowed());
        clock.set(T0.plusSeconds(60));
        for (int i = 0; i < 60; i++) assertTrue(limiter.checkLimit("a", Tier.FREE).allowed());
    }
}
