package com.systemdesign.ratelimiter.ratelimit.redis;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import com.systemdesign.ratelimiter.redis.RedisTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

/**
 * Opt-in: measures what each Redis algorithm really stores in the worst case DESIGN.md section 1
 * sizes (every key at its own limit at once: 1,000 keys, 762,000 accepted requests), to check the
 * estimates (~100-130 KB for the O(1) algorithms, ~68.6 MB for the Sliding Window Log).
 *
 *   mvn test -pl rate-limiter-service -Dtest=RedisMemoryTest -Dredismem=token-bucket
 */
@EnabledIfSystemProperty(named = "redismem",
        matches = "fixed-window|token-bucket|sliding-window-log|sliding-window-counter|leaky-bucket")
class RedisMemoryTest {

    private static final long FROZEN = Instant.parse("2026-01-01T12:00:00Z").toEpochMilli();

    @Test
    void run() throws Exception {
        String algo = System.getProperty("redismem");
        StringRedisTemplate redis = RedisTestSupport.template(Duration.ofSeconds(10));
        RedisTestSupport.flushAll();
        long before = usedMemory(redis);

        var meters = new SimpleMeterRegistry();
        RateLimiter limiter = switch (algo) {
            case "fixed-window" -> new RedisFixedWindowRateLimiter(redis, meters, Clock.systemUTC(), () -> FROZEN);
            case "token-bucket" -> new RedisTokenBucketRateLimiter(redis, meters, Clock.systemUTC(), () -> FROZEN);
            case "sliding-window-log" -> new RedisSlidingWindowLogRateLimiter(redis, meters, Clock.systemUTC(), () -> FROZEN);
            case "sliding-window-counter" -> new RedisSlidingWindowCounterRateLimiter(redis, meters, Clock.systemUTC(), () -> FROZEN);
            default -> new RedisLeakyBucketRateLimiter(redis, meters, Clock.systemUTC(), () -> FROZEN);
        };

        List<Callable<Long>> work = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            Tier tier = i < 700 ? Tier.FREE : i < 900 ? Tier.STANDARD : Tier.PREMIUM;
            String key = "mem-" + i;
            work.add(() -> {
                long accepted = 0;
                for (int n = 0; n < tier.limitPerMinute(); n++) {
                    if (limiter.checkLimit(key, tier).allowed()) accepted++;
                }
                return accepted;
            });
        }
        long accepted = 0;
        long start = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(8)) {
            for (var f : pool.invokeAll(work)) accepted += f.get();
        }
        double seconds = (System.nanoTime() - start) / 1e9;

        long after = usedMemory(redis);
        System.out.printf("REDISMEM %-24s accepted=%d in %.1fs | used_memory delta=%d KB (%.0f bytes/key) | MEMORY USAGE free=%d standard=%d premium=%d bytes%n",
                algo, accepted, seconds, (after - before) / 1024, (after - before) / 1000.0,
                usage(redis, algo, "mem-0"), usage(redis, algo, "mem-700"), usage(redis, algo, "mem-900"));
    }

    private static long usedMemory(StringRedisTemplate redis) {
        Properties info = redis.execute(c -> c.serverCommands().info("memory"), true);
        return Long.parseLong(info.getProperty("used_memory"));
    }

    /** MEMORY USAGE of one key, called through a script because Lettuce's raw execute cannot decode an integer reply. */
    private static long usage(StringRedisTemplate redis, String algo, String key) {
        var script = new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                "return redis.call('MEMORY', 'USAGE', KEYS[1])", Long.class);
        Long bytes = redis.execute(script, List.of("rl:" + algo + ":" + key));
        return bytes == null ? -1 : bytes;
    }
}
