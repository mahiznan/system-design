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
 * Sliding Window Counter on Redis: a small hash per key (window start, current and previous counts,
 * last time seen), updated by {@code redis/sliding-window-counter.lua} in one atomic call. The same
 * weighted estimate, strict "estimate including the request stays within the limit" rule, exact
 * integer arithmetic and two-regime Retry-After as the in-memory
 * {@code SlidingWindowCounterRateLimiter}, including its documented over-admission (up to 1.5x the
 * limit when the previous window was back-loaded).
 *
 * A count recorded at the very start of a window still weighs on the estimate until the end of the
 * next window, 120 s later, so the TTL (180 s) must exceed that.
 */
@Component
@ConditionalOnLimiter(store = "redis", algorithm = "sliding-window-counter")
public class RedisSlidingWindowCounterRateLimiter extends RedisRateLimiter {

    private static final String ALGORITHM = "sliding-window-counter";
    private static final long STATE_TTL_MILLIS = 180_000;

    @Autowired
    public RedisSlidingWindowCounterRateLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock) {
        super(redis, script("redis/sliding-window-counter.lua"), ALGORITHM, STATE_TTL_MILLIS, meters, clock);
    }

    /** Test seam: the supplied time is handed to the script instead of Redis TIME. */
    RedisSlidingWindowCounterRateLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock, LongSupplier nowMillis) {
        super(redis, script("redis/sliding-window-counter.lua"), ALGORITHM, STATE_TTL_MILLIS, meters, clock, nowMillis);
    }
}
