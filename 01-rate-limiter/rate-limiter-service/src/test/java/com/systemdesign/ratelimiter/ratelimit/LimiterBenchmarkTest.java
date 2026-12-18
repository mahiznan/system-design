package com.systemdesign.ratelimiter.ratelimit;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.fixedwindow.FixedWindowCounterRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.leakybucket.LeakyBucketRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.slidingwindowcounter.SlidingWindowCounterRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.slidingwindowlog.SlidingWindowLogRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.tokenbucket.TokenBucketRateLimiter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Clock;
import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Isolates checkLimit() from Tomcat, proxying and metrics. Not a unit test: it only runs with
 *   mvn test -pl rate-limiter-service -Dtest=LimiterBenchmarkTest -Dbench=fixed-window|token-bucket|sliding-window-log|sliding-window-counter|leaky-bucket
 * A hand-rolled harness, not JMH: treat the numbers as order-of-magnitude, not as precise.
 */
@EnabledIfSystemProperty(named = "bench", matches = "fixed-window|token-bucket|sliding-window-log|sliding-window-counter|leaky-bucket")
class LimiterBenchmarkTest {

    private static final int KEYS = 1000;
    private static final int SAMPLE_EVERY = 64;

    @Test
    void run() throws Exception {
        String algo = System.getProperty("bench");
        // Real time barely moves during a 4s run, so every key would exhaust its quota at once and
        // only the reject path would be measured. A sped-up clock keeps quotas refilling so both
        // paths run. SCALE ~ 12,000 maps ~60k real calls/key/s onto ~5 virtual req/s per key (NFR1).
        Clock clock = new SpedUpClock(Long.getLong("bench.scale", 12_000));
        RateLimiter limiter = switch (algo) {
            case "fixed-window" -> new FixedWindowCounterRateLimiter(clock);
            case "token-bucket" -> new TokenBucketRateLimiter(clock);
            case "sliding-window-log" -> new SlidingWindowLogRateLimiter(clock);
            case "sliding-window-counter" -> new SlidingWindowCounterRateLimiter(clock);
            default -> new LeakyBucketRateLimiter(clock);
        };

        String[] keys = new String[KEYS];
        Tier[] tiers = new Tier[KEYS];
        for (int i = 0; i < KEYS; i++) {
            keys[i] = "bench-" + i;
            tiers[i] = i < 700 ? Tier.FREE : i < 900 ? Tier.STANDARD : Tier.PREMIUM;
        }

        measure(limiter, keys, tiers, 4, 3_000);   // warm-up, result discarded
        System.out.printf("%n== %s  (%d keys, 700/200/100, clock sped up)%n", algo, KEYS);
        System.out.printf("%-8s %14s %10s %10s %10s %10s%n", "threads", "decisions/sec", "p50 ns", "p99 ns", "p99.9 ns", "allowed");
        for (int threads : new int[] {1, 4, 10}) {
            measure(limiter, keys, tiers, threads, 4_000);
        }
    }

    /** Reports time passing {@code scale} times faster than reality. millis() is what the limiters call. */
    private static final class SpedUpClock extends Clock {
        private final long scale;
        private final long baseMillis = System.currentTimeMillis();
        private final long baseNanos = System.nanoTime();

        SpedUpClock(long scale) { this.scale = scale; }

        @Override public long millis() { return baseMillis + (System.nanoTime() - baseNanos) / 1_000_000 * scale; }
        @Override public java.time.Instant instant() { return java.time.Instant.ofEpochMilli(millis()); }
        @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
    }

    private static void measure(RateLimiter limiter, String[] keys, Tier[] tiers, int threads, long millis)
            throws Exception {
        AtomicLong calls = new AtomicLong(), allowed = new AtomicLong();
        long[][] samples = new long[threads][];
        long deadline = System.nanoTime() + millis * 1_000_000;
        Thread[] pool = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            int id = t;
            pool[t] = new Thread(() -> {
                long[] mine = new long[4_000_000 / SAMPLE_EVERY];
                int n = 0;
                long c = 0, a = 0;
                var rnd = ThreadLocalRandom.current();
                while ((c & 0x3FF) != 0 || System.nanoTime() < deadline) {
                    int k = rnd.nextInt(KEYS);
                    if (c % SAMPLE_EVERY == 0 && n < mine.length) {
                        long s = System.nanoTime();
                        if (limiter.checkLimit(keys[k], tiers[k]).allowed()) a++;
                        mine[n++] = System.nanoTime() - s;
                    } else if (limiter.checkLimit(keys[k], tiers[k]).allowed()) {
                        a++;
                    }
                    c++;
                }
                calls.addAndGet(c);
                allowed.addAndGet(a);
                samples[id] = Arrays.copyOf(mine, n);
            });
            pool[t].start();
        }
        long start = System.nanoTime();
        for (Thread t : pool) t.join();
        double secs = (System.nanoTime() - start) / 1e9;

        long[] all = Arrays.stream(samples).flatMapToLong(Arrays::stream).sorted().toArray();
        if (millis > 3_000 || threads != 4) {
            System.out.printf("%-8d %,14.0f %10d %10d %10d %9.1f%%%n", threads, calls.get() / secs,
                    all[all.length / 2], all[(int) (all.length * 0.99)], all[(int) (all.length * 0.999)],
                    100.0 * allowed.get() / calls.get());
        }
    }
}
