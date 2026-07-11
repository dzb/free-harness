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

    /** Resolve INFOWAY_API_KEY: sysprop → env → config.json. */
    public static String resolveInfowayApiKey() {
        return resolve("INFOWAY_API_KEY");
    }

    /** Resolve NOTIFY_WEBHOOK_URL: sysprop → env → config.json. */
    public static String resolveNotifyWebhookUrl() {
        return resolve("NOTIFY_WEBHOOK_URL");
    }

    /** Get boolean from env or config.json. */
    public static boolean getBoolean(String key, boolean defaultValue) {
        String s = System.getenv(key);
        if (s != null && !s.isBlank()) return "true".equalsIgnoreCase(s) || "1".equals(s);
        String cfg = get(key);
        if (cfg != null && !cfg.isBlank()) return "true".equalsIgnoreCase(cfg) || "1".equals(cfg);
        return defaultValue;
    }

    /** 诊股辩论压缩开关 — env DIAGNOSIS_DEBATE_COMPRESS / config.json diagnosis.debateCompress. */
    public static boolean isDiagnosisDebateCompress() {
        if (getBoolean("DIAGNOSIS_DEBATE_COMPRESS", false)) return true;
        String cfg = get("diagnosis");
        if (cfg != null) {
            try {
                var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(cfg);
                if (obj != null) {
                    Boolean v = obj.getBoolean("debateCompress");
                    if (v != null) return v;
                }
            } catch (Exception ignored) {}
        }
        return false;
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
        v = ConfigStore.get(key);
        return v;
    }
}
