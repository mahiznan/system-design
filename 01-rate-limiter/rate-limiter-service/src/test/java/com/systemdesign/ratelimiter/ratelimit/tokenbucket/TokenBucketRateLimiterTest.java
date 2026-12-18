package com.systemdesign.ratelimiter.ratelimit.tokenbucket;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.MutableClock;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import com.systemdesign.ratelimiter.ratelimit.fixedwindow.FixedWindowCounterRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/** FREE = 60/min = capacity 60 tokens, refilling at exactly 1 token per second. */
class TokenBucketRateLimiterTest {

    private static final Instant T0 = Instant.parse("2026-01-01T12:00:00Z");

    private final MutableClock clock = new MutableClock(T0);
    private final RateLimiter limiter = new TokenBucketRateLimiter(clock);

    @Test
    void newKeyStartsFullAndAllowsABurstOfTheLimit() {
        spend(60);
        assertFalse(call().allowed());
    }

    @Test
    void remainingCountsDown() {
        assertEquals(59, call().remaining());
        assertEquals(58, call().remaining());
    }

    @Test
    void refillsContinuouslyInsteadOfAllAtOnce() {
        spend(60);
        clock.set(T0.plusMillis(1000));
        assertTrue(call().allowed());
        assertFalse(call().allowed());
        clock.set(T0.plusMillis(3000));
        spend(2);
        assertFalse(call().allowed());
    }

    @Test
    void neverHoldsMoreThanCapacityNoMatterHowLongItIdles() {
        spend(60);
        clock.set(T0.plusSeconds(3600));
        spend(60);
        assertFalse(call().allowed());
    }

    @Test
    void partialRefillIsCarriedNotLost() {
        spend(60);
        clock.set(T0.plusMillis(500));
        assertFalse(call().allowed());   // half a token: rejected, but must not be thrown away
        clock.set(T0.plusMillis(1000));
        assertTrue(call().allowed());
    }

    @Test
    void doesNotAllowADoubleBurstAcrossAMinuteBoundary() {
        clock.set(T0.plusMillis(59_999));
        spend(60);
        clock.set(T0.plusSeconds(60));   // Fixed Window would hand out 60 more here
        assertFalse(call().allowed());
    }

    @Test
    void retryAfterIsTimeUntilOneTokenRoundedUp() {
        spend(60);
        assertEquals(1, call().retryAfterSeconds());
        clock.set(T0.plusMillis(400));
        assertEquals(1, call().retryAfterSeconds());   // 600ms short -> 1s
    }

    @Test
    void resetIsWhenTheBucketWouldBeFullAgain() {
        spend(60);
        assertEquals(T0.plusSeconds(60).getEpochSecond(), call().resetEpochSeconds());
    }

    @Test
    void keysDoNotShareTokens() {
        spend(60);
        assertTrue(limiter.checkLimit("b", Tier.FREE).allowed());
    }

    @Test
    void clockSteppingBackwardsDoesNotMintTokens() {
        clock.set(T0.plusSeconds(60));
        spend(60);
        clock.set(T0.plusSeconds(50));
        assertFalse(call().allowed());
        clock.set(T0.plusSeconds(61));   // only 1s past the last real refill point
        assertTrue(call().allowed());
        assertFalse(call().allowed());
    }

    @Test
    void downgradingATierTrimsTheBucketToTheNewCapacity() {
        limiter.checkLimit("a", Tier.STANDARD);        // bucket now ~599 of 600
        Decision d = limiter.checkLimit("a", Tier.FREE);
        assertTrue(d.allowed());
        assertEquals(59, d.remaining());               // trimmed to 60, minus this request
    }

    @Test
    void concurrentCallersOnOneKeyGetExactlyTheCapacity() throws Exception {
        for (int round = 0; round < 20; round++) {
            RateLimiter fresh = new TokenBucketRateLimiter(clock);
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
                .withUserConfiguration(FixedWindowCounterRateLimiter.class, TokenBucketRateLimiter.class);
        runner.withPropertyValues("ratelimiter.algorithm=token-bucket").run(ctx -> {
            assertEquals(1, ctx.getBeansOfType(RateLimiter.class).size());
            assertInstanceOf(TokenBucketRateLimiter.class, ctx.getBean(RateLimiter.class));
        });
        runner.withPropertyValues("ratelimiter.algorithm=fixed-window").run(ctx -> {
            assertEquals(1, ctx.getBeansOfType(RateLimiter.class).size());
            assertInstanceOf(FixedWindowCounterRateLimiter.class, ctx.getBean(RateLimiter.class));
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
