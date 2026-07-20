package com.jujin.agent.app;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the app-owned config resolution cascade.
 *
 * <p>Scenarios are chosen so their outcome is fixed by system-property precedence
 * (checked before env) or by keys that cannot exist in the environment — the JVM
 * cannot set/clear its own env vars, so the env layer of the cascade is not asserted.
 */
class ConfigBootstrapTest {

    private static final String[] TOUCHED = {
        "LLM_API_KEY", "FREEWAY_LLM_API_KEY", "DEEPSEEK_API_KEY",
        "FA_TEST_X", "FREEWAY_FA_TEST_X", "FA_JSON_X"
    };

    private String originalUserHome;

    @AfterEach
    void cleanup() {
        for (String k : TOUCHED) System.clearProperty(k);
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
            originalUserHome = null;
        }
    }

    @Test
    void resolveApiKey_llmSyspropWins() {
        System.setProperty("LLM_API_KEY", "sk-llm");
        assertEquals("sk-llm", ConfigBootstrap.resolveApiKey());
    }

    @Test
    void resolveApiKey_freewaySyspropWhenBareAbsent() {
        // FREEWAY_ sysprop is checked before any env layer, so this is env-independent.
        System.setProperty("FREEWAY_LLM_API_KEY", "sk-fw");
        assertEquals("sk-fw", ConfigBootstrap.resolveApiKey());
    }

    @Test
    void resolve_bareSyspropBeatsFreeway() {
        System.setProperty("FA_TEST_X", "bare");
        System.setProperty("FREEWAY_FA_TEST_X", "fw");
        assertEquals("bare", ConfigBootstrap.resolve("FA_TEST_X"));
    }

    @Test
    void resolve_freewaySyspropWhenBareAbsent() {
        System.setProperty("FREEWAY_FA_TEST_X", "fw");
        assertEquals("fw", ConfigBootstrap.resolve("FA_TEST_X"));
    }

    @Test
    void resolve_blankBareFallsThroughToFreeway() {
        System.setProperty("FA_TEST_X", "   ");
        System.setProperty("FREEWAY_FA_TEST_X", "fw");
        assertEquals("fw", ConfigBootstrap.resolve("FA_TEST_X"));
    }

    @Test
    void get_and_resolve_readConfigJson(@TempDir Path home) throws Exception {
        // FA_JSON_X exists in no env/sysprop, so it can only come from config.json.
        redirectHome(home, "{\"FA_JSON_X\":\"json-value\"}");
        assertEquals("json-value", ConfigBootstrap.get("FA_JSON_X"));
        assertEquals("json-value", ConfigBootstrap.resolve("FA_JSON_X"));
        assertNull(ConfigBootstrap.get("NOT_PRESENT_KEY"));
    }

    private void redirectHome(Path home, String configJson) throws Exception {
        originalUserHome = System.getProperty("user.home");
        Path dir = home.resolve(".freeway-agent");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("config.json"), configJson);
        System.setProperty("user.home", home.toString());
    }
}
