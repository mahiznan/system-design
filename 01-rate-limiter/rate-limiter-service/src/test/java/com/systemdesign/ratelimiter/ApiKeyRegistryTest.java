package com.systemdesign.ratelimiter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A bad edit to the key file must never take hot reload down: the previous mapping stays live,
 * the error is logged, and the next good edit is picked up. reload() is called directly because
 * the macOS WatchService polls (~10s) and coalesces events, so a watcher-level test could not
 * tell "the watcher died" from "both edits arrived together".
 */
class ApiKeyRegistryTest {

    private static final String GOOD = """
            key-a: FREE
            key-b: premium
            """;

    @TempDir
    Path dir;
    private Path file;
    private ApiKeyRegistry registry;

    @BeforeEach
    void startWithAGoodFile() throws IOException {
        file = dir.resolve("api-keys.yaml");
        Files.writeString(file, GOOD);
        registry = new ApiKeyRegistry(file.toString());
    }

    @Test
    void loadsTheMappingAndIsCaseTolerant() {
        assertEquals(Optional.of(Tier.FREE), registry.tierFor("key-a"));
        assertEquals(Optional.of(Tier.PREMIUM), registry.tierFor("key-b"));
        assertEquals(Optional.empty(), registry.tierFor("nope"));
    }

    @Test
    void anUnknownTierNameKeepsThePreviousMapping() throws IOException {
        edit("key-a: FREEE\n");
        assertDoesNotThrow(registry::reload);
        assertStillTheOriginalMapping();
    }

    @Test
    void malformedYamlKeepsThePreviousMapping() throws IOException {
        edit("key-a: [unclosed\n");
        assertDoesNotThrow(registry::reload);
        assertStillTheOriginalMapping();
    }

    @Test
    void aMissingTierValueKeepsThePreviousMapping() throws IOException {
        edit("key-a:\n");
        assertDoesNotThrow(registry::reload);
        assertStillTheOriginalMapping();
    }

    @Test
    void aNonStringTierKeepsThePreviousMapping() throws IOException {
        edit("key-a: 5\n");
        assertDoesNotThrow(registry::reload);
        assertStillTheOriginalMapping();
    }

    @Test
    void aNumericKeyIsRejectedRatherThanSilentlyNeverMatching() throws IOException {
        edit("12345: FREE\n");     // YAML reads this as an Integer; an unquoted 0123 would even become octal
        assertDoesNotThrow(registry::reload);
        assertStillTheOriginalMapping();
    }

    @Test
    void aTopLevelListInsteadOfAMappingKeepsThePreviousMapping() throws IOException {
        edit("- key-a\n- key-b\n");
        assertDoesNotThrow(registry::reload);
        assertStillTheOriginalMapping();
    }

    @Test
    void oneBadEntryRejectsTheWholeFileSoNoKeyIsHalfApplied() throws IOException {
        edit("key-new: STANDARD\nkey-a: FREEE\n");
        assertDoesNotThrow(registry::reload);
        assertEquals(Optional.empty(), registry.tierFor("key-new"));
        assertStillTheOriginalMapping();
    }

    @Test
    void aMissingFileKeepsThePreviousMapping() throws IOException {
        Files.delete(file);
        assertDoesNotThrow(registry::reload);
        assertStillTheOriginalMapping();
    }

    @Test
    void aGoodEditAfterABadOneIsPickedUp() throws IOException {
        edit("key-a: FREEE\n");
        registry.reload();
        edit("key-a: STANDARD\nkey-c: FREE\n");
        registry.reload();
        assertEquals(Optional.of(Tier.STANDARD), registry.tierFor("key-a"));
        assertEquals(Optional.of(Tier.FREE), registry.tierFor("key-c"));
        assertEquals(Optional.empty(), registry.tierFor("key-b"));    // removed by the good edit
    }

    private void edit(String content) throws IOException {
        Files.writeString(file, content);
    }

    private void assertStillTheOriginalMapping() {
        assertEquals(Optional.of(Tier.FREE), registry.tierFor("key-a"));
        assertEquals(Optional.of(Tier.PREMIUM), registry.tierFor("key-b"));
    }
}
