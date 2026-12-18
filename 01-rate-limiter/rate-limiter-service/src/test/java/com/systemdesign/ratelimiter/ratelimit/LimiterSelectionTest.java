package com.systemdesign.ratelimiter.ratelimit;

import com.systemdesign.ratelimiter.ratelimit.fixedwindow.FixedWindowCounterRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.leakybucket.LeakyBucketRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.slidingwindowcounter.SlidingWindowCounterRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.slidingwindowlog.SlidingWindowLogRateLimiter;
import com.systemdesign.ratelimiter.ratelimit.tokenbucket.TokenBucketRateLimiter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.*;

/** Two properties pick the limiter: ratelimiter.store (memory | redis) and ratelimiter.algorithm. */
class LimiterSelectionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(Clock.class, Clock::systemUTC)
            .withUserConfiguration(FixedWindowCounterRateLimiter.class, TokenBucketRateLimiter.class,
                    SlidingWindowLogRateLimiter.class, SlidingWindowCounterRateLimiter.class,
                    LeakyBucketRateLimiter.class);

    @ParameterizedTest
    @CsvSource({
            "fixed-window,FixedWindowCounterRateLimiter",
            "token-bucket,TokenBucketRateLimiter",
            "sliding-window-log,SlidingWindowLogRateLimiter",
            "sliding-window-counter,SlidingWindowCounterRateLimiter",
            "leaky-bucket,LeakyBucketRateLimiter"})
    void theStoreDefaultsToMemoryAndTheAlgorithmPicksTheClass(String algorithm, String expectedClass) {
        runner.withPropertyValues("ratelimiter.algorithm=" + algorithm).run(ctx -> {
            assertEquals(1, ctx.getBeansOfType(RateLimiter.class).size());
            assertEquals(expectedClass, ctx.getBean(RateLimiter.class).getClass().getSimpleName());
        });
    }

    @Test
    void anExplicitMemoryStoreBehavesLikeTheDefault() {
        runner.withPropertyValues("ratelimiter.store=memory", "ratelimiter.algorithm=token-bucket").run(ctx ->
                assertInstanceOf(TokenBucketRateLimiter.class, ctx.getBean(RateLimiter.class)));
    }

    @Test
    void theRedisStoreLoadsNoInMemoryLimiter() {
        runner.withPropertyValues("ratelimiter.store=redis", "ratelimiter.algorithm=token-bucket").run(ctx ->
                assertEquals(0, ctx.getBeansOfType(RateLimiter.class).size()));
    }

    @Test
    void noAlgorithmLoadsNothing() {
        runner.run(ctx -> assertEquals(0, ctx.getBeansOfType(RateLimiter.class).size()));
    }
}
