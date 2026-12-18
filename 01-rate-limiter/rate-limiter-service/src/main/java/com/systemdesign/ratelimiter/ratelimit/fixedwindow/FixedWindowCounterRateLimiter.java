package com.systemdesign.ratelimiter.ratelimit.fixedwindow;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fixed Window Counter (PROBLEM.md FR9).
 *
 * Time is cut into one-minute windows aligned to the epoch. Each key holds one
 * counter for the current window; the counter drops to zero when a later window
 * begins. O(1) time, O(1) memory per key.
 *
 * Known weakness: up to 2x the limit can pass in an arbitrarily short interval
 * that straddles a window boundary.
 */
@Component
@ConditionalOnProperty(name = "ratelimiter.algorithm", havingValue = "fixed-window")
public class FixedWindowCounterRateLimiter implements RateLimiter {

    private static final long WINDOW_MILLIS = 60_000;

    private final Clock clock;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    public FixedWindowCounterRateLimiter(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Decision checkLimit(String apiKey, Tier tier) {
        Window window = windows.computeIfAbsent(apiKey, key -> new Window());
        return window.tryAcquire(tier.limitPerMinute());
    }

    /** State for one key. Its monitor is the atomicity boundary: keys never contend with each other. */
    private final class Window {
        private long startMillis;
        private int count;

        synchronized Decision tryAcquire(int limit) {
            // Read the clock only after taking the lock. A timestamp read before it
            // could belong to a window that another thread has already closed.
            long now = clock.millis();
            long currentStart = now - Math.floorMod(now, WINDOW_MILLIS);

            // ">" and not "!=": if NTP steps the clock back, we must not hand out a fresh quota.
            if (currentStart > startMillis) {
                startMillis = currentStart;
                count = 0;
            }

            boolean allowed = count < limit;
            if (allowed) {
                count++;
            }

            long endMillis = startMillis + WINDOW_MILLIS;
            return new Decision(
                    allowed,
                    limit,
                    Math.max(0, limit - count),
                    endMillis / 1000,
                    allowed ? 0 : Math.ceilDiv(endMillis - now, 1000L));
        }
    }
}
