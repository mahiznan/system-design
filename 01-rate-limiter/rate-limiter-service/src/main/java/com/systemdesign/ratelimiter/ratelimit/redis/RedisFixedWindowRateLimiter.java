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
 * Fixed Window Counter on Redis: one hash per key holding the window start and its count, updated by
 * {@code redis/fixed-window.lua} in a single atomic call. Same semantics as the in-memory
 * {@code FixedWindowCounterRateLimiter}, including its 2x boundary burst.
 *
 * State lives one window; the TTL is two, so an idle key's state expires and then behaves exactly
 * like a key never seen (a fresh window with a zero count).
 */
@Component
@ConditionalOnLimiter(store = "redis", algorithm = "fixed-window")
public class RedisFixedWindowRateLimiter extends RedisRateLimiter {

    private static final String ALGORITHM = "fixed-window";
    private static final long STATE_TTL_MILLIS = 120_000;

    @Autowired
    public RedisFixedWindowRateLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock) {
        super(redis, script("redis/fixed-window.lua"), ALGORITHM, STATE_TTL_MILLIS, meters, clock);
    }

    /** Test seam: the supplied time is handed to the script instead of Redis TIME. */
    RedisFixedWindowRateLimiter(StringRedisTemplate redis, MeterRegistry meters, Clock clock, LongSupplier nowMillis) {
        super(redis, script("redis/fixed-window.lua"), ALGORITHM, STATE_TTL_MILLIS, meters, clock, nowMillis);
    }
}
