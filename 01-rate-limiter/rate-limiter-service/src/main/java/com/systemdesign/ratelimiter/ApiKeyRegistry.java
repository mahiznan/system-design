package com.systemdesign.ratelimiter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Phase 1 (FR7): key -> tier mapping loaded from a static YAML file, hot-reloaded
 * via a filesystem watch on a virtual thread. Phase 2 replaces this with Redis.
 */
@Component
public class ApiKeyRegistry {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyRegistry.class);

    private final Path configPath;
    private volatile Map<String, Tier> keyToTier = Map.of();

    public ApiKeyRegistry(@Value("${ratelimiter.api-keys-config-path}") String configPath) {
        this.configPath = Path.of(configPath);
        reload();
        startWatching();
    }

    public Optional<Tier> tierFor(String apiKey) {
        return Optional.ofNullable(keyToTier.get(apiKey));
    }

    /**
     * Replaces the live mapping with the file's content, or changes nothing. The file is parsed and
     * validated completely first; any problem (unreadable, malformed YAML, unknown tier, wrong
     * shape) keeps the previous mapping and logs why. This must never throw: it runs on the watcher
     * thread, and an unchecked exception there would end hot reload silently (FR7).
     *
     * Applied all-or-nothing on purpose: skipping just the bad entry would quietly lock a client
     * out or leave it on a stale tier.
     */
    void reload() {
        try (InputStream in = Files.newInputStream(configPath)) {
            Map<String, Tier> parsed = parse(new Yaml().load(in));
            this.keyToTier = Map.copyOf(parsed);
            log.info("Loaded {} API key mappings from {}", parsed.size(), configPath);
        } catch (IOException e) {
            log.error("Failed to read API key config {}; keeping the previous {} mappings",
                    configPath, keyToTier.size(), e);
        } catch (RuntimeException e) {   // YAMLException, IllegalArgumentException: the file is invalid
            log.error("Rejected API key config {}; keeping the previous {} mappings: {}",
                    configPath, keyToTier.size(), e.getMessage());
        }
    }

    private static Map<String, Tier> parse(Object root) {
        Map<String, Tier> parsed = new HashMap<>();
        if (root == null) {                       // an empty file is an empty mapping
            return parsed;
        }
        if (!(root instanceof Map<?, ?> entries)) {
            throw new IllegalArgumentException("top level must be a mapping of key: tier, not a "
                    + root.getClass().getSimpleName());
        }
        for (Map.Entry<?, ?> entry : entries.entrySet()) {
            // Keys are secrets, so errors show only a prefix. Quoting matters: YAML reads an unquoted
            // 12345 as an Integer (and 0123 as octal), which would silently never match a header.
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException("API key " + entry.getKey()
                        + " is not a string; quote it in the YAML");
            }
            if (!(entry.getValue() instanceof String tierName)) {
                throw new IllegalArgumentException("entry " + masked(key) + " needs a tier name, found "
                        + entry.getValue());
            }
            try {
                parsed.put(key, Tier.valueOf(tierName.trim().toUpperCase()));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("entry " + masked(key) + " has unknown tier '"
                        + tierName + "' (expected FREE, STANDARD or PREMIUM)");
            }
        }
        return parsed;
    }

    private static String masked(String key) {
        return key.length() <= 4 ? "****" : key.substring(0, 4) + "...";
    }

    private void startWatching() {
        Thread.ofVirtual().name("api-key-config-watcher").start(() -> {
            Path dir = configPath.toAbsolutePath().getParent();
            try (WatchService watchService = dir.getFileSystem().newWatchService()) {
                dir.register(watchService, StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_CREATE);
                while (true) {
                    WatchKey key = watchService.take();
                    for (WatchEvent<?> event : key.pollEvents()) {
                        Path changed = dir.resolve((Path) event.context());
                        if (changed.getFileName().equals(configPath.getFileName())) {
                            log.info("Detected change in {}, reloading", configPath);
                            reload();
                        }
                    }
                    if (!key.reset()) {
                        log.warn("Watch key no longer valid for {}, stopping watcher", dir);
                        break;
                    }
                }
            } catch (IOException | InterruptedException e) {
                log.error("API key config watcher stopped unexpectedly", e);
            }
        });
    }
}
