package com.systemdesign.ratelimiter;

import java.util.Optional;

/** Where the gateway learns which tier an API key belongs to: a file (memory store) or Redis. */
public interface TierLookup {
    Optional<Tier> tierFor(String apiKey);
}
