package com.systemdesign.ratelimiter;

/**
 * The one place a tier name from outside (the YAML file, the Redis hash) becomes a {@link Tier}.
 * Both sources must accept and reject exactly the same input. API keys are secrets, so errors
 * show only a short prefix of the key.
 */
public final class TierNames {

    private TierNames() {
    }

    public static Tier parse(String apiKey, Object value) {
        if (!(value instanceof String name)) {
            throw new IllegalArgumentException("entry " + masked(apiKey) + " needs a tier name, found " + value);
        }
        try {
            return Tier.valueOf(name.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("entry " + masked(apiKey) + " has unknown tier '" + name
                    + "' (expected FREE, STANDARD or PREMIUM)");
        }
    }

    public static String masked(String apiKey) {
        return apiKey.length() <= 4 ? "****" : apiKey.substring(0, 4) + "...";
    }
}
