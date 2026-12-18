package com.systemdesign.ratelimiter.ratelimit.redis;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.MutableClock;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import com.systemdesign.ratelimiter.ratelimit.leakybucket.LeakyBucketRateLimiter;
import com.systemdesign.ratelimiter.redis.RedisRateLimiter;
import com.systemdesign.ratelimiter.redis.RedisTestSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Duration;
import java.util.Random;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;

class RedisLeakyBucketRateLimiterTest extends RedisLimiterContractTest {

    @Override protected String algorithm() { return "leaky-bucket"; }

    @Override protected RateLimiter memoryLimiter(Clock clock) { return new LeakyBucketRateLimiter(clock); }

    @Override
    protected RedisRateLimiter redisLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock, LongSupplier nowMillis) {
        return new RedisLeakyBucketRateLimiter(redis, meters, clock, nowMillis);
    }

    @Override protected Class<? extends RedisRateLimiter> redisClass() { return RedisLeakyBucketRateLimiter.class; }

    /** A full bucket drains within 60 s. */
    @Override protected long minimumStateLifetimeMillis() { return 60_000; }

    /** A downgrade keeps the water in: 100 requests in a 600-bucket leave a 60-bucket overfull and rejecting. */
    @Test
    void aDowngradedKeyAlreadyOverTheNewLimitIsRejected() {
        MutableClock clock = new MutableClock(T0);
        RateLimiter limiter = new RedisLeakyBucketRateLimiter(RedisTestSupport.template(Duration.ofSeconds(5)),
                new SimpleMeterRegistry(), clock, clock::millis);
        for (int i = 0; i < 100; i++) limiter.checkLimit("a", Tier.STANDARD);
        Decision d = limiter.checkLimit("a", Tier.FREE);
        assertFalse(d.allowed());
        assertEquals(0, d.remaining());
    }

    /** As a meter Leaky Bucket is Token Bucket upside down: on Redis too, for any key that keeps one tier. */
    @Test
    void decidesLikeRedisTokenBucketForKeysThatKeepOneTier() {
        MutableClock clock = new MutableClock(T0);
        StringRedisTemplate redis = RedisTestSupport.template(Duration.ofSeconds(5));
        RateLimiter leaky = new RedisLeakyBucketRateLimiter(redis, new SimpleMeterRegistry(), clock, clock::millis);
        RateLimiter token = new RedisTokenBucketRateLimiter(redis, new SimpleMeterRegistry(), clock, clock::millis);
        Random random = new Random(11);
        for (int i = 0; i < 3_000; i++) {
            clock.set(clock.instant().plusMillis(random.nextInt(400)));
            int k = random.nextInt(6);
            Tier tier = Tier.values()[k % Tier.values().length];
            assertEquals(token.checkLimit("k" + k, tier), leaky.checkLimit("k" + k, tier), "step " + i);
        }
    }
}
