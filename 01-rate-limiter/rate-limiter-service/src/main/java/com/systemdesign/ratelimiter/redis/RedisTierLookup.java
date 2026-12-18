package com.systemdesign.ratelimiter.redis;

import com.systemdesign.ratelimiter.Tier;
import com.systemdesign.ratelimiter.TierLookup;
import com.systemdesign.ratelimiter.TierNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Phase 2 (FR7): the key -> tier mapping lives in the Redis hash {@value #HASH}. Each instance
 * answers from a local snapshot, so the request path never touches Redis for the tier, and an
 * instance can keep authenticating keys and resolving tiers while Redis is down.
 *
 * The snapshot is refreshed (a) when a message arrives on {@value #CHANNEL}, within milliseconds,
 * and (b) every {@code resyncInterval}, because pub/sub is fire-and-forget and a lost message must
 * not leave an instance stale forever. A refresh is all-or-nothing: any invalid entry, or Redis
 * being unreachable, keeps the previous snapshot. {@link #resync()} never throws.
 */
public class RedisTierLookup implements TierLookup, AutoCloseable {

    public static final String HASH = "rl:tiers";
    public static final String CHANNEL = "rl:tiers:changed";

    private static final Logger log = LoggerFactory.getLogger(RedisTierLookup.class);

    private final StringRedisTemplate redis;
    private final RedisMessageListenerContainer listeners;
    private final MessageListener onChange = (message, pattern) -> resync();
    private final ReentrantLock resyncLock = new ReentrantLock();   // an older read must not overwrite a newer one
    private final Thread resyncLoop;
    private volatile Map<String, Tier> snapshot = Map.of();

    public RedisTierLookup(StringRedisTemplate redis, RedisMessageListenerContainer listeners, Duration resyncInterval) {
        this.redis = redis;
        this.listeners = listeners;
        resync();                                   // tolerates Redis being down: starts empty and retries
        listeners.addMessageListener(onChange, new ChannelTopic(CHANNEL));
        this.resyncLoop = Thread.ofVirtual().name("tier-resync").start(() -> {
            try {
                while (true) {
                    Thread.sleep(resyncInterval);
                    resync();
                }
            } catch (InterruptedException e) {
                // closed
            }
        });
    }

    @Override
    public Optional<Tier> tierFor(String apiKey) {
        return Optional.ofNullable(snapshot.get(apiKey));
    }

    public void resync() {
        resyncLock.lock();
        try {
            Map<Object, Object> raw = redis.opsForHash().entries(HASH);
            if (raw.isEmpty() && !snapshot.isEmpty()) {
                // An unpersisted Redis that restarted comes back empty. Honouring that would 401 every
                // key until the next seed, while the counters fail open: keep serving the last mapping.
                log.warn("Redis hash {} is empty; treating it as data loss and keeping the previous {} mappings",
                        HASH, snapshot.size());
                return;
            }
            Map<String, Tier> parsed = new HashMap<>();
            for (Map.Entry<Object, Object> entry : raw.entrySet()) {
                String key = (String) entry.getKey();
                parsed.put(key, TierNames.parse(key, entry.getValue()));
            }
            Map<String, Tier> next = Map.copyOf(parsed);
            if (!next.equals(snapshot)) {
                log.info("Loaded {} API key mappings from Redis hash {}", next.size(), HASH);
            }
            this.snapshot = next;
        } catch (RuntimeException e) {   // Redis unreachable or an invalid entry: keep what we have
            log.warn("Tier resync failed; keeping the previous {} mappings: {}", snapshot.size(), e.getMessage());
        } finally {
            resyncLock.unlock();
        }
    }

    @Override
    public void close() {
        resyncLoop.interrupt();
        listeners.removeMessageListener(onChange);
    }
}
