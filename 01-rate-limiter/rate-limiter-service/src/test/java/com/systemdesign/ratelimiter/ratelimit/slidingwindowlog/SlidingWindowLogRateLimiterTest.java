package com.systemdesign.ratelimiter.ratelimit.slidingwindowlog;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.MutableClock;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import com.systemdesign.ratelimiter.ratelimit.fixedwindow.FixedWindowCounterRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.tokenbucket.TokenBucketRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/** A request counts for exactly 60s after it is accepted: the window is (now-60s, now]. */
class SlidingWindowLogRateLimiterTest {

    private static final Instant T0 = Instant.parse("2026-01-01T12:00:00Z");

    private final MutableClock clock = new MutableClock(T0);
    private final RateLimiter limiter = new SlidingWindowLogRateLimiter(clock);

    @Test
    void allowsExactlyTheLimitThenRejects() {
        spend(60);
        assertFalse(call().allowed());
    }

    @Test
    void remainingCountsDown() {
        assertEquals(59, call().remaining());
        assertEquals(58, call().remaining());
    }

    @Test
    void aRequestStopsCountingExactlySixtySecondsAfterItWasAccepted() {
        spend(60);
        clock.set(T0.plusMillis(59_999));
        assertFalse(call().allowed());
        clock.set(T0.plusMillis(60_000));
        assertTrue(call().allowed());
    }

    @Test
    void quotaFreesUpAsOldRequestsSlideOutNotAllAtOnce() {
        spend(30);                                   // 30 at T0
        clock.set(T0.plusSeconds(30));
        spend(30);                                   // 30 at T0+30s -> full
        clock.set(T0.plusSeconds(60));               // only the first 30 have left the window
        spend(30);
        assertFalse(call().allowed());
    }

    @Test
    void doesNotAllowADoubleBurstAcrossAMinuteBoundary() {
        clock.set(T0.plusMillis(59_999));
        spend(60);
        clock.set(T0.plusSeconds(60));
        assertFalse(call().allowed());
    }

    @Test
    void retryAfterIsTheTimeUntilTheOldestCountedRequestExpires() {
        spend(30);
        clock.set(T0.plusSeconds(30));
        spend(30);
        clock.set(T0.plusSeconds(45));
        Decision d = call();
        assertFalse(d.allowed());
        assertEquals(15, d.retryAfterSeconds());     // oldest (T0) expires at T0+60s
    }

    @Test
    void resetIsWhenTheOldestCountedRequestLeavesTheWindow() {
        assertEquals(T0.plusSeconds(60).getEpochSecond(), call().resetEpochSeconds());
        clock.set(T0.plusSeconds(10));
        spend(59);
        assertEquals(T0.plusSeconds(60).getEpochSecond(), call().resetEpochSeconds());
    }

    @Test
    void keysDoNotShareALog() {
        spend(60);
        assertTrue(limiter.checkLimit("b", Tier.FREE).allowed());
    }

    @Test
    void clockSteppingBackwardsDoesNotRefundQuota() {
        clock.set(T0.plusSeconds(60));
        spend(60);
        clock.set(T0.plusSeconds(10));
        assertFalse(call().allowed());
        clock.set(T0.plusSeconds(120));
        assertTrue(call().allowed());
    }

    @Test
    void downgradingATierKeepsCountingWhatWasAlreadyAccepted() {
        for (int i = 0; i < 100; i++) {
            assertTrue(limiter.checkLimit("a", Tier.STANDARD).allowed());
        }
        Decision d = call();                         // now FREE: 100 counted > 60
        assertFalse(d.allowed());
        assertEquals(0, d.remaining());
        assertEquals(60, d.retryAfterSeconds());
    }

    @Test
    void upgradingATierRaisesTheCeilingWithoutForgettingHistory() {
        spend(60);
        Decision d = limiter.checkLimit("a", Tier.PREMIUM);
        assertTrue(d.allowed());
        assertEquals(6000 - 61, d.remaining());
    }

    @Test
    void matchesASimpleReferenceModelOverRandomTraffic() {
        var rnd = new Random(42);
        Deque<Long> reference = new ArrayDeque<>();
        long t = T0.toEpochMilli();
        for (int i = 0; i < 200_000; i++) {
            t += rnd.nextInt(40);                    // ~3,000 req/min offered against a 600 limit
            clock.set(Instant.ofEpochMilli(t));
            while (!reference.isEmpty() && reference.peekFirst() <= t - 60_000) {
                reference.pollFirst();
            }
            boolean expected = reference.size() < 600;
            if (expected) reference.addLast(t);
            assertEquals(expected, limiter.checkLimit("a", Tier.STANDARD).allowed(), "step " + i);
        }
    }

    @Test
    void concurrentCallersOnOneKeyGetExactlyTheLimit() throws Exception {
        for (int round = 0; round < 20; round++) {
            RateLimiter fresh = new SlidingWindowLogRateLimiter(clock);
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
    void theConfiguredAlgorithmDecidesWhichImplementationIsLive() {
        var runner = new ApplicationContextRunner()
                .withBean(Clock.class, () -> clock)
                .withUserConfiguration(FixedWindowCounterRateLimiter.class, TokenBucketRateLimiter.class,
                        SlidingWindowLogRateLimiter.class);
        runner.withPropertyValues("ratelimiter.algorithm=sliding-window-log").run(ctx -> {
            assertEquals(1, ctx.getBeansOfType(RateLimiter.class).size());
            assertInstanceOf(SlidingWindowLogRateLimiter.class, ctx.getBean(RateLimiter.class));
        });
    }

    private Decision call() {
        return limiter.checkLimit("a", Tier.FREE);
    }

    private void spend(int n) {
        for (int i = 0; i < n; i++) {
            assertTrue(call().allowed(), "request " + (i + 1) + " should be allowed");
        }
    }
}
