package com.systemdesign.ratelimiter;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TierNamesTest {

    @Test
    void parsesCaseAndWhitespaceTolerantly() {
        assertEquals(Tier.PREMIUM, TierNames.parse("key-a", " premium "));
        assertEquals(Tier.FREE, TierNames.parse("key-a", "FREE"));
    }

    @Test
    void rejectsANullANonStringAndAnUnknownTier() {
        assertThrows(IllegalArgumentException.class, () -> TierNames.parse("key-a", null));
        assertThrows(IllegalArgumentException.class, () -> TierNames.parse("key-a", 5));
        assertThrows(IllegalArgumentException.class, () -> TierNames.parse("key-a", "FREEE"));
    }

    @Test
    void neverPutsTheWholeKeyInTheMessageBecauseKeysAreSecrets() {
        String message = assertThrows(IllegalArgumentException.class,
                () -> TierNames.parse("key-secret-1", "FREEE")).getMessage();
        assertTrue(message.contains("key-"), message);
        assertFalse(message.contains("key-secret-1"), message);
        assertTrue(message.contains("FREEE"), message);
    }

    @Test
    void shortKeysAreFullyMasked() {
        String message = assertThrows(IllegalArgumentException.class,
                () -> TierNames.parse("abc", "nope")).getMessage();
        assertFalse(message.contains("abc"), message);
    }
}
