package com.systemdesign.ratelimiter.ratelimit;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/** Dependencies shared by every algorithm. Injected so tests can control time. */
@Configuration
public class RateLimiterConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
