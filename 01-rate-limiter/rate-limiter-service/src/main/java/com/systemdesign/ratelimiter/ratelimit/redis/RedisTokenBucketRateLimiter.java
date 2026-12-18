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
 * Token Bucket on Redis: a hash per key with the bucket's token units and the time it was last
 * topped up, updated by {@code redis/token-bucket.lua} in one atomic call. Same exact integer
 * arithmetic as the in-memory {@code TokenBucketRateLimiter} (1 token = 60,000 units).
 *
 * A bucket that has sat idle for a minute is full, which is exactly the state of a key never seen,
 * so the 2-minute TTL (longer than the 60 s a bucket needs to refill) changes no decision.
 */
@Component
@ConditionalOnLimiter(store = "redis", algorithm = "token-bucket")
public class RedisTokenBucketRateLimiter extends RedisRateLimiter {

    private static final String ALGORITHM = "token-bucket";
    private static final long STATE_TTL_MILLIS = 120_000;

    @Autowired
    public RedisTokenBucketRateLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock) {
        super(redis, script("redis/token-bucket.lua"), ALGORITHM, STATE_TTL_MILLIS, meters, clock);
    }

    /** Test seam: the supplied time is handed to the script instead of Redis TIME. */
    RedisTokenBucketRateLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock, LongSupplier nowMillis) {
        super(redis, script("redis/token-bucket.lua"), ALGORITHM, STATE_TTL_MILLIS, meters, clock, nowMillis);
    }
}
