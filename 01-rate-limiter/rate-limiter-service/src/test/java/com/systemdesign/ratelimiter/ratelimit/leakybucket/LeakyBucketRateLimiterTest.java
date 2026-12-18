package com.systemdesign.ratelimiter.ratelimit.leakybucket;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.MutableClock;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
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
 * Leaky Bucket as a meter. FREE = 60/min: a bucket that holds 60 requests and leaks one per second.
 * Each accepted request pours one in; a request that would overflow is rejected.
 */
class LeakyBucketRateLimiterTest {

    private static final Instant T0 = Instant.parse("2026-01-01T12:00:00Z");

    private final MutableClock clock = new MutableClock(T0);
    private final RateLimiter limiter = new LeakyBucketRateLimiter(clock);

    @Test
    void newKeyStartsEmptyAndAcceptsUpToTheBucketSize() {
        spend(60);
        assertFalse(call().allowed());
    }

    @Test
    void remainingIsTheRoomLeftInTheBucket() {
        assertEquals(59, call().remaining());
        assertEquals(58, call().remaining());
    }

    @Test
    void leaksContinuouslyOneRequestPerSecond() {
        spend(60);
        clock.set(T0.plusMillis(1000));
        assertTrue(call().allowed());
        assertFalse(call().allowed());
        clock.set(T0.plusMillis(3000));
        spend(2);
        assertFalse(call().allowed());
    }

    @Test
    void anIdleBucketDrainsToEmptyButNoFurther() {
        spend(60);
        clock.set(T0.plusSeconds(3600));
        spend(60);
        assertFalse(call().allowed());
    }

    @Test
    void partialLeakIsCarriedNotLost() {
        spend(60);
        clock.set(T0.plusMillis(500));
        assertFalse(call().allowed());
        clock.set(T0.plusMillis(1000));
        assertTrue(call().allowed());
    }

    @Test
    void doesNotAllowADoubleBurstAcrossAMinuteBoundary() {
        clock.set(T0.plusMillis(59_999));
        spend(60);
        clock.set(T0.plusSeconds(60));
        assertFalse(call().allowed());
    }

    @Test
    void aRejectedRequestDoesNotPourIntoTheBucket() {
        spend(60);
        for (int i = 0; i < 1000; i++) {
            assertFalse(call().allowed());
        }
        clock.set(T0.plusMillis(1000));      // one leak is still enough, however much was rejected
        assertTrue(call().allowed());
    }

    @Test
    void retryAfterIsTimeUntilOneSlotLeaksRoundedUp() {
        spend(60);
        assertEquals(1, call().retryAfterSeconds());
        clock.set(T0.plusMillis(400));
        assertEquals(1, call().retryAfterSeconds());
    }

    @Test
    void resetIsWhenTheBucketWouldBeEmpty() {
        spend(60);
        assertEquals(T0.plusSeconds(60).getEpochSecond(), call().resetEpochSeconds());
    }

    @Test
    void keysDoNotShareABucket() {
        spend(60);
        assertTrue(limiter.checkLimit("b", Tier.FREE).allowed());
    }

    @Test
    void clockSteppingBackwardsDoesNotLeakExtra() {
        clock.set(T0.plusSeconds(60));
        spend(60);
        clock.set(T0.plusSeconds(50));
        assertFalse(call().allowed());
        clock.set(T0.plusSeconds(61));
        assertTrue(call().allowed());
        assertFalse(call().allowed());
    }

    @Test
    void downgradingATierShrinksTheBucketAndKeepsTheWaterInIt() {
        for (int i = 0; i < 100; i++) limiter.checkLimit("a", Tier.STANDARD);   // 100 in a 600 bucket
        Decision d = limiter.checkLimit("a", Tier.FREE);                          // 60 bucket, already over
        assertFalse(d.allowed());
        assertEquals(0, d.remaining());
    }

    /**
     * Same limit, same capacity: as a meter the two algorithms are mirror images and must agree.
     * Each key keeps one tier. They differ only when a key is downgraded (see the test above):
     * Token Bucket trims spare credit to the new capacity, Leaky Bucket keeps the water in.
     */
    @Test
    void makesTheSameDecisionsAsTokenBucketForAnyTraffic() {
        RateLimiter tokenBucket = new TokenBucketRateLimiter(clock);
        Random random = new Random(42);
        for (int i = 0; i < 200_000; i++) {
            clock.set(clock.instant().plusMillis(random.nextInt(400)));
            int k = random.nextInt(6);
            Tier tier = Tier.values()[k % Tier.values().length];
            String key = "k" + k;
            Decision leaky = limiter.checkLimit(key, tier);
            Decision token = tokenBucket.checkLimit(key, tier);
            assertEquals(token, leaky, "diverged at step " + i);
        }
    }

    @Test
    void concurrentCallersOnOneKeyGetExactlyTheBucketSize() throws Exception {
        for (int round = 0; round < 20; round++) {
            RateLimiter fresh = new LeakyBucketRateLimiter(clock);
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
                .withUserConfiguration(TokenBucketRateLimiter.class, LeakyBucketRateLimiter.class);
        runner.withPropertyValues("ratelimiter.algorithm=leaky-bucket").run(ctx -> {
            assertEquals(1, ctx.getBeansOfType(RateLimiter.class).size());
            assertInstanceOf(LeakyBucketRateLimiter.class, ctx.getBean(RateLimiter.class));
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
