package com.systemdesign.ratelimiter.ratelimit.redis;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.MutableClock;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import com.systemdesign.ratelimiter.ratelimit.tokenbucket.TokenBucketRateLimiter;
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

class RedisTokenBucketRateLimiterTest extends RedisLimiterContractTest {

    @Override protected String algorithm() { return "token-bucket"; }

    @Override protected RateLimiter memoryLimiter(Clock clock) { return new TokenBucketRateLimiter(clock); }

    @Override
    protected RedisRateLimiter redisLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock, LongSupplier nowMillis) {
        return new RedisTokenBucketRateLimiter(redis, meters, clock, nowMillis);
    }

    @Override protected Class<? extends RedisRateLimiter> redisClass() { return RedisTokenBucketRateLimiter.class; }

    /** A full bucket empties to zero, then refills at limit/60 s: 1 token per second for FREE. */
    @Override protected long minimumStateLifetimeMillis() { return 60_000; }

    @Test
    void aNewKeyBurstsTheWholeLimitThenRefillsOneTokenPerSecond() {
        MutableClock clock = new MutableClock(T0);
        RateLimiter limiter = new RedisTokenBucketRateLimiter(RedisTestSupport.template(Duration.ofSeconds(5)),
                new SimpleMeterRegistry(), clock, clock::millis);
        for (int i = 0; i < 60; i++) assertTrue(limiter.checkLimit("a", Tier.FREE).allowed(), "request " + i);
        Decision rejected = limiter.checkLimit("a", Tier.FREE);
        assertFalse(rejected.allowed());
        assertEquals(1, rejected.retryAfterSeconds());

        clock.set(T0.plusMillis(1000));
        assertTrue(limiter.checkLimit("a", Tier.FREE).allowed());
        assertFalse(limiter.checkLimit("a", Tier.FREE).allowed());
    }

    @Test
    void aBucketIdleForHoursHoldsNoMoreThanItsCapacity() {
        MutableClock clock = new MutableClock(T0);
        RateLimiter limiter = new RedisTokenBucketRateLimiter(RedisTestSupport.template(Duration.ofSeconds(5)),
                new SimpleMeterRegistry(), clock, clock::millis);
        for (int i = 0; i < 60; i++) limiter.checkLimit("a", Tier.FREE);
        clock.set(T0.plusSeconds(3600));
        for (int i = 0; i < 60; i++) assertTrue(limiter.checkLimit("a", Tier.FREE).allowed());
        assertFalse(limiter.checkLimit("a", Tier.FREE).allowed());
    }
}
