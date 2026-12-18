package com.systemdesign.ratelimiter.redis;

import com.systemdesign.ratelimiter.Tier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The tier mapping lives in the Redis hash rl:tiers; each instance serves lookups from a local
 * snapshot that a pub/sub message or a periodic resync refreshes. The snapshot is also what keeps an
 * instance able to authenticate and rate-limit while Redis is unreachable.
 */
@Testcontainers(disabledWithoutDocker = true)
class RedisTierLookupTest {

    private static final Duration LONG = Duration.ofHours(1);     // so only pub/sub can explain a change
    private static final Duration SHORT = Duration.ofMillis(200);

    private final StringRedisTemplate redis = RedisTestSupport.template(Duration.ofMillis(200));
    private final List<AutoCloseable> toClose = new ArrayList<>();

    @BeforeEach
    void emptyRedis() {
        RedisTestSupport.flushAll();
    }

    @AfterEach
    void cleanUp() throws Exception {
        for (AutoCloseable c : toClose) {
            c.close();
        }
    }

    @Test
    void loadsTheInitialHashAndAnEmptyHashIsAnEmptyMapping() {
        assertEquals(Optional.empty(), lookup(LONG).tierFor("key-a"));

        redis.opsForHash().put(RedisTierLookup.HASH, "key-a", "FREE");
        assertEquals(Optional.of(Tier.FREE), lookup(LONG).tierFor("key-a"));
    }

    @Test
    void aChangePlusAPublishReachesTheInstanceWithoutWaitingForTheResync() {
        RedisTierLookup lookup = lookup(LONG);
        redis.opsForHash().put(RedisTierLookup.HASH, "key-b", "PREMIUM");
        // The subscription is established asynchronously, so keep announcing until it hears us.
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> {
            redis.convertAndSend(RedisTierLookup.CHANNEL, "changed");
            assertEquals(Optional.of(Tier.PREMIUM), lookup.tierFor("key-b"));
        });
    }

    @Test
    void aChangeWithNoPublishIsStillPickedUpByThePeriodicResync() {
        RedisTierLookup lookup = lookup(SHORT);
        redis.opsForHash().put(RedisTierLookup.HASH, "key-b", "STANDARD");   // pub/sub message lost
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertEquals(Optional.of(Tier.STANDARD), lookup.tierFor("key-b")));
    }

    @Test
    void aRemovedKeyDisappears() {
        redis.opsForHash().put(RedisTierLookup.HASH, "key-a", "FREE");
        redis.opsForHash().put(RedisTierLookup.HASH, "key-b", "PREMIUM");
        RedisTierLookup lookup = lookup(LONG);
        redis.opsForHash().delete(RedisTierLookup.HASH, "key-a");
        lookup.resync();
        assertEquals(Optional.empty(), lookup.tierFor("key-a"));
        assertEquals(Optional.of(Tier.PREMIUM), lookup.tierFor("key-b"));
    }

    /**
     * A Redis that restarts without persistence comes back with an empty hash. Taking that literally
     * would reject every API key (401) until someone reseeds, turning a lost Redis node into a full
     * outage while the counters fail open. An emptied hash is treated as data loss, not as intent.
     */
    @Test
    void aHashThatBecomesEmptyIsTreatedAsLostDataAndTheSnapshotIsKept() {
        redis.opsForHash().put(RedisTierLookup.HASH, "key-a", "FREE");
        RedisTierLookup lookup = lookup(LONG);
        RedisTestSupport.flushAll();                       // what a restart of an unpersisted Redis does
        lookup.resync();
        assertEquals(Optional.of(Tier.FREE), lookup.tierFor("key-a"));

        redis.opsForHash().put(RedisTierLookup.HASH, "key-b", "STANDARD");   // the reseed
        lookup.resync();
        assertEquals(Optional.empty(), lookup.tierFor("key-a"), "a non-empty hash replaces the snapshot");
        assertEquals(Optional.of(Tier.STANDARD), lookup.tierFor("key-b"));
    }

    @Test
    void tierNamesAreCaseAndWhitespaceTolerantLikeTheFile() {
        redis.opsForHash().put(RedisTierLookup.HASH, "key-a", " premium ");
        assertEquals(Optional.of(Tier.PREMIUM), lookup(LONG).tierFor("key-a"));
    }

    @Test
    void oneBadEntryRejectsTheWholeHashAndKeepsThePreviousSnapshot() {
        redis.opsForHash().put(RedisTierLookup.HASH, "key-a", "FREE");
        RedisTierLookup lookup = lookup(LONG);

        redis.opsForHash().put(RedisTierLookup.HASH, "key-new", "STANDARD");
        redis.opsForHash().put(RedisTierLookup.HASH, "key-a", "FREEE");
        assertDoesNotThrow(lookup::resync);

        assertEquals(Optional.empty(), lookup.tierFor("key-new"));          // nothing half-applied
        assertEquals(Optional.of(Tier.FREE), lookup.tierFor("key-a"));      // previous value kept
    }

    @Test
    void aHungRedisKeepsServingTheSnapshotAndTheNextGoodResyncIsApplied() {
        redis.opsForHash().put(RedisTierLookup.HASH, "key-a", "FREE");
        RedisTierLookup lookup = lookup(SHORT);

        RedisTestSupport.pause();
        try {
            assertDoesNotThrow(lookup::resync);
            assertEquals(Optional.of(Tier.FREE), lookup.tierFor("key-a"));
        } finally {
            RedisTestSupport.unpause();
        }

        redis.opsForHash().put(RedisTierLookup.HASH, "key-c", "PREMIUM");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertEquals(Optional.of(Tier.PREMIUM), lookup.tierFor("key-c")));
    }

    private RedisTierLookup lookup(Duration resyncInterval) {
        RedisMessageListenerContainer listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(redis.getConnectionFactory());
        listeners.afterPropertiesSet();
        listeners.start();
        RedisTierLookup lookup = new RedisTierLookup(redis, listeners, resyncInterval);
        toClose.add(lookup);
        toClose.add(listeners::destroy);
        return lookup;
    }
}
