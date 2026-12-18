package com.systemdesign.ratelimiter.redis;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.time.Duration;

/** Redis-mode wiring (ratelimiter.store=redis): the tier source and the pub/sub listener it needs. */
@Configuration
@ConditionalOnProperty(name = "ratelimiter.store", havingValue = "redis")
class RedisConfig {

    @Bean
    RedisMessageListenerContainer tierListeners(RedisConnectionFactory connectionFactory) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        return container;
    }

    @Bean
    RedisTierLookup redisTierLookup(StringRedisTemplate redis,
                                    // Spring Boot's Redis auto-configuration provides its own listener container too
                                    @Qualifier("tierListeners") RedisMessageListenerContainer tierListeners,
                                    @Value("${ratelimiter.tiers.resync-interval:30s}") Duration resyncInterval) {
        return new RedisTierLookup(redis, tierListeners, resyncInterval);
    }
}
