package com.systemdesign.ratelimiter.ratelimit.fixedwindow;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class FixedWindowCounterRateLimiterTest {

    private static final Instant T0 = Instant.parse("2026-01-01T12:00:00Z");

    private final MutableClock clock = new MutableClock(T0);
    private final RateLimiter limiter = new FixedWindowCounterRateLimiter(clock);

    @Test
    void allowsExactlyTheLimitThenRejects() {
        for (int i = 0; i < 60; i++) {
            assertTrue(call().allowed());
        }
        assertFalse(call().allowed());
    }

    @Test
    void remainingCountsDownToZero() {
        assertEquals(59, call().remaining());
        assertEquals(58, call().remaining());
        spend(58);
        assertEquals(0, call().remaining());
    }

    @Test
    void quotaReturnsInTheNextWindow() {
        spend(60);
        clock.set(T0.plusMillis(59_999));
        assertFalse(call().allowed());
        clock.set(T0.plusSeconds(60));
        assertTrue(call().allowed());
    }

    @Test
    void reportsWindowEndAndRoundsRetryAfterUp() {
        spend(60);
        clock.set(T0.plusMillis(42_500));
        Decision d = call();
        assertEquals(T0.plusSeconds(60).getEpochSecond(), d.resetEpochSeconds());
        assertEquals(18, d.retryAfterSeconds());
    }

    @Test
    void keysDoNotShareQuota() {
        spend(60);
        assertTrue(limiter.checkLimit("b", Tier.FREE).allowed());
    }

    @Test
    void clockSteppingBackwardsDoesNotRefillQuota() {
        clock.set(T0.plusSeconds(60));
        spend(60);
        clock.set(T0.plusSeconds(59));
        assertFalse(call().allowed());
    }

    @Test
    void tierDowngradeMidWindowNeverReportsNegativeRemaining() {
        for (int i = 0; i < 100; i++) {
            limiter.checkLimit("a", Tier.STANDARD);
        }
        Decision d = call();
        assertFalse(d.allowed());
        assertEquals(0, d.remaining());
    }

    /** Not a bug in the code: the known weakness of the algorithm, pinned down. */
    @Test
    void permitsTwiceTheLimitAcrossAWindowBoundary() {
        clock.set(T0.plusMillis(59_999));
        spend(60);
        clock.set(T0.plusSeconds(60));
        spend(60);
    }

    @Test
    void concurrentCallersOnOneKeyGetExactlyTheLimit() throws Exception {
        for (int round = 0; round < 20; round++) {
            RateLimiter fresh = new FixedWindowCounterRateLimiter(clock);
            var tasks = new ArrayList<Callable<Boolean>>();
            for (int i = 0; i < 20_000; i++) {
                tasks.add(() -> fresh.checkLimit("a", Tier.PREMIUM).allowed());
            }
            int allowed = 0;
            try (var pool = Executors.newFixedThreadPool(16)) {
                for (var f : pool.invokeAll(tasks)) {
                    if (f.get()) allowed++;
                }
            }
            assertEquals(6000, allowed);
        }
    }

    @Test
    void registeredOnlyWhenSelected() {
        var runner = new ApplicationContextRunner()
                .withBean(Clock.class, () -> clock)
                .withUserConfiguration(FixedWindowCounterRateLimiter.class);
        runner.withPropertyValues("ratelimiter.algorithm=fixed-window")
                .run(ctx -> assertEquals(1, ctx.getBeansOfType(RateLimiter.class).size()));
        runner.withPropertyValues("ratelimiter.algorithm=token-bucket")
                .run(ctx -> assertEquals(0, ctx.getBeansOfType(RateLimiter.class).size()));
    }

    private Decision call() {
        return limiter.checkLimit("a", Tier.FREE);
    }

    private void spend(int n) {
        for (int i = 0; i < n; i++) {
            assertTrue(call().allowed());
        }
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) { this.now = now; }
        void set(Instant now) { this.now = now; }

        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }
}
