package com.systemdesign.ratelimiter.ratelimit.slidingwindowcounter;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.MutableClock;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import com.systemdesign.ratelimiter.ratelimit.fixedwindow.FixedWindowCounterRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.slidingwindowlog.SlidingWindowLogRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.tokenbucket.TokenBucketRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Windows are aligned to the epoch minute (T0 is a minute boundary). The estimate of the trailing
 * minute is  previous * (1 - elapsedFractionOfCurrentWindow) + current,  and a request is allowed
 * only if the estimate INCLUDING that request stays <= limit.
 */
class SlidingWindowCounterRateLimiterTest {

    private static final Instant T0 = Instant.parse("2026-01-01T12:00:00Z");

    private final MutableClock clock = new MutableClock(T0);
    private final RateLimiter limiter = new SlidingWindowCounterRateLimiter(clock);

    @Test
    void allowsExactlyTheLimitInAFreshWindowThenRejects() {
        spend(60);
        assertFalse(call().allowed());
    }

    @Test
    void remainingCountsDown() {
        assertEquals(59, call().remaining());
        assertEquals(58, call().remaining());
    }

    @Test
    void thePreviousWindowCountsInProportionToHowMuchOfItIsStillInsideTheTrailingMinute() {
        clock.set(T0.plusSeconds(30));
        spend(60);                                   // window 0 ends with 60
        clock.set(T0.plusSeconds(90));               // halfway through window 1: previous weighs 0.5 -> 30
        spend(30);                                   // 30 + 30 = 60
        assertFalse(call().allowed());
    }

    @Test
    void neverAdmitsARequestThatWouldPushItsOwnEstimateOverTheLimit() {
        spend(60);                                   // window 0
        clock.set(T0.plusMillis(119_999));           // previous still weighs 1/60,000 of a request
        spend(59);
        assertFalse(call().allowed());               // 59 + 60/60000 + 1 > 60
    }

    @Test
    void forgetsTheOldWindowOnceAWholeWindowPassesInBetween() {
        spend(60);
        clock.set(T0.plusSeconds(180));
        spend(60);
    }

    @Test
    void doesNotAllowADoubleBurstAcrossAMinuteBoundary() {
        clock.set(T0.plusMillis(59_999));
        spend(60);
        clock.set(T0.plusSeconds(60));               // previous weighs 1.0 here
        assertFalse(call().allowed());
    }

    @Test
    void retryAfterWhenOnlyThePreviousWindowIsBlocking() {
        spend(60);
        clock.set(T0.plusSeconds(60));
        Decision d = call();
        assertFalse(d.allowed());
        assertEquals(1, d.retryAfterSeconds());
        clock.set(T0.plusMillis(60_999));
        assertFalse(call().allowed());               // previous weighs 59,001/60,000: 59.001 + 1 > 60
        clock.set(T0.plusMillis(61_000));
        assertTrue(call().allowed());                // previous weighs 59,000/60,000: 59 + 1 <= 60
    }

    @Test
    void retryAfterWhenTheCurrentWindowItselfIsFull() {
        clock.set(T0.plusSeconds(70));
        spend(60);                                   // window 1 is full, previous is empty
        Decision d = call();
        assertFalse(d.allowed());
        // Must wait out window 1 (50s), then 1s more for the 60 requests to decay to 59
        assertEquals(51, d.retryAfterSeconds());
    }

    @Test
    void resetIsWhenEverythingCountedSoFarHasAgedOut() {
        assertEquals(T0.plusSeconds(120).getEpochSecond(), call().resetEpochSeconds());
    }

    @Test
    void keysDoNotShareCounters() {
        spend(60);
        assertTrue(limiter.checkLimit("b", Tier.FREE).allowed());
    }

    @Test
    void clockSteppingBackwardsDoesNotRefundQuota() {
        clock.set(T0.plusSeconds(60));
        spend(60);
        clock.set(T0.plusSeconds(10));
        assertFalse(call().allowed());
        clock.set(T0.plusSeconds(180));
        assertTrue(call().allowed());
    }

    @Test
    void downgradingATierKeepsCountingWhatWasAlreadyAccepted() {
        for (int i = 0; i < 100; i++) {
            assertTrue(limiter.checkLimit("a", Tier.STANDARD).allowed());
        }
        Decision d = call();
        assertFalse(d.allowed());
        assertEquals(0, d.remaining());
        assertEquals(85, d.retryAfterSeconds());     // 60s to the next window + 24.6s of decay, rounded up
    }

    /** The approximation's known weakness, pinned down: it assumes the previous window was evenly spread. */
    @Test
    void overAdmitsComparedToTheExactLogWhenThePreviousWindowWasBackLoaded() {
        var exact = new SlidingWindowLogRateLimiter(clock);
        clock.set(T0.plusSeconds(59));                       // all 60 land at the very end of window 0
        for (int i = 0; i < 60; i++) {
            assertTrue(call().allowed());
            assertTrue(exact.checkLimit("a", Tier.FREE).allowed());
        }
        clock.set(T0.plusSeconds(90));                       // all 60 are still inside the trailing minute
        assertFalse(exact.checkLimit("a", Tier.FREE).allowed());
        spend(30);                                           // but the estimate only counts half of them
        assertFalse(call().allowed());                       // 60 + 30 = 90 real requests in 60s: 1.5x the limit
    }

    @Test
    void tracksTheExactLogClosely() {
        var exact = new SlidingWindowLogRateLimiter(clock);
        var rnd = new Random(7);
        long t = T0.toEpochMilli();
        int approx = 0, truth = 0;
        for (int i = 0; i < 300_000; i++) {
            t += rnd.nextInt(40);                    // ~3,000 req/min offered against a 600 limit
            clock.set(Instant.ofEpochMilli(t));
            if (limiter.checkLimit("a", Tier.STANDARD).allowed()) approx++;
            if (exact.checkLimit("a", Tier.STANDARD).allowed()) truth++;
        }
        double error = Math.abs(approx - truth) / (double) truth;
        System.out.printf("sliding-window-counter allowed %d vs exact log %d (%.2f%% apart)%n", approx, truth, error * 100);
        assertTrue(error < 0.05, "off by " + error);
    }

    @Test
    void concurrentCallersOnOneKeyGetExactlyTheLimit() throws Exception {
        for (int round = 0; round < 20; round++) {
            RateLimiter fresh = new SlidingWindowCounterRateLimiter(clock);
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
                        SlidingWindowLogRateLimiter.class, SlidingWindowCounterRateLimiter.class);
        runner.withPropertyValues("ratelimiter.algorithm=sliding-window-counter").run(ctx -> {
            assertEquals(1, ctx.getBeansOfType(RateLimiter.class).size());
            assertInstanceOf(SlidingWindowCounterRateLimiter.class, ctx.getBean(RateLimiter.class));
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
