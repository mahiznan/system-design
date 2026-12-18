package com.systemdesign.ratelimiter.ratelimit.tokenbucket;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Token Bucket (PROBLEM.md FR9).
 *
 * Each key owns a bucket holding up to `limit` tokens. A request costs one token.
 * Tokens drip back in continuously at limit/minute, so a Free key (60/min) regains
 * one token every second. There is no window and no boundary to straddle: a full
 * bucket permits a burst of `limit`, after which traffic is smoothed to the refill rate.
 *
 * Arithmetic is exact. Instead of fractional tokens in a double (which drift), the bucket
 * counts in "units" where one token = 60,000 units:
 *   refill   = elapsedMillis * limit      (a full minute adds limit * 60,000 = limit tokens)
 *   cost     = 60,000
 *   capacity = limit * 60,000
 * Everything is an integer, so no refill is ever lost to rounding.
 */
@Component
@ConditionalOnProperty(name = "ratelimiter.algorithm", havingValue = "token-bucket")
public class TokenBucketRateLimiter implements RateLimiter {

    private static final long MINUTE_MILLIS = 60_000;
    private static final long UNITS_PER_TOKEN = MINUTE_MILLIS;

    private final Clock clock;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public TokenBucketRateLimiter(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Decision checkLimit(String apiKey, Tier tier) {
        return buckets.computeIfAbsent(apiKey, key -> new Bucket())
                .tryAcquire(tier.limitPerMinute());
    }

    /** State for one key. Its monitor is the atomicity boundary, as in the fixed-window limiter. */
    private final class Bucket {
        private boolean initialised;
        private long units;
        private long lastRefillMillis;

        synchronized Decision tryAcquire(int limit) {
            long now = clock.millis();          // read inside the lock: one instant per decision
            long capacity = limit * UNITS_PER_TOKEN;

            if (!initialised) {                 // a key we have never seen starts with a full bucket
                initialised = true;
                units = capacity;
                lastRefillMillis = now;
            }

            // Only move time forward. If the clock steps back, wait for it to catch up
            // rather than minting tokens for time that has already been paid out.
            long elapsed = Math.max(0, now - lastRefillMillis);
            lastRefillMillis = Math.max(lastRefillMillis, now);

            // min() both caps an idle bucket at capacity and trims one whose tier was downgraded.
            units = Math.min(capacity, units + elapsed * limit);

            boolean allowed = units >= UNITS_PER_TOKEN;
            if (allowed) {
                units -= UNITS_PER_TOKEN;
            }

            long untilFullMillis = Math.ceilDiv(capacity - units, (long) limit);
            long untilTokenMillis = allowed ? 0 : Math.ceilDiv(UNITS_PER_TOKEN - units, (long) limit);

            return new Decision(
                    allowed,
                    limit,
                    (int) (units / UNITS_PER_TOKEN),
                    Math.ceilDiv(now + untilFullMillis, 1000L),
                    allowed ? 0 : Math.max(1, Math.ceilDiv(untilTokenMillis, 1000L)));
        }
    }
}
