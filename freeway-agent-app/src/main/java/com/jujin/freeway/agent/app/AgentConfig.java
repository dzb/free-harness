package com.jujin.freeway.agent.app;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Unified agent configuration loaded from ~/.freeway-agent/config.json.
 * Falls back to system properties / env vars when file is missing.
 */
public final class AgentConfig {

    private final JsonObject cfg;

    public AgentConfig() {
        JsonObject loaded = null;
        Path file = Path.of(System.getProperty("user.home"), ".freeway-agent", "config.json");
        if (Files.exists(file)) {
            try { loaded = JsonUtils.parseObject(Files.readString(file)); }
            catch (IOException ignored) {}
        }
        this.cfg = loaded != null ? loaded : JsonUtils.parseObject("{}");
    }

    public int getInt(String key, int defaultVal) {
        // 1) system property 2) env var 3) config file 4) default
        String sysProp = System.getProperty(key);
        if (sysProp != null) return Integer.parseInt(sysProp);
        String env = System.getenv(key);
        if (env != null) return Integer.parseInt(env);
        if (cfg != null) {
            Integer val = cfg.getInt(key);
            if (val != null) return val;
        }
        return defaultVal;
    }

    public String getString(String key, String defaultVal) {
        String sysProp = System.getProperty(key);
        if (sysProp != null) return sysProp;
        String env = System.getenv(key);
        if (env != null) return env;
        if (cfg != null) {
            String val = cfg.getString(key);
            if (val != null && !val.isBlank()) return val;
        }
        return defaultVal;
    }
}
