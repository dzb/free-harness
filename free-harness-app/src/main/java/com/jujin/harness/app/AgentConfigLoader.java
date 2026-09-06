package com.jujin.harness.app;

import com.jujin.freeway.boot.AppConfig;
import com.jujin.freeway.boot.AppConfigDefault;
import com.jujin.freeway.boot.ConfigLoader;
import com.jujin.freeway.boot.internal.ConfigLoaderDefault;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * The application's sole config <em>provider</em>. Reads {@code ~/.free-harness/config.json}
 * (lowest priority), delegates to {@link ConfigLoaderDefault} for the standard cascade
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

    /** {@code ~/.free-harness/config.json} — resolved per call so tests can redirect user.home. */
    private static Path configFile() {
        return Path.of(System.getProperty("user.home"), ".free-harness", "config.json");
    }

    /** Keys whose value must reflect the full cascade (FREEWAY_ prefix + DEEPSEEK fallback). */
    private static final String[] API_KEYS = {
        "LLM_API_KEY", "INFOWAY_API_KEY", "NOTIFY_WEBHOOK_URL"
    };

    @Override
    public AppConfig load(ClassLoader loader, String... args) {
        AppConfig standard = new ConfigLoaderDefault().load(loader, args);

        Map<String, String> jsonConfig = loadJsonConfig();

        // Merge: jsonConfig (lowest) → standard (highest wins)
        Map<String, String> merged = new LinkedHashMap<>();
        merged.putAll(jsonConfig);
        merged.putAll(standard.snapshot());

        // Restore the app-documented cascade (sysprop → FREEWAY_sysprop → env → files → config.json).
        // freeway 1.3.6's ConfigLoaderDefault only folds env/files/CLI args, so JVM -D values
        // (AgentApp.setDefault defaults, operator overrides) must be overlaid explicitly.
        overlaySystemProperties(merged);

        // Complete api keys via the full cascade so @Value covers FREEWAY_/DEEPSEEK variants too.
        for (String key : API_KEYS) {
            String v = "LLM_API_KEY".equals(key)
                ? ConfigBootstrap.resolveApiKey()
                : ConfigBootstrap.resolve(key);
            if (v != null && !v.isBlank()) merged.put(key, v);
        }

        List<String> profiles = standard.profiles();
        return new AppConfigDefault(Map.copyOf(merged), profiles);
    }

    /**
     * Fold JVM system properties into the merged map at the top of the cascade:
     * {@code FREEWAY_*} first (converted like env vars), then plain dotted
     * {@code freeway.*} and app-level (no-dot) keys, so the plain form wins.
     */
    private static void overlaySystemProperties(Map<String, String> merged) {
        Properties props = System.getProperties();
        for (String key : props.stringPropertyNames()) {
            if (key.startsWith("FREEWAY_")) {
                merged.put("freeway." + key.substring("FREEWAY_".length())
                    .toLowerCase(Locale.ROOT).replace('_', '.'), props.getProperty(key));
            }
        }
        for (String key : props.stringPropertyNames()) {
            if (key.startsWith("freeway.") || key.indexOf('.') < 0) {
                merged.put(key, props.getProperty(key));
            }
        }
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
