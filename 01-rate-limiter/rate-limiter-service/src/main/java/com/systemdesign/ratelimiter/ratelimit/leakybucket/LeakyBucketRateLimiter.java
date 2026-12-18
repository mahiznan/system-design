package com.systemdesign.ratelimiter.ratelimit.leakybucket;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Leaky Bucket, as a meter (PROBLEM.md FR9).
 *
 * Each key owns a bucket that holds `limit` requests and leaks at limit/minute. An accepted
 * request pours one in; a request that would overflow is rejected and pours nothing.
 *
 * This is the "meter" form: it decides allow or reject, it never queues or delays. The other
 * form, a queue drained at a fixed rate to shape the output, needs the gateway to hold requests
 * and is not expressible through Decision. As a meter it is the mirror image of Token Bucket
 * (level = capacity - tokens) and makes the same decisions; the difference is only in how a tier
 * downgrade is handled. Token Bucket trims spare credit to the new capacity. Here the water stays
 * in the bucket, so a key already over its new, smaller limit is rejected until it has leaked out.
 *
 * Arithmetic is exact, in the same units as Token Bucket: one request = 60,000 units,
 * leak = elapsedMillis * limit, capacity = limit * 60,000.
 */
@Component
@ConditionalOnProperty(name = "ratelimiter.algorithm", havingValue = "leaky-bucket")
public class LeakyBucketRateLimiter implements RateLimiter {

    private static final long MINUTE_MILLIS = 60_000;
    private static final long UNITS_PER_REQUEST = MINUTE_MILLIS;

    private final Clock clock;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public LeakyBucketRateLimiter(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Decision checkLimit(String apiKey, Tier tier) {
        return buckets.computeIfAbsent(apiKey, key -> new Bucket())
                .tryPour(tier.limitPerMinute());
    }

    /** State for one key. Its monitor is the atomicity boundary, as in the other limiters. */
    private final class Bucket {
        private boolean initialised;
        private long level;                 // water in the bucket, in units; starts empty
        private long lastLeakMillis;

        synchronized Decision tryPour(int limit) {
            long now = clock.millis();      // read inside the lock: one instant per decision
            long capacity = limit * UNITS_PER_REQUEST;

            if (!initialised) {
                initialised = true;
                lastLeakMillis = now;
            }

            // Only move time forward, so a clock stepping back cannot leak extra water.
            long elapsed = Math.max(0, now - lastLeakMillis);
            lastLeakMillis = Math.max(lastLeakMillis, now);
            level = Math.max(0, level - elapsed * limit);

            boolean allowed = level + UNITS_PER_REQUEST <= capacity;
            if (allowed) {
                level += UNITS_PER_REQUEST;
            }

            long untilEmptyMillis = Math.ceilDiv(level, (long) limit);
            long untilRoomMillis = allowed ? 0
                    : Math.ceilDiv(level + UNITS_PER_REQUEST - capacity, (long) limit);

            return new Decision(
                    allowed,
                    limit,
                    (int) (Math.max(0, capacity - level) / UNITS_PER_REQUEST),
                    Math.ceilDiv(now + untilEmptyMillis, 1000L),
                    allowed ? 0 : Math.max(1, Math.ceilDiv(untilRoomMillis, 1000L)));
        }
    }
}
