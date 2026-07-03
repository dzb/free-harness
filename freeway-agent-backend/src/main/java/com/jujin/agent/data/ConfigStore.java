package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Reads {@code ~/.freeway-agent/config.json} — single source of truth
 * for all config file access across the application.
 */
public final class ConfigStore {

    private static final Path FILE = Path.of(
        System.getProperty("user.home"), ".freeway-agent", "config.json");

    private ConfigStore() {}

    /** Get a value from config.json, or null if not found. */
    public static String get(String key) {
        try {
            if (Files.exists(FILE)) {
                JsonObject obj = JsonUtils.parseObject(Files.readString(FILE));
                if (obj != null) return obj.getString(key);
            }
        } catch (IOException ignored) {}
        return null;
    }

    /**
     * Resolve an API key: sysprop → env → config.json,
     * with DEEPSEEK_API_KEY fallback at each level.
     */
    public static String resolveApiKey() {
        for (String candidate : new String[]{"LLM_API_KEY", "DEEPSEEK_API_KEY"}) {
            String v = System.getProperty(candidate);
            if (v != null && !v.isBlank()) return v;
            v = System.getProperty("FREEWAY_" + candidate);
            if (v != null && !v.isBlank()) return v;
            v = System.getenv(candidate);
            if (v != null && !v.isBlank()) return v;
            v = System.getenv("FREEWAY_" + candidate);
            if (v != null && !v.isBlank()) return v;
            v = ConfigStore.get(candidate);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }
}
