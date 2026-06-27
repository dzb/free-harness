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
        Path dir = Path.of(System.getProperty("user.home"), ".freeway-agent");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
        Path file = dir.resolve("config.json");
        JsonObject loaded = null;
        if (Files.exists(file)) {
            try { loaded = JsonUtils.parseObject(Files.readString(file)); }
            catch (IOException ignored) {}
        } else {
            // Generate default config on first run
            String defaults = """
            {
              "DIAGNOSIS_DEBATE_ROUNDS": 3,
              "DIAGNOSIS_RISK_ROUNDS": 2,
              "MEMORY_MAX_ENTRIES": 50,
              "LLM_BASE_URL": "https://api.deepseek.com/v1",
              "LLM_FAST_MODEL": "deepseek-v4-flash",
              "LLM_DEEP_MODEL": "deepseek-v4-pro",
              "DEEPSEEK_API_KEY": ""
            }""";
            try { Files.writeString(file, defaults); }
            catch (IOException ignored) {}
        }
        if (loaded == null && Files.exists(file)) {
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
