package com.systemdesign.ratelimiter.ratelimit.redis;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.MutableClock;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import com.systemdesign.ratelimiter.ratelimit.slidingwindowcounter.SlidingWindowCounterRateLimiter;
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

class RedisSlidingWindowCounterRateLimiterTest extends RedisLimiterContractTest {

    @Override protected String algorithm() { return "sliding-window-counter"; }

    @Override protected RateLimiter memoryLimiter(Clock clock) { return new SlidingWindowCounterRateLimiter(clock); }

    @Override
    protected RedisRateLimiter redisLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock, LongSupplier nowMillis) {
        return new RedisSlidingWindowCounterRateLimiter(redis, meters, clock, nowMillis);
    }

    @Override protected Class<? extends RedisRateLimiter> redisClass() { return RedisSlidingWindowCounterRateLimiter.class; }

    /** A request counted at the very start of a window still weighs on the estimate until the end of the next window. */
    @Override protected long minimumStateLifetimeMillis() { return 120_000; }

    private RateLimiter limiter(MutableClock clock) {
        return new RedisSlidingWindowCounterRateLimiter(RedisTestSupport.template(Duration.ofSeconds(5)),
                new SimpleMeterRegistry(), clock, clock::millis);
    }

    @Test
    void doesNotAllowADoubleBurstAcrossAMinuteBoundary() {
        MutableClock clock = new MutableClock(T0);
        RateLimiter limiter = limiter(clock);
        clock.set(T0.plusMillis(59_999));
        for (int i = 0; i < 60; i++) assertTrue(limiter.checkLimit("a", Tier.FREE).allowed());
        clock.set(T0.plusSeconds(60));
        assertFalse(limiter.checkLimit("a", Tier.FREE).allowed());
    }

    /** The approximation's known failure, preserved: a back-loaded previous window lets 1.5x the limit through. */
    @Test
    void overAdmitsWhenThePreviousWindowWasBackLoaded() {
        MutableClock clock = new MutableClock(T0);
        RateLimiter limiter = limiter(clock);
        clock.set(T0.plusSeconds(59));
        for (int i = 0; i < 60; i++) assertTrue(limiter.checkLimit("a", Tier.FREE).allowed());
        clock.set(T0.plusSeconds(90));                       // half of the previous window still weighs: room for 30
        for (int i = 0; i < 30; i++) assertTrue(limiter.checkLimit("a", Tier.FREE).allowed(), "request " + i);
        assertFalse(limiter.checkLimit("a", Tier.FREE).allowed());
    }

    /** Regime 1: only the previous window blocks, so Retry-After is how long its weight takes to decay. */
    @Test
    void retryAfterMatchesPhase1WhenOnlyThePreviousWindowIsBlocking() {
        Decision[] both = rejectionAfter(T0.plusMillis(59_999), T0.plusSeconds(60));
        assertFalse(both[1].allowed());
        assertEquals(both[0], both[1]);
        assertTrue(both[1].retryAfterSeconds() >= 1);
    }

    /** Regime 2: the current window itself is full, so wait for it to end and then for the decay. */
    @Test
    void retryAfterMatchesPhase1WhenTheCurrentWindowIsFull() {
        Decision[] both = rejectionAfter(T0.plusSeconds(65), T0.plusSeconds(65));
        assertFalse(both[1].allowed());
        assertEquals(both[0], both[1]);
        assertTrue(both[1].retryAfterSeconds() > 55, "must outlast the rest of the current window");
    }

    /** {phase1, redis}: the decision for one more request at {@code at}, after 60 requests at {@code burstAt}. */
    private Decision[] rejectionAfter(java.time.Instant burstAt, java.time.Instant at) {
        MutableClock memoryClock = new MutableClock(burstAt);
        MutableClock redisClock = new MutableClock(burstAt);
        RateLimiter memory = new SlidingWindowCounterRateLimiter(memoryClock);
        RateLimiter redis = limiter(redisClock);
        for (int i = 0; i < 60; i++) {
            memory.checkLimit("a", Tier.FREE);
            redis.checkLimit("a", Tier.FREE);
        }
        memoryClock.set(at);
        redisClock.set(at);
        return new Decision[]{memory.checkLimit("a", Tier.FREE), redis.checkLimit("a", Tier.FREE)};
    }
}
