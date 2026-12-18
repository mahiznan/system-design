package com.systemdesign.ratelimiter.ratelimit.redis;

import com.systemdesign.ratelimiter.ratelimit.ConditionalOnLimiter;
import com.systemdesign.ratelimiter.redis.RedisRateLimiter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.function.LongSupplier;

/**
 * Leaky Bucket (meter form) on Redis: a hash per key with the water level and the time of the last
 * leak, updated by {@code redis/leaky-bucket.lua} in one atomic call. As in the in-memory
 * {@code LeakyBucketRateLimiter} it allows or rejects and never queues; it is Token Bucket upside
 * down and differs only on a tier downgrade, where the water stays in the bucket.
 *
 * A bucket drains completely within 60 s, which is exactly the state of a key never seen, so the
 * 2-minute TTL changes no decision.
 */
@Component
@ConditionalOnLimiter(store = "redis", algorithm = "leaky-bucket")
public class RedisLeakyBucketRateLimiter extends RedisRateLimiter {

    private static final String ALGORITHM = "leaky-bucket";
    private static final long STATE_TTL_MILLIS = 120_000;

    @Autowired
    public RedisLeakyBucketRateLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock) {
        super(redis, script("redis/leaky-bucket.lua"), ALGORITHM, STATE_TTL_MILLIS, meters, clock);
    }

    /** Test seam: the supplied time is handed to the script instead of Redis TIME. */
    RedisLeakyBucketRateLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock, LongSupplier nowMillis) {
        super(redis, script("redis/leaky-bucket.lua"), ALGORITHM, STATE_TTL_MILLIS, meters, clock, nowMillis);
    }
}
