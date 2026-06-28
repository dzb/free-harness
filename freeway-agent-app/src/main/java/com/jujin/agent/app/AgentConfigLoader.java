package com.jujin.agent.app;

import com.jujin.freeway.boot.AppConfig;
import com.jujin.freeway.boot.AppConfigDefault;
import com.jujin.freeway.boot.ConfigLoader;
import com.jujin.freeway.boot.internal.BootConfigLoader;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Custom ConfigLoader that reads {@code ~/.freeway-agent/config.json} as the
 * lowest-priority layer, then delegates to {@link BootConfigLoader} for the
 * standard cascade (application.properties → profile files → FREEWAY_* env → CLI args).
 *
 * <p>Priority (low → high):
 * <ol>
 *   <li>{@code ~/.freeway-agent/config.json}</li>
 *   <li>{@code application.properties} / {@code application.json}</li>
 *   <li>{@code application-{profile}.*}</li>
 *   <li>FREEWAY_* environment variables</li>
 *   <li>CLI arguments ({@code --key=value})</li>
 * </ol>
 */
public final class AgentConfigLoader implements ConfigLoader {

    private static final Path CONFIG_FILE = Path.of(
        System.getProperty("user.home"), ".freeway-agent", "config.json");

    @Override
    public AppConfig load(ClassLoader loader, String... args) {
        AppConfig standard = new BootConfigLoader().load(loader, args);

        Map<String, String> jsonConfig = loadJsonConfig();

        // Merge: jsonConfig (lowest) → standard (highest wins)
        Map<String, String> merged = new LinkedHashMap<>();
        merged.putAll(jsonConfig);
        merged.putAll(standard.asMap());

        List<String> profiles = standard.profiles();
        return new AppConfigDefault(Map.copyOf(merged), profiles);
    }

    private static Map<String, String> loadJsonConfig() {
        if (!Files.exists(CONFIG_FILE)) return Map.of();
        try {
            String raw = Files.readString(CONFIG_FILE);
            JsonObject obj = JsonUtils.parseObject(raw);
            if (obj == null) return Map.of();
            Map<String, String> flat = new LinkedHashMap<>();
            for (String key : obj.keySet()) {
                String value = obj.getString(key);
                if (value != null) flat.put(key, value);
            }
            return flat;
        } catch (IOException e) {
            return Map.of();
        }
    }
}
