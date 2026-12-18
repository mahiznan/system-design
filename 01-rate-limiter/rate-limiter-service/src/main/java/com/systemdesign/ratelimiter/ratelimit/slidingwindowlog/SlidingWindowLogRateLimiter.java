package com.systemdesign.ratelimiter.ratelimit.slidingwindowlog;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sliding Window Log (PROBLEM.md FR9).
 *
 * Each key keeps the timestamp of every request it was ALLOWED in the last 60 seconds. A new
 * request first drops timestamps that have aged out, then is allowed only if fewer than `limit`
 * remain. This is the exact definition of "at most N requests in any 60-second span": no
 * boundary burst, no approximation. The price is memory: one timestamp per accepted request,
 * i.e. up to `limit` longs per key, against the 16 bytes of state the other algorithms keep.
 *
 * The log is a ring buffer over a primitive long[] (8 bytes per entry). A Deque<Long> would
 * cost ~32 bytes per entry (DESIGN.md section 1). Rejected requests are not logged, so the
 * log can never hold more than `limit` entries and a client hammering past its limit does
 * not make its own log grow.
 */
@Component
@ConditionalOnProperty(name = "ratelimiter.algorithm", havingValue = "sliding-window-log")
public class SlidingWindowLogRateLimiter implements RateLimiter {

    private static final long WINDOW_MILLIS = 60_000;
    private static final int INITIAL_CAPACITY = 16;

    private final Clock clock;
    private final Map<String, Log> logs = new ConcurrentHashMap<>();

    public SlidingWindowLogRateLimiter(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Decision checkLimit(String apiKey, Tier tier) {
        return logs.computeIfAbsent(apiKey, key -> new Log()).tryAcquire(tier.limitPerMinute());
    }

    /** State for one key. Its monitor is the atomicity boundary, as in the other limiters. */
    private final class Log {
        private long[] ring = new long[0];   // grows on demand, so an idle or quiet key stays small
        private int head;                    // index of the oldest timestamp
        private int size;
        private long lastMillis;

        synchronized Decision tryAcquire(int limit) {
            // Clamp to the last timestamp seen: the ring must stay sorted, so time may not run backwards.
            long now = Math.max(clock.millis(), lastMillis);
            lastMillis = now;

            long cutoff = now - WINDOW_MILLIS;           // a request counts while timestamp > cutoff
            while (size > 0 && ring[head] <= cutoff) {
                head = (head + 1) % ring.length;
                size--;
            }

            boolean allowed = size < limit;              // also false when a downgrade left size > limit
            if (allowed) {
                ensureRoomForOneMore(limit);
                ring[(head + size) % ring.length] = now;
                size++;
            }

            long expiresMillis = ring[head] + WINDOW_MILLIS;   // when the oldest counted request leaves
            return new Decision(
                    allowed,
                    limit,
                    Math.max(0, limit - size),
                    Math.ceilDiv(expiresMillis, 1000L),
                    allowed ? 0 : Math.max(1, Math.ceilDiv(expiresMillis - now, 1000L)));
        }

        private void ensureRoomForOneMore(int limit) {
            if (size < ring.length) {
                return;
            }
            int wanted = Math.min(limit, Math.max(INITIAL_CAPACITY, ring.length * 2));
            long[] grown = new long[Math.max(wanted, size + 1)];
            for (int i = 0; i < size; i++) {             // unroll the ring so the oldest is at index 0
                grown[i] = ring[(head + i) % ring.length];
            }
            ring = grown;
            head = 0;
        }
    }
}
