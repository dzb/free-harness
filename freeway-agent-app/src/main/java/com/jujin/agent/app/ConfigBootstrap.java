package com.jujin.agent.app;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * App-owned config resolution core.
 *
 * <p>The application entry point is the sole config <em>provider</em>: this class
 * holds the resolution cascade, and {@link AgentConfigLoader} uses it to complete
 * the {@code AppConfig} that every layer then consumes via {@code @Value}/injection.
 *
 * <p>The only direct callers are pre-container bind-time gates (where the IoC
 * container — and thus {@code AppConfig} — does not exist yet). Everything that runs
 * after startup should read config through {@code @Value}, not this class.
 *
 * <p>Cascade for a key: {@code sysprop → FREEWAY_sysprop → env → FREEWAY_env → config.json}.
 */
public final class ConfigBootstrap {

    private ConfigBootstrap() {}

    /** {@code ~/.freeway-agent/config.json} — resolved per call so tests can redirect user.home. */
    private static Path configFile() {
        return Path.of(System.getProperty("user.home"), ".freeway-agent", "config.json");
    }

    /** Read a top-level value from config.json, or null if absent/unreadable. */
    public static String get(String key) {
        try {
            Path file = configFile();
            if (Files.exists(file)) {
                JsonObject obj = JsonUtils.parseObject(Files.readString(file));
                if (obj != null) return obj.getString(key);
            }
        } catch (IOException ignored) {}
        return null;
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
