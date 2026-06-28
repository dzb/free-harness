package com.jujin.agent.app;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.data.DataModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpModule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class AgentApp {
    private static final Path CONFIG_FILE = Path.of(
        System.getProperty("user.home"), ".freeway-agent", "config.json");

    public static void main(String[] args) throws Exception {
        var app = FreewayApp.of(
                new HttpModule(),
                new AppModule(),
                new DataModule(),
                new AnalysisModule()
            )
            .config(new AgentConfigLoader())
            .start();

        System.out.println("Freeway Agent started on http://localhost:8080");
        System.out.println("  LLM: " + (isLlmReady() ? "enabled" : "disabled"));
    }

    /** Mirrors @Value("${LLM_API_KEY:${DEEPSEEK_API_KEY:}}") resolution:
     *  sysprop → env → config.json, with DEEPSEEK_API_KEY fallback at each level. */
    private static boolean isLlmReady() {
        return resolveApiKey() != null;
    }

    private static String resolveApiKey() {
        // LLM_API_KEY first, then DEEPSEEK_API_KEY fallback
        for (String key : new String[]{"LLM_API_KEY", "DEEPSEEK_API_KEY"}) {
            String v = System.getProperty(key);
            if (v != null && !v.isBlank()) return v;
            v = System.getenv(key);
            if (v != null && !v.isBlank()) return v;
            v = readFromConfigFile(key);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private static String readFromConfigFile(String key) {
        try {
            if (Files.exists(CONFIG_FILE)) {
                JsonObject obj = JsonUtils.parseObject(Files.readString(CONFIG_FILE));
                if (obj != null) return obj.getString(key);
            }
        } catch (IOException ignored) {}
        return null;
    }
}
