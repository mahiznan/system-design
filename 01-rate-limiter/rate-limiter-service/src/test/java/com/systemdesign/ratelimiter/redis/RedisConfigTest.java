package com.systemdesign.ratelimiter.redis;

import com.systemdesign.ratelimiter.TierLookup;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class RedisConfigTest {

    private final StringRedisTemplate redis = RedisTestSupport.template(Duration.ofMillis(200));
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(StringRedisTemplate.class, () -> redis)
            .withBean(RedisConnectionFactory.class, redis::getConnectionFactory)
            // a real application gets Boot's String -> Duration conversion from SpringApplication; this runner does not
            .withInitializer(ctx -> ctx.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
            .withUserConfiguration(RedisConfig.class);

    @Test
    void theRedisStoreProvidesTheRedisTierLookup() {
        runner.withPropertyValues("ratelimiter.store=redis").run(ctx -> {
            assertEquals(1, ctx.getBeansOfType(TierLookup.class).size());
            assertInstanceOf(RedisTierLookup.class, ctx.getBean(TierLookup.class));
        });
    }

    @Test
    void theMemoryStoreAndTheDefaultProvideNoRedisBeans() {
        runner.withPropertyValues("ratelimiter.store=memory").run(ctx ->
                assertEquals(0, ctx.getBeansOfType(RedisTierLookup.class).size()));
        runner.run(ctx -> assertEquals(0, ctx.getBeansOfType(RedisTierLookup.class).size()));
    }

    @Test
    void theResyncIntervalIsConfigurable() {
        runner.withPropertyValues("ratelimiter.store=redis", "ratelimiter.tiers.resync-interval=250ms").run(ctx -> {
            redis.opsForHash().put(RedisTierLookup.HASH, "key-x", "FREE");
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertTrue(ctx.getBean(TierLookup.class).tierFor("key-x").isPresent()));
            redis.delete(RedisTierLookup.HASH);
        });
    }
}
