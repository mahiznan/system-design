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
 * Sliding Window Log on Redis: a sorted set per key, score = the accepted request's timestamp in
 * ms, pruned and counted by {@code redis/sliding-window-log.lua} in one atomic call. The exact
 * "at most N in any 60 s" definition, like the in-memory {@code SlidingWindowLogRateLimiter}, and
 * with the same cost profile: memory grows with the number of requests accepted in the window
 * (up to the limit per key), and the prune and insert are O(log n) in Redis.
 *
 * One deliberate difference from the in-memory class: time is kept from running backwards using the
 * newest accepted timestamp in the set, not the time of the last call (a set holds nothing else).
 * The two decide identically whenever time moves forward.
 */
@Component
@ConditionalOnLimiter(store = "redis", algorithm = "sliding-window-log")
public class RedisSlidingWindowLogRateLimiter extends RedisRateLimiter {

    private static final String ALGORITHM = "sliding-window-log";
    private static final long STATE_TTL_MILLIS = 120_000;

    @Autowired
    public RedisSlidingWindowLogRateLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock) {
        super(redis, script("redis/sliding-window-log.lua"), ALGORITHM, STATE_TTL_MILLIS, meters, clock);
    }

    /** Test seam: the supplied time is handed to the script instead of Redis TIME. */
    RedisSlidingWindowLogRateLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock, LongSupplier nowMillis) {
        super(redis, script("redis/sliding-window-log.lua"), ALGORITHM, STATE_TTL_MILLIS, meters, clock, nowMillis);
    }
}
