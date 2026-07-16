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

/**
 * The application's sole config <em>provider</em>. Reads {@code ~/.freeway-agent/config.json}
 * (lowest priority), delegates to {@link BootConfigLoader} for the standard cascade
 * (application.properties → profile files → FREEWAY_* env → CLI args), then <b>completes</b>
 * the resulting {@link AppConfig} so that {@code @Value}/{@code @Symbol} alone is sufficient
 * for every consumer in every layer — no layer needs to reach into a config utility.
 *
 * <p>Completion done here (all only ADD keys, never override a higher-priority value):
 * <ul>
 *   <li>Nested config.json objects are recursively flattened (e.g.
 *       {@code {"diagnosis":{"debateCompress":true}}} → key {@code diagnosis.debateCompress}),
 *       with an UPPER_SNAKE alias ({@code DIAGNOSIS_DEBATE_COMPRESS}) so the env form and the
 *       file form resolve through the same {@code @Value} key.</li>
 *   <li>{@code LLM_API_KEY}/{@code INFOWAY_API_KEY}/{@code NOTIFY_WEBHOOK_URL} are filled from the
 *       full {@link ConfigBootstrap} cascade, which folds in the {@code FREEWAY_*} prefix and the
 *       {@code DEEPSEEK_API_KEY} fallback that a plain key lookup would miss.</li>
 * </ul>
 *
 * <p>Priority (low → high): config.json → application.* → application-{profile}.* →
 * {@code FREEWAY_*} env → CLI args.
 */
public final class AgentConfigLoader implements ConfigLoader {

    /** {@code ~/.freeway-agent/config.json} — resolved per call so tests can redirect user.home. */
    private static Path configFile() {
        return Path.of(System.getProperty("user.home"), ".freeway-agent", "config.json");
    }

    /** Keys whose value must reflect the full cascade (FREEWAY_ prefix + DEEPSEEK fallback). */
    private static final String[] API_KEYS = {
        "LLM_API_KEY", "INFOWAY_API_KEY", "NOTIFY_WEBHOOK_URL"
    };

    @Override
    public AppConfig load(ClassLoader loader, String... args) {
        AppConfig standard = new BootConfigLoader().load(loader, args);

        Map<String, String> jsonConfig = loadJsonConfig();

        // Merge: jsonConfig (lowest) → standard (highest wins)
        Map<String, String> merged = new LinkedHashMap<>();
        merged.putAll(jsonConfig);
        merged.putAll(standard.asMap());

        // Complete api keys via the full cascade so @Value covers FREEWAY_/DEEPSEEK variants too.
        for (String key : API_KEYS) {
            String v = "LLM_API_KEY".equals(key)
                ? ConfigBootstrap.resolveApiKey()
                : ConfigBootstrap.resolve(key);
            if (v != null && !v.isBlank()) merged.put(key, v);
        }

        // ── H2 embedded DB defaults (only if not already configured) ──
        Path dbPath = Path.of(System.getProperty("user.home"), ".freeway-agent/data/fundamentals");
        merged.putIfAbsent("freeway.db.url",
            "jdbc:h2:file:" + dbPath + ";AUTO_SERVER=TRUE;MODE=MySQL");
        merged.putIfAbsent("freeway.db.username", "sa");
        merged.putIfAbsent("freeway.db.password", "");

        List<String> profiles = standard.profiles();
        return new AppConfigDefault(Map.copyOf(merged), profiles);
    }

    /** Load config.json into a flat map: nested objects flattened with dotted keys + UPPER_SNAKE aliases. */
    private static Map<String, String> loadJsonConfig() {
        Path file = configFile();
        if (!Files.exists(file)) return Map.of();
        try {
            JsonObject obj = JsonUtils.parseObject(Files.readString(file));
            if (obj == null) return Map.of();
            Map<String, String> flat = new LinkedHashMap<>();
            flatten(obj, "", flat);
            return flat;
        } catch (IOException e) {
            return Map.of();
        }
    }

    private static void flatten(JsonObject obj, String prefix, Map<String, String> out) {
        for (String key : obj.keySet()) {
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            JsonObject nested = obj.getObject(key);
            if (nested != null) {
                flatten(nested, path, out);
            } else {
                String value = obj.getString(key);
                if (value != null) {
                    out.put(path, value);
                    if (path.contains(".")) out.putIfAbsent(toEnvStyle(path), value);
                }
            }
        }
    }

    /** {@code diagnosis.debateCompress} → {@code DIAGNOSIS_DEBATE_COMPRESS}. */
    private static String toEnvStyle(String key) {
        StringBuilder sb = new StringBuilder();
        for (char c : key.toCharArray()) {
            if (c == '.' || c == '-') sb.append('_');
            else if (Character.isUpperCase(c)) sb.append('_').append(c);
            else sb.append(Character.toUpperCase(c));
        }
        return sb.toString().replaceAll("_+", "_");
    }
}
