package com.systemdesign.ratelimiter.redis;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * One real Redis per test JVM (a mock cannot check a Lua script). Tests build their own templates
 * with the command timeout they want, and can pause the container to simulate a Redis that hangs
 * rather than one that is gone.
 */
public final class RedisTestSupport {

    private static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    private static final List<LettuceConnectionFactory> FACTORIES = new ArrayList<>();

    static {
        REDIS.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> FACTORIES.forEach(LettuceConnectionFactory::destroy)));
    }

    private RedisTestSupport() {
    }

    public static GenericContainer<?> container() {
        return REDIS;
    }

    public static synchronized StringRedisTemplate template(Duration commandTimeout) {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)),
                LettuceClientConfiguration.builder().commandTimeout(commandTimeout).build());
        factory.afterPropertiesSet();
        FACTORIES.add(factory);
        StringRedisTemplate template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        return template;
    }

    public static void flushAll() {
        template(Duration.ofSeconds(5)).execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
    }

    public static void pause() {
        DockerClientFactory.lazyClient().pauseContainerCmd(REDIS.getContainerId()).exec();
    }

    public static void unpause() {
        DockerClientFactory.lazyClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
    }
}
