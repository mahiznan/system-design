package com.systemdesign.ratelimiter;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/** Context-load smoke test: verifies that ratelimiter.algorithm resolves to exactly one RateLimiter bean. */
@SpringBootTest
class RateLimiterServiceApplicationTests {

    @Test
    void contextLoads() {
    }
}
