package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Resolves the API key for LLM access, with LLM_API_KEY → DEEPSEEK_API_KEY fallback.
 * Writes a default config.json on first run so users know what keys are available.
 */
public final class AgentConfig {

    private final String apiKey;

    public AgentConfig() {
        Path dir = Path.of(System.getProperty("user.home"), ".freeway-agent");
        Path file = dir.resolve("config.json");

        // Write defaults on first run
        if (!Files.exists(file)) {
            writeDefaults(dir, file);
        }

        // Resolve API key: system property → env → config file
        this.apiKey = pick(
            System.getProperty("LLM_API_KEY"), System.getenv("LLM_API_KEY"),
            System.getProperty("DEEPSEEK_API_KEY"), System.getenv("DEEPSEEK_API_KEY"),
            readFromFile(file, "LLM_API_KEY"),
            readFromFile(file, "DEEPSEEK_API_KEY"));
    }

    public String apiKey() { return apiKey; }

    private static String pick(String... values) {
        for (var v : values) if (v != null && !v.isBlank()) return v;
        return "";
    }

    private static String readFromFile(Path file, String key) {
        try {
            if (Files.exists(file)) {
                JsonObject obj = JsonUtils.parseObject(Files.readString(file));
                if (obj != null) {
                    String v = obj.getString(key);
                    if (v != null && !v.isBlank()) return v;
                }
            }
        } catch (IOException ignored) {}
        return null;
    }

    private static void writeDefaults(Path dir, Path file) {
        try {
            Files.createDirectories(dir);
            Files.writeString(file, """
            {
              "LLM_API_KEY": "",
              "DEEPSEEK_API_KEY": "",
              "LLM_BASE_URL": "https://api.deepseek.com/v1",
              "LLM_BACKUP_URL": "",
              "LLM_FAST_MODEL": "deepseek-v4-flash",
              "LLM_DEEP_MODEL": "deepseek-v4-pro",
              "DIAGNOSIS_DEBATE_ROUNDS": 3,
              "DIAGNOSIS_RISK_ROUNDS": 2,
              "MEMORY_MAX_ENTRIES": 50
            }""");
        } catch (IOException ignored) {}
    }
}
