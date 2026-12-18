package com.systemdesign.ratelimiter.redis;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import com.systemdesign.ratelimiter.ratelimit.RateLimiter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Shared machinery of every Redis-backed limiter (phase 2). A subclass supplies the Lua script and
 * the state TTL; this class makes the one round trip per decision and turns the reply into a
 * {@link Decision}.
 *
 * Script contract: {@code KEYS[1]} = {@code rl:<algorithm>:<apiKey>}; {@code ARGV[1]} = limit per
 * minute; {@code ARGV[2]} = state TTL in ms; optional {@code ARGV[3]} = "now" in ms. Reply = five
 * integers: allowed (1/0), limit, remaining, resetEpochSeconds, retryAfterSeconds. Scripts read
 * Redis {@code TIME} themselves; ARGV[3] exists only so tests can control time, and production
 * never passes it.
 *
 * Fail open: any Redis error, timeout, or malformed reply allows the request, increments
 * {@code ratelimiter.redis.errors}, and logs at most once per 5 s. The intended fallback (pod-level
 * counting) is documented in DESIGN.md section 6 and deliberately not built.
 */
public abstract class RedisRateLimiter implements RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisRateLimiter.class);
    private static final long FAIL_OPEN_RESET_SECONDS = 60;
    private static final long LOG_INTERVAL_NANOS = 5_000_000_000L;
    private static final int REPLY_SIZE = 5;

    private final StringRedisTemplate redis;
    private final RedisScript<List> script;
    private final String algorithm;
    private final long stateTtlMillis;
    private final Counter errors;
    private final Clock clock;
    private final LongSupplier testNowMillis;       // null in production
    private final AtomicLong lastErrorLogNanos = new AtomicLong(System.nanoTime() - LOG_INTERVAL_NANOS - 1);

    protected RedisRateLimiter(StringRedisTemplate redis, RedisScript<List> script, String algorithm,
                               long stateTtlMillis, MeterRegistry meters, Clock clock) {
        this(redis, script, algorithm, stateTtlMillis, meters, clock, null);
    }

    /** Test seam: the supplied time is passed to the script as ARGV[3]. Production code must use the other constructor. */
    protected RedisRateLimiter(StringRedisTemplate redis, RedisScript<List> script, String algorithm,
                               long stateTtlMillis, MeterRegistry meters, Clock clock, LongSupplier testNowMillis) {
        this.redis = redis;
        this.script = script;
        this.algorithm = algorithm;
        this.stateTtlMillis = stateTtlMillis;
        this.errors = meters.counter("ratelimiter.redis.errors", "algorithm", algorithm);
        this.clock = clock;
        this.testNowMillis = testNowMillis;
    }

    /** Loads a Lua script from the classpath, e.g. {@code script("redis/fixed-window.lua")}. */
    protected static RedisScript<List> script(String classpathLocation) {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(classpathLocation));
        script.setResultType(List.class);
        return script;
    }

    @Override
    public final Decision checkLimit(String apiKey, Tier tier) {
        int limit = tier.limitPerMinute();
        try {
            List<?> reply = redis.execute(script, List.of("rl:" + algorithm + ":" + apiKey), arguments(limit));
            return toDecision(reply);
        } catch (RuntimeException e) {
            return failOpen(limit, e);
        }
    }

    private String[] arguments(int limit) {
        return testNowMillis == null
                ? new String[]{String.valueOf(limit), String.valueOf(stateTtlMillis)}
                : new String[]{String.valueOf(limit), String.valueOf(stateTtlMillis),
                        String.valueOf(testNowMillis.getAsLong())};
    }

    private static Decision toDecision(List<?> reply) {
        if (reply == null || reply.size() != REPLY_SIZE || !reply.stream().allMatch(Number.class::isInstance)) {
            throw new IllegalStateException("malformed script reply: " + reply);
        }
        return new Decision(
                ((Number) reply.get(0)).longValue() == 1,
                ((Number) reply.get(1)).intValue(),
                ((Number) reply.get(2)).intValue(),
                ((Number) reply.get(3)).longValue(),
                ((Number) reply.get(4)).longValue());
    }

    private Decision failOpen(int limit, RuntimeException cause) {
        errors.increment();
        long now = System.nanoTime();
        long last = lastErrorLogNanos.get();
        if (now - last > LOG_INTERVAL_NANOS && lastErrorLogNanos.compareAndSet(last, now)) {
            log.warn("Redis decision failed for {}, failing open: {}", algorithm, cause.toString());
        }
        return new Decision(true, limit, limit, Math.floorDiv(clock.millis(), 1000L) + FAIL_OPEN_RESET_SECONDS, 0);
    }
}
