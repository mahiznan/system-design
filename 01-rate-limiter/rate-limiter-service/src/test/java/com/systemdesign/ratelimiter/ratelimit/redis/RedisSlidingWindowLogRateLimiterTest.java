package com.systemdesign.ratelimiter.ratelimit.redis;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.MutableClock;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import com.systemdesign.ratelimiter.ratelimit.slidingwindowlog.SlidingWindowLogRateLimiter;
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

class RedisSlidingWindowLogRateLimiterTest extends RedisLimiterContractTest {

    @Override protected String algorithm() { return "sliding-window-log"; }

    @Override protected RateLimiter memoryLimiter(Clock clock) { return new SlidingWindowLogRateLimiter(clock); }

    @Override
    protected RedisRateLimiter redisLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock, LongSupplier nowMillis) {
        return new RedisSlidingWindowLogRateLimiter(redis, meters, clock, nowMillis);
    }

    @Override protected Class<? extends RedisRateLimiter> redisClass() { return RedisSlidingWindowLogRateLimiter.class; }

    /** A logged request counts for 60 s after it was accepted. */
    @Override protected long minimumStateLifetimeMillis() { return 60_000; }

    @Test
    void isExactAcrossAMinuteBoundaryWhereFixedWindowWouldDoubleBurst() {
        MutableClock clock = new MutableClock(T0);
        RateLimiter limiter = new RedisSlidingWindowLogRateLimiter(RedisTestSupport.template(Duration.ofSeconds(5)),
                new SimpleMeterRegistry(), clock, clock::millis);
        clock.set(T0.plusMillis(59_999));
        for (int i = 0; i < 60; i++) assertTrue(limiter.checkLimit("a", Tier.FREE).allowed());
        clock.set(T0.plusSeconds(60));
        assertFalse(limiter.checkLimit("a", Tier.FREE).allowed());
        clock.set(T0.plusMillis(59_999 + 60_000));             // the oldest request has now left the window
        assertTrue(limiter.checkLimit("a", Tier.FREE).allowed());
    }

    @Test
    void rejectedRequestsAreNotLoggedSoAHammeringClientCannotGrowItsOwnLog() {
        StringRedisTemplate redis = RedisTestSupport.template(Duration.ofSeconds(5));
        MutableClock clock = new MutableClock(T0);
        RateLimiter limiter = new RedisSlidingWindowLogRateLimiter(redis, new SimpleMeterRegistry(), clock, clock::millis);
        for (int i = 0; i < 60; i++) limiter.checkLimit("a", Tier.FREE);
        for (int i = 0; i < 500; i++) assertFalse(limiter.checkLimit("a", Tier.FREE).allowed());
        assertEquals(60L, redis.opsForZSet().zCard("rl:sliding-window-log:a"));
    }

    @Test
    void manyRequestsInTheSameMillisecondAreAllKeptAsSeparateEntries() {
        StringRedisTemplate redis = RedisTestSupport.template(Duration.ofSeconds(5));
        MutableClock clock = new MutableClock(T0);
        RateLimiter limiter = new RedisSlidingWindowLogRateLimiter(redis, new SimpleMeterRegistry(), clock, clock::millis);
        for (int i = 0; i < 60; i++) assertTrue(limiter.checkLimit("a", Tier.FREE).allowed());   // all at one instant
        assertEquals(60L, redis.opsForZSet().zCard("rl:sliding-window-log:a"));
    }
}
