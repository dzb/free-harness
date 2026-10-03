package com.jujin.harness.app;

import com.jujin.freeway.boot.AppConfig;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
        System.clearProperty("DEEPSEEK_API_KEY");
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
            originalUserHome = null;
        }
    }

    @Test
    void flattensNestedConfigWithUpperSnakeAlias(@TempDir Path home) throws Exception {
        redirectHome(home, "{\"diagnosis\":{\"debateCompress\":true}}");
        try (AppConfig cfg = load()) {
            SymbolSource symbols = symbolsOf(cfg);
            // Dotted flattened key + env-style alias both resolve the nested value.
            assertEquals("true", symbols.resolve("diagnosis.debateCompress"));
            assertEquals("true", symbols.resolve("DIAGNOSIS_DEBATE_COMPRESS"));
        }
    }

    @Test
    void keepsTopLevelConfigKeys(@TempDir Path home) throws Exception {
        redirectHome(home, "{\"FA_TOP\":\"v\"}");
        try (AppConfig cfg = load()) {
            assertEquals("v", symbolsOf(cfg).resolve("FA_TOP"));
        }
    }

    @Test
    void completesApiKeyFromCascade(@TempDir Path home) throws Exception {
        // sysprop wins in the api-key cascade → the chain's LLM_API_KEY reflects it,
        // so @Value("${LLM_API_KEY:}") resolves without any layer touching a config utility.
        redirectHome(home, "{}");
        System.setProperty("LLM_API_KEY", "sk-via-sysprop");
        try (AppConfig cfg = load()) {
            assertEquals("sk-via-sysprop", symbolsOf(cfg).resolve("LLM_API_KEY"));
        }
    }

    @Test
    void fallsBackToDeepseekApiKey(@TempDir Path home) throws Exception {
        // No LLM_API_KEY anywhere — the completion tier folds the DEEPSEEK_API_KEY
        // fallback into LLM_API_KEY, which a plain key lookup would miss.
        redirectHome(home, "{}");
        System.setProperty("DEEPSEEK_API_KEY", "sk-deepseek");
        try (AppConfig cfg = load()) {
            assertEquals("sk-deepseek", symbolsOf(cfg).resolve("LLM_API_KEY"));
        }
    }

    @Test
    void reportsDeclaredKeysForBootUnknownKeyCheck(@TempDir Path home) throws Exception {
        // 1.5.6 boot validates AppConfig.keys() against the KnownKeys vocabularies and
        // warns about a freeway.* key nothing reads. The app's own config.json tier must
        // be in that universe — otherwise the keys this app adds most are the only ones
        // exempt from the check. Names only: config.json may hold secrets.
        redirectHome(home, "{\"FA_TOP\":\"v\",\"diagnosis\":{\"debateCompress\":true}}");
        try (AppConfig cfg = load()) {
            Set<String> keys = cfg.keys();
            assertTrue(keys.contains("FA_TOP"), () -> "missing top-level key: " + keys);
            assertTrue(keys.contains("diagnosis.debateCompress"), () -> "missing flattened key: " + keys);
            // The env-style alias is a resolved spelling of one declared key, not a separate one.
            assertTrue(keys.contains("DIAGNOSIS_DEBATE_COMPRESS"), () -> "missing alias: " + keys);
            // Values never leak through a key-name set.
            assertFalse(keys.contains("v"));
        }
    }

    private AppConfig load() {
        return AgentConfigLoader.load(getClass().getClassLoader());
    }

    /** The same chain shape the container assembles: system properties on top, then the config's tiers. */
    private SymbolSource symbolsOf(AppConfig cfg) {
        List<SymbolProvider> providers = new ArrayList<>();
        providers.add(SymbolProvider.systemProperties());
        providers.addAll(cfg.providers());
        return SymbolSource.of(new CoercerDefault(), providers.toArray(SymbolProvider[]::new));
    }

    private void redirectHome(Path home, String configJson) throws Exception {
        originalUserHome = System.getProperty("user.home");
        Path dir = home.resolve(".free-harness");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("config.json"), configJson);
        System.setProperty("user.home", home.toString());
    }
}
