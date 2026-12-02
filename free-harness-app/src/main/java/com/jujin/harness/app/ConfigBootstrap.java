package com.jujin.harness.app;

import com.jujin.harness.kernel.config.ConfigFile;

import java.io.IOException;
import java.nio.file.Path;

/**
 * App-owned config resolution core.
 *
 * <p>The application entry point is the sole config <em>provider</em>: this class
 * holds the resolution cascade, and {@link AppConfigLoader} uses it to complete
 * the {@code AppConfig} that every layer then consumes via {@code @Symbol}/injection.
 *
 * <p>The only direct callers are pre-container bind-time gates (where the IoC
 * container — and thus {@code AppConfig} — does not exist yet). Everything that runs
 * after startup should read config through {@code @Symbol}, not this class.
 *
 * <p>Cascade for a key: {@code sysprop → FREEWAY_sysprop → env → FREEWAY_env → config.json}.
 */
public final class ConfigBootstrap {

    private ConfigBootstrap() {}

    /** 当前生效的配置文件（config.toml 优先，回退 config.json）。 */
    private static Path configFile() {
        return ConfigFile.resolve(com.jujin.harness.kernel.DataLayout.configDir()).path();
    }

    /** Read a value from the active config file (flat dotted key), or null. */
    public static String get(String key) {
        try {
            var active = ConfigFile.resolve(com.jujin.harness.kernel.DataLayout.configDir());
            if (!active.exists()) return null;
            return ConfigFile.readFlat(active).get(key);
        } catch (IOException ignored) {
            return null;
        }
    }

    /** Resolve any key via cascade: sysprop → FREEWAY_sysprop → env → FREEWAY_env → config.json. */
    public static String resolve(String key) {
        String v = System.getProperty(key);
        if (v != null && !v.isBlank()) return v;
        v = System.getProperty("FREEWAY_" + key);
        if (v != null && !v.isBlank()) return v;
        v = System.getenv(key);
        if (v != null && !v.isBlank()) return v;
        v = System.getenv("FREEWAY_" + key);
        if (v != null && !v.isBlank()) return v;
        return get(key);
    }

    /**
     * Resolve the LLM API key: {@code LLM_API_KEY} then {@code DEEPSEEK_API_KEY},
     * each through the full cascade. Returns null if none is set.
     */
    public static String resolveApiKey() {
        for (String candidate : new String[] {"LLM_API_KEY", "DEEPSEEK_API_KEY"}) {
            String v = resolve(candidate);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }
}
