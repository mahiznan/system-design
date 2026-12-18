package com.systemdesign.ratelimiter.ratelimit;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.fixedwindow.FixedWindowCounterRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.leakybucket.LeakyBucketRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.slidingwindowcounter.SlidingWindowCounterRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.slidingwindowlog.SlidingWindowLogRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.tokenbucket.TokenBucketRateLimiter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Instant;

/**
 * Worst-case state size (DESIGN.md section 1): 1,000 keys (700 Free / 200 Standard / 100 Premium),
 * every key driven right up to its own limit inside one window. Opt-in:
 *   mvn test -pl rate-limiter-service -Dtest=LimiterMemoryTest -Dmem=fixed-window|token-bucket|sliding-window-log|sliding-window-counter|leaky-bucket
 * Heap-delta measurement after forced GCs: good to roughly +/- 10%, not byte-exact.
 */
@EnabledIfSystemProperty(named = "mem", matches = "fixed-window|token-bucket|sliding-window-log|sliding-window-counter|leaky-bucket")
class LimiterMemoryTest {

    @Test
    void measure() throws Exception {
        String algo = System.getProperty("mem");
        var clock = new MutableClock(Instant.parse("2026-01-01T12:00:00Z"));
        String[] keys = new String[1000];
        Tier[] tiers = new Tier[1000];
        for (int i = 0; i < 1000; i++) {
            keys[i] = "mem-" + i;
            tiers[i] = i < 700 ? Tier.FREE : i < 900 ? Tier.STANDARD : Tier.PREMIUM;
        }

        long before = usedHeap();
        RateLimiter limiter = switch (algo) {
            case "fixed-window" -> new FixedWindowCounterRateLimiter(clock);
            case "token-bucket" -> new TokenBucketRateLimiter(clock);
            case "sliding-window-log" -> new SlidingWindowLogRateLimiter(clock);
            case "sliding-window-counter" -> new SlidingWindowCounterRateLimiter(clock);
            default -> new LeakyBucketRateLimiter(clock);
        };
        long calls = 0;
        for (int i = 0; i < 1000; i++) {
            for (int n = 0; n < tiers[i].limitPerMinute(); n++) {
                limiter.checkLimit(keys[i], tiers[i]);
                calls++;
            }
        }
        long after = usedHeap();
        java.lang.ref.Reference.reachabilityFence(limiter);   // keep it live through the measurement
        System.out.printf("MEM %-18s %,10d KB retained after %,d accepted requests (%.0f bytes/key)%n",
                algo, (after - before) / 1024, calls, (after - before) / 1000.0);
    }

    private static long usedHeap() throws InterruptedException {
        for (int i = 0; i < 5; i++) {
            System.gc();
            Thread.sleep(100);
        }
        Runtime r = Runtime.getRuntime();
        return r.totalMemory() - r.freeMemory();
    }
}
