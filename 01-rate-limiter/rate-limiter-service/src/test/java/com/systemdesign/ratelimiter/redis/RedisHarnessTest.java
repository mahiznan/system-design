package com.systemdesign.ratelimiter.redis;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/** Proves the Redis test harness itself works before any limiter code depends on it. */
@Testcontainers(disabledWithoutDocker = true)
class RedisHarnessTest {

    @Test
    void pingsTheContainer() {
        StringRedisTemplate redis = RedisTestSupport.template(Duration.ofMillis(500));
        assertEquals("PONG", redis.execute(connection -> connection.ping(), true));
    }

    @Test
    void aPausedRedisTimesOutQuicklyAndRecoversWhenUnpaused() {
        StringRedisTemplate redis = RedisTestSupport.template(Duration.ofMillis(50));
        assertEquals("PONG", redis.execute(connection -> connection.ping(), true));   // connection warm

        RedisTestSupport.pause();
        try {
            long start = System.nanoTime();
            assertThrows(RuntimeException.class, () -> redis.execute(connection -> connection.ping(), true));
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 1_000,
                    "a hung Redis must cost about the command timeout, not block");
        } finally {
            RedisTestSupport.unpause();
        }
        assertEquals("PONG", redis.execute(connection -> connection.ping(), true));
    }
}
