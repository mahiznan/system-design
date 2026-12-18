package com.systemdesign.ratelimiter;

import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import com.systemdesign.ratelimiter.ratelimit.redis.RedisFixedWindowRateLimiter;
import com.systemdesign.ratelimiter.redis.RedisTestSupport;
import com.systemdesign.ratelimiter.redis.RedisTierLookup;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The real application, booted with the real Spring Boot auto-configuration, in Redis mode. Narrower
 * wiring tests build their own contexts and cannot see a clash with a bean Boot provides itself.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {"ratelimiter.store=redis", "ratelimiter.algorithm=fixed-window"})
class RedisModeApplicationTest {

    @DynamicPropertySource
    static void redis(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> RedisTestSupport.container().getHost());
        registry.add("spring.data.redis.port", () -> RedisTestSupport.container().getMappedPort(6379));
    }

    @Autowired RateLimiter rateLimiter;
    @Autowired TierLookup tierLookup;

    @Test
    void theApplicationStartsInRedisModeWithTheRedisBeans() {
        assertInstanceOf(RedisFixedWindowRateLimiter.class, rateLimiter);
        assertInstanceOf(RedisTierLookup.class, tierLookup);
    }

    @Test
    void aDecisionGoesThroughRealRedis() {
        assertTrue(rateLimiter.checkLimit("wiring-check", Tier.FREE).allowed());
    }
}
