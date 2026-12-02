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
 * Tests that {@link AppConfigLoader} completes {@link AppConfig} so that {@code @Symbol}
 * alone is sufficient: nested config.json keys are flattened + aliased, and api keys are
 * filled from the full cascade.
 */
class AppConfigLoaderTest {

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
    void readsTomlConfigAndPrefersItOverJson(@TempDir Path home) throws Exception {
        originalUserHome = System.getProperty("user.home");
        Path dir = home.resolve(".free-harness");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("config.json"), "{\"FA_TOP\":\"from-json\"}");
        Files.writeString(dir.resolve("config.toml"),
            "FA_TOP = \"from-toml\"\n[diagnosis]\ndebateCompress = true\n");
        System.setProperty("user.home", home.toString());
        try (AppConfig cfg = load()) {
            assertEquals("from-toml", symbolsOf(cfg).resolve("FA_TOP"), "TOML 优先于 JSON");
            assertEquals("true", symbolsOf(cfg).resolve("DIAGNOSIS_DEBATE_COMPRESS"));
            assertTrue(cfg.keys().contains("diagnosis.debateCompress"));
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
        // so @Symbol("${LLM_API_KEY:}") resolves without any layer touching a config utility.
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

    // ── F2（审计 2026-11-19）：默认值走最低优先级 provider，不写全局系统属性 ──

    @Test
    void appDefaultsServeAtLowestPriority(@TempDir Path home) throws Exception {
        // 全链未配置 → 兜底默认值生效（DB 路由/端口）
        redirectHome(home, "{}");
        try (AppConfig cfg = load()) {
            assertEquals("0", symbolsOf(cfg).resolve("freeway.http.server.port"));
            assertNotNull(symbolsOf(cfg).resolve("freeway.db.url"), "DB 路由默认值必须在场");
        }
    }

    @Test
    void configJsonBeatsAppDefaults(@TempDir Path home) throws Exception {
        // config.json（tier 30）压过 app 默认值（tier 40）
        redirectHome(home, "{\"freeway\":{\"http\":{\"server\":{\"port\":\"12345\"}}}}");
        try (AppConfig cfg = load()) {
            assertEquals("12345", symbolsOf(cfg).resolve("freeway.http.server.port"));
        }
    }

    @Test
    void syspropBeatsConfigJsonAndDefaults(@TempDir Path home) throws Exception {
        // -D（sysprop tier）压过一切
        redirectHome(home, "{\"freeway\":{\"http\":{\"server\":{\"port\":\"12345\"}}}}");
        System.setProperty("freeway.http.server.port", "9999");
        try {
            try (AppConfig cfg = load()) {
                assertEquals("9999", symbolsOf(cfg).resolve("freeway.http.server.port"));
            }
        } finally {
            System.clearProperty("freeway.http.server.port");
        }
    }

    @Test
    void loadingConfigWritesNoGlobalSystemProperties(@TempDir Path home) throws Exception {
        // F2 核心回归：配置装配不得污染 JVM 级系统属性（同进程后续容器/测试继承）
        redirectHome(home, "{}");
        System.clearProperty("freeway.db.url");
        System.clearProperty("freeway.http.server.port");
        try (AppConfig cfg = load()) {
            assertNull(System.getProperty("freeway.db.url"), "AppConfigLoader 不得写全局 sysprop");
            assertNull(System.getProperty("freeway.http.server.port"));
            // 但容器链内仍可解析——默认值在 provider tier 而非 JVM 环境
            assertNotNull(symbolsOf(cfg).resolve("freeway.db.url"));
        }
    }

    private AppConfig load() {
        return AppConfigLoader.load(getClass().getClassLoader());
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
