package com.jujin.harness.app;

import com.jujin.freeway.boot.AppConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


/**
 * Tests that {@link AgentConfigLoader} completes {@link AppConfig} so that {@code @Value}
 * alone is sufficient: nested config.json keys are flattened + aliased, and api keys are
 * filled from the full cascade.
 */
class AgentConfigLoaderTest {

    private String originalUserHome;

    @AfterEach
    void cleanup() {
        System.clearProperty("LLM_API_KEY");
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
            originalUserHome = null;
        }
    }

    @Test
    void flattensNestedConfigWithUpperSnakeAlias(@TempDir Path home) throws Exception {
        redirectHome(home, "{\"diagnosis\":{\"debateCompress\":true}}");
        AppConfig cfg = load();
        // Dotted flattened key + env-style alias both resolve the nested value.
        assertEquals("true", cfg.snapshot().get("diagnosis.debateCompress"));
        assertEquals("true", cfg.snapshot().get("DIAGNOSIS_DEBATE_COMPRESS"));
    }

    @Test
    void keepsTopLevelConfigKeys(@TempDir Path home) throws Exception {
        redirectHome(home, "{\"FA_TOP\":\"v\"}");
        assertEquals("v", load().snapshot().get("FA_TOP"));
    }

    @Test
    void completesApiKeyFromCascade(@TempDir Path home) throws Exception {
        // sysprop wins in the api-key cascade → AppConfig["LLM_API_KEY"] reflects it,
        // so @Value("${LLM_API_KEY:}") resolves without any layer touching a config utility.
        redirectHome(home, "{}");
        System.setProperty("LLM_API_KEY", "sk-via-sysprop");
        assertEquals("sk-via-sysprop", load().snapshot().get("LLM_API_KEY"));
    }

    private AppConfig load() {
        return new AgentConfigLoader().load(getClass().getClassLoader());
    }

    private void redirectHome(Path home, String configJson) throws Exception {
        originalUserHome = System.getProperty("user.home");
        Path dir = home.resolve(".free-harness");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("config.json"), configJson);
        System.setProperty("user.home", home.toString());
    }
}
