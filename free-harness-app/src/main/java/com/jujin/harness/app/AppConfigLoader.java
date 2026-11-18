package com.jujin.harness.app;

import com.jujin.freeway.boot.AppConfig;
import com.jujin.freeway.boot.internal.ConfigCascade;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The application's {@link AppConfig}. Delegates to {@link ConfigCascade} for the
 * standard framework cascade (application.* → profile variants → {@code FREEWAY_*} env →
 * CLI args) and slots the app's own tiers into the container's symbol chain, so that
 * {@code @Symbol}/{@code @Symbol} alone is sufficient for every consumer in every layer —
 * no layer needs to reach into a config utility.
 *
 * <p>The chain reads values in ascending {@link SymbolProvider#order() order}; this config
 * contributes two tiers of its own on top of the framework's:
 * <ul>
 *   <li>{@link ApiKeyCompletionProvider} at order 15 (between env and files, the same
 *       slot freeway-cloud reserves for its secret store): completes
 *       {@code LLM_API_KEY} and {@code NOTIFY_WEBHOOK_URL} from the full
 *       {@link ConfigBootstrap} cascade, which folds in the {@code FREEWAY_*} prefix and
 *       the {@code DEEPSEEK_API_KEY} fallback that a plain key lookup would miss.</li>
 *   <li>{@code ~/.free-harness/config.json} at order 30 (below the file tier): nested
 *       objects are recursively flattened (e.g. {@code {"diagnosis":{"debateCompress":true}}}
 *       → key {@code diagnosis.debateCompress}), with an UPPER_SNAKE alias
 *       ({@code DIAGNOSIS_DEBATE_COMPRESS}) so the env form and the file form resolve
 *       through the same {@code @Symbol} key.</li>
 * </ul>
 *
 * <p>Priority (low → high): config.json → application.* → application-{profile}.* →
 * API-key completion → {@code FREEWAY_*} env → JVM {@code -D} (the container seeds the
 * system-properties tier) → CLI args.
 *
 * <p>{@link #keys()} reports the tiers' key names so boot's unknown-key check covers
 * them: a configured {@code freeway.*} key no module reads is reported with its
 * nearest spelling, instead of the app running silently on a default.
 */
public final class AppConfigLoader implements AppConfig {

    /** App's API-key completion tier: between the framework's env (10) and file (20) tiers. */
    private static final int TIER_API_COMPLETION = 15;
    /** App's config.json tier: below the framework's file tier (20) — the documented lowest tier. */
    private static final int TIER_APP_JSON = 30;
    /**
     * App 默认值 tier：全链最低（config.json 之下）——只在所有配置层都没定义时兜底
     * （审计 2026-11-19 F2：此前 AgentApp.setDefault 写全局系统属性实现"默认值"，
     * 泄漏进 JVM 生命周期——同进程后续容器/测试会继承，且让优先级推理不可靠）。
     */
    private static final int TIER_APP_DEFAULTS = 40;

    /** {@code ~/.free-harness/config.json} — resolved per call so tests can redirect user.home. */
    private static Path configFile() {
        return com.jujin.harness.market.DataLayout.configJson();
    }

    private final AppConfig standard;
    /** Flattened config.json — loaded once, immutable snapshot. */
    private final Map<String, String> json;

    private AppConfigLoader(ClassLoader loader, String... args) {
        this.standard = ConfigCascade.load(loader, args);
        this.json = loadJsonConfig();
    }

    /** Build the app config over the standard cascade plus the app's own tiers. */
    public static AppConfig load(ClassLoader loader, String... args) {
        return new AppConfigLoader(loader, args);
    }

    @Override
    public List<String> profiles() {
        return standard.profiles();
    }

    @Override
    public List<SymbolProvider> providers() {
        List<SymbolProvider> providers = new ArrayList<>(standard.providers());
        providers.add(new ApiKeyCompletionProvider());
        providers.add(SymbolProvider.of(() -> json, TIER_APP_JSON));
        providers.add(SymbolProvider.of(AppDefaultsProvider::defaults, TIER_APP_DEFAULTS));
        return List.copyOf(providers);
    }

    /**
     * The declared key universe across every tier this config owns — the framework
     * cascade's (delegated, so its CLI/env/file tiers stay in the check) plus the
     * app's own config.json keys. Boot validates this against the {@code KnownKeys}
     * vocabularies modules contribute and warns about a {@code freeway.*} key nothing
     * reads; not reporting the app's tier would silently exempt exactly the keys this
     * app adds most. Names only, no values — {@code config.json} may hold secrets.
     */
    @Override
    public Set<String> keys() {
        Set<String> keys = new HashSet<>(standard.keys());
        keys.addAll(json.keySet());
        return Set.copyOf(keys);
    }

    @Override
    public void close() {
        standard.close();
    }

    /**
     * App 兜底默认值（最低优先级 tier）——DB 路由/端口只在 sysprop/env/文件/config.json
     * 全都没配置时生效。静态 map（值惰性求值），不再写全局系统属性。
     */
    private static final class AppDefaultsProvider {

        private static Map<String, String> defaults() {
            return Map.of(
                "freeway.db.url",
                    com.jujin.harness.market.DataLayout.sqliteUrl(
                        com.jujin.harness.market.DataLayout.marketDb()) + "&foreign_keys=ON",
                "freeway.db.username", "sa",
                "freeway.db.password", "",
                "freeway.http.server.port", "0");
        }
    }

    /**
     * Completes the API-key family from the full app cascade (sysprop → FREEWAY_ sysprop →
     * env → FREEWAY_ env → config.json). A plain key lookup would answer env/file values
     * only and miss the {@code FREEWAY_} prefix variants and the {@code DEEPSEEK_API_KEY}
     * fallback, so {@code @Symbol("${LLM_API_KEY:}")} alone would not cover them.
     */
    private static final class ApiKeyCompletionProvider implements SymbolProvider {

        @Override
        public String lookup(String name) {
            String v = switch (name) {
                case "LLM_API_KEY" -> ConfigBootstrap.resolveApiKey();
                // 轮次 5 修复 #2：SEARCH_API_KEY 缺省回退 LLM key（docs/configuration.md
                // 声明的语义此前未实现——deepseek 搜索后端静默禁用）
                case "SEARCH_API_KEY" -> ConfigBootstrap.resolve("SEARCH_API_KEY") != null
                    ? ConfigBootstrap.resolve("SEARCH_API_KEY")
                    : ConfigBootstrap.resolveApiKey();
                case "NOTIFY_WEBHOOK_URL", "LLM_MAX_CONCURRENCY" -> ConfigBootstrap.resolve(name);
                default -> null;
            };
            return v == null || v.isBlank() ? null : v;
        }

        @Override
        public int order() {
            return TIER_API_COMPLETION;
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
            Object value = obj.get(key);
            if (value instanceof JsonObject nested) {
                flatten(nested, path, out);
            } else if (value != null) {
                String s = String.valueOf(value);
                out.put(path, s);
                if (path.contains(".")) out.putIfAbsent(toEnvStyle(path), s);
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
