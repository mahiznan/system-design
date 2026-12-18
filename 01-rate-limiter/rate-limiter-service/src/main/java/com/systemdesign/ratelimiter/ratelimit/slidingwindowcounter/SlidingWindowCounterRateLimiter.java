package com.systemdesign.ratelimiter.ratelimit.slidingwindowcounter;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sliding Window Counter (PROBLEM.md FR9).
 *
 * Keeps the Fixed Window Counter's tiny state (two counts and a window start) but removes its
 * boundary burst by estimating the trailing minute from both windows:
 *
 *     estimate = previous * (fraction of the previous window still inside the last 60s) + current
 *
 * Halfway through the current window, half of the previous window's requests are assumed to still
 * count. The assumption is that the previous window's requests were spread evenly. If they were
 * all at its very end the estimate is too low (over-admits); if all at its start it is too high
 * (under-admits). That approximation is the whole trade: O(1) memory instead of the log's O(limit).
 *
 * A request is allowed only if the estimate INCLUDING it stays <= limit, so by its own estimate a
 * key is never over its limit. All arithmetic is in integers, scaled by the window length, so
 * there is no floating-point rounding at the decision boundary.
 */
@Component
@ConditionalOnProperty(name = "ratelimiter.algorithm", havingValue = "sliding-window-counter")
public class SlidingWindowCounterRateLimiter implements RateLimiter {

    private static final long W = 60_000;   // window length in ms; also the scale of "usage" below

    private final Clock clock;
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    public SlidingWindowCounterRateLimiter(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Decision checkLimit(String apiKey, Tier tier) {
        return counters.computeIfAbsent(apiKey, key -> new Counter()).tryAcquire(tier.limitPerMinute());
    }

    /** State for one key: 24 bytes of payload. Its monitor is the atomicity boundary. */
    private final class Counter {
        private long startMillis = Long.MIN_VALUE / 2;   // "no window yet": never exactly one window old
        private long lastMillis;
        private int current;
        private int previous;

        synchronized Decision tryAcquire(int limit) {
            long now = Math.max(clock.millis(), lastMillis);   // inside the lock; never runs backwards
            lastMillis = now;

            long currentStart = now - Math.floorMod(now, W);
            if (currentStart > startMillis) {
                // Only the immediately preceding window can still overlap the trailing minute.
                previous = (currentStart - startMillis == W) ? current : 0;
                current = 0;
                startMillis = currentStart;
            }

            long elapsed = now - startMillis;                  // 0 .. W-1
            // "usage" counts requests * W, so a fraction of a request is an exact integer.
            long usage = previous * (W - elapsed) + current * W;
            long capacity = limit * W;

            boolean allowed = usage + W <= capacity;           // would the estimate with this request still fit?
            long waitMillis = 0;
            if (allowed) {
                current++;
                usage += W;
            } else {
                waitMillis = millisUntilARequestFits(limit, elapsed);
            }

            return new Decision(
                    allowed,
                    limit,
                    (int) (Math.max(0, capacity - usage) / W),
                    // Everything counted so far has aged out two window-starts from now at the latest.
                    Math.ceilDiv(startMillis + (current > 0 ? 2 * W : W), 1000L),
                    allowed ? 0 : Math.max(1, Math.ceilDiv(waitMillis, 1000L)));
        }

        /** How long, if no further requests arrive, until estimate + 1 <= limit. */
        private long millisUntilARequestFits(int limit, long elapsed) {
            long room = (limit - current - 1L) * W;            // usage the previous window may still contribute
            if (room >= 0) {
                // Blocked only by the previous window, whose weight shrinks as time passes.
                long maxWeight = room / previous;              // previous > 0 here, else we'd have been allowed
                return (W - maxWeight) - elapsed;
            }
            // The current window alone is at or over the limit: wait for it to end, after which it
            // becomes "previous" with weight W, then for that weight to decay far enough.
            long maxWeight = (limit - 1L) * W / current;
            return (W - elapsed) + Math.max(0, W - maxWeight);
        }
    }
}
