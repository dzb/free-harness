package com.jujin.harness.diagnosis;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.harness.kernel.ApiKeySanitizer;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.kernel.config.ConfigFile;
import com.jujin.harness.kernel.config.LlmProviders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * LLM 运行时配置单一持有者（key / baseUrl / provider / 三档模型 / thinking 模式）。
 *
 * <p>启动时从 {@code @Symbol} 快照初始化；{@code POST /api/setup/llm} 热更新。
 * 同时按 1s 节流检查当前生效的配置文件（{@code config.toml} 优先，回退
 * {@code config.json}）的 mtime：手工编辑后无需重启——这是 2026-12-02 的修复，
 * 此前手工改文件后进程仍用旧 key，表现为「配置里已是有效 key，聊天仍 401」。
 *
 * <p>模型也在运行时解析（不再是构造期 final）：换供应商/模型保存后立即生效。
 * thinking 档是否发送 {@code {"thinking":{"type":"enabled"}}} 由
 * {@link #thinkingEnabled()} 决定，避免非 DeepSeek/兼容网关因未知字段 400。
 *
 * <p>显式环境变量/系统属性覆盖存在时不跟随文件（与 ConfigBootstrap 优先级一致）。
 */
public final class LlmRuntimeConfig {

    private static final Logger LOG = LoggerFactory.getLogger(LlmRuntimeConfig.class);

    /** 文件变更检查间隔：手动编辑 ≤1s 生效，又不会每个请求都 stat。 */
    static final long RELOAD_CHECK_INTERVAL_MS = 1_000;

    public static final String DEFAULT_BASE_URL = LlmProviders.DEFAULT_BASE_URL;
    public static final String DEFAULT_FAST_MODEL = LlmProviders.DEFAULT_FAST_MODEL;
    public static final String DEFAULT_DEEP_MODEL = LlmProviders.DEFAULT_DEEP_MODEL;
    public static final String DEFAULT_THINKING_MODE = "auto";

    private volatile String apiKey;
    private volatile String baseUrl;
    private volatile String providerId;
    private volatile String fastModel;
    private volatile String deepModel;
    private volatile String thinkingModel;
    private volatile String thinkingMode;

    /** 启动快照：文件里删掉某个键时回退到它（而不是让上一次的值粘住）。 */
    private final String bootBaseUrl;
    private final String bootProviderId;
    private final String bootFastModel;
    private final String bootDeepModel;
    private final String bootThinkingModel;
    private final String bootThinkingMode;

    private final Path configDir;
    private final boolean reloadFromFile;
    private volatile String activePath;
    private volatile long configStamp;
    private volatile long lastReloadCheckMs;

    /** 容器注入（@Symbol 快照）；配置文件变更检测开启。 */
    @Inject
    public LlmRuntimeConfig(
        @Symbol("${LLM_API_KEY:}") String apiKey,
        @Symbol("${LLM_BASE_URL:" + LlmProviders.DEFAULT_BASE_URL + "}") String baseUrl,
        @Symbol("${LLM_PROVIDER:}") String providerId,
        @Symbol("${LLM_FAST_MODEL:" + LlmProviders.DEFAULT_FAST_MODEL + "}") String fastModel,
        @Symbol("${LLM_DEEP_MODEL:" + LlmProviders.DEFAULT_DEEP_MODEL + "}") String deepModel,
        @Symbol("${LLM_THINKING_MODEL:}") String thinkingModel,
        @Symbol("${LLM_THINKING_MODE:auto}") String thinkingMode
    ) {
        this(apiKey, baseUrl, providerId, fastModel, deepModel, thinkingModel, thinkingMode,
            DataLayout.configDir(), !explicitKeyOverride());
    }

    /** 显式构造（测试/嵌入）：{@code configDir} 非空且 {@code reloadFromFile} 为 true 时跟随文件。 */
    public LlmRuntimeConfig(String apiKey, String baseUrl, String providerId,
                            String fastModel, String deepModel, String thinkingModel,
                            String thinkingMode, Path configDir, boolean reloadFromFile) {
        this.apiKey = normalize(apiKey);
        if (ApiKeySanitizer.changed(apiKey, this.apiKey)) {
            LOG.warn(ApiKeySanitizer.warning("LLM_API_KEY", apiKey, this.apiKey));
        }
        this.baseUrl = HttpLlmClient.resolveBaseUrl(baseUrl);
        this.providerId = providerId == null ? "" : providerId.trim();
        this.fastModel = valueOr(fastModel, DEFAULT_FAST_MODEL);
        this.deepModel = valueOr(deepModel, DEFAULT_DEEP_MODEL);
        this.thinkingModel = thinkingModel == null ? "" : thinkingModel.trim();
        this.thinkingMode = valueOr(thinkingMode, DEFAULT_THINKING_MODE).toLowerCase();
        this.bootBaseUrl = this.baseUrl;
        this.bootProviderId = this.providerId;
        this.bootFastModel = this.fastModel;
        this.bootDeepModel = this.deepModel;
        this.bootThinkingModel = this.thinkingModel;
        this.bootThinkingMode = this.thinkingMode;
        this.configDir = configDir;
        this.reloadFromFile = reloadFromFile && configDir != null;
        // 构造时先读一遍文件：@Symbol 已含文件层，但显式构造/热加载需要自洽快照
        if (this.reloadFromFile) maybeReloadFromFile();
    }

    /** 兼容旧构造（无文件跟随）：仅 key/baseUrl。 */
    public LlmRuntimeConfig(String apiKey, String baseUrl, Path configDir, boolean reloadFromFile) {
        this(apiKey, baseUrl, "", DEFAULT_FAST_MODEL, DEFAULT_DEEP_MODEL, "",
            DEFAULT_THINKING_MODE, configDir, reloadFromFile);
    }

    public String apiKey() {
        maybeReloadFromFile();
        return apiKey;
    }

    public String baseUrl() {
        maybeReloadFromFile();
        return baseUrl;
    }

    public boolean configured() {
        maybeReloadFromFile();
        return apiKey != null && !apiKey.isBlank();
    }

    /** 显式 provider id；未配置时按 baseUrl 推断。 */
    public String providerId() {
        maybeReloadFromFile();
        return providerId.isBlank() ? detectProvider(baseUrl) : providerId;
    }

    public String fastModel() {
        maybeReloadFromFile();
        return fastModel;
    }

    public String deepModel() {
        maybeReloadFromFile();
        return deepModel;
    }

    public String thinkingModel() {
        maybeReloadFromFile();
        return thinkingModel.isBlank() ? deepModel : thinkingModel;
    }

    public String thinkingMode() {
        maybeReloadFromFile();
        return thinkingMode;
    }

    /** thinking 档是否发送 reasoning 参数（auto 只对已知支持的供应商开启）。 */
    public boolean thinkingEnabled() {
        maybeReloadFromFile();
        return switch (thinkingMode) {
            case "on", "enabled", "true" -> true;
            case "off", "disabled", "false" -> false;
            default -> isThinkingProvider(providerId(), baseUrl);
        };
    }

    /** 显式热更新（key/baseUrl）；其它字段保持。 */
    public synchronized void update(String apiKey, String baseUrl) {
        update(apiKey, baseUrl, null, null, null, null, null);
    }

    /**
     * 热更新：null 表示保留现值；空串对模型/模式也表示保留（避免 /setup
     * 只改 key 时把已有模型清空）。
     */
    public synchronized void update(String apiKey, String baseUrl, String providerId,
                                    String fastModel, String deepModel, String thinkingModel,
                                    String thinkingMode) {
        if (apiKey != null) this.apiKey = normalize(apiKey);
        if (baseUrl != null && !baseUrl.isBlank()) {
            this.baseUrl = HttpLlmClient.resolveBaseUrl(baseUrl.trim());
        }
        if (providerId != null && !providerId.isBlank()) this.providerId = providerId.trim();
        if (fastModel != null && !fastModel.isBlank()) this.fastModel = fastModel.trim();
        if (deepModel != null && !deepModel.isBlank()) this.deepModel = deepModel.trim();
        if (thinkingModel != null && !thinkingModel.isBlank()) {
            this.thinkingModel = thinkingModel.trim();
        }
        if (thinkingMode != null && !thinkingMode.isBlank()) {
            this.thinkingMode = thinkingMode.trim().toLowerCase();
        }
        rememberActiveFile();
    }

    /** 脱敏展示：只保留末 4 位。 */
    public String masked() {
        maybeReloadFromFile();
        return mask(apiKey);
    }

    private static String mask(String key) {
        return key != null && key.length() > 4 ? "…" + key.substring(key.length() - 4) : "null";
    }

    /** 记录当前生效文件，避免下一次检查把刚写入的值再读一遍。 */
    private void rememberActiveFile() {
        var active = activeFile();
        activePath = active != null ? active.path().toString() : null;
        configStamp = active != null ? stamp(active.path()) : -1;
    }

    private ConfigFile.Active activeFile() {
        if (!reloadFromFile) return null;
        return ConfigFile.resolve(configDir);
    }

    /**
     * 文件变化 → 重读 key/baseUrl/provider/模型/thinking；只覆盖文件里存在的非空键。
     * 节流 1s；解析/读取失败保留当前值。
     */
    private synchronized void maybeReloadFromFile() {
        if (!reloadFromFile) return;
        long now = System.currentTimeMillis();
        if (now - lastReloadCheckMs < RELOAD_CHECK_INTERVAL_MS) return;
        lastReloadCheckMs = now;
        try {
            var active = activeFile();
            if (active == null || !active.exists()) return;
            String path = active.path().toString();
            long stamp = stamp(active.path());
            if (path.equals(activePath) && stamp == configStamp) return;
            Map<String, String> flat = ConfigFile.readFlat(active);
            activePath = path;
            configStamp = stamp;

            String key = flat.get("LLM_API_KEY");
            if (key == null || key.isBlank()) key = flat.get("DEEPSEEK_API_KEY");
            if (key != null && !key.isBlank()) {
                String clean = normalize(key);
                if (!clean.isBlank() && !clean.equals(apiKey)) {
                    apiKey = clean;
                    LOG.info("[runtime] config changed — LLM key reloaded (masked {})", mask(clean));
                }
            }
            // 文件里存在且非空 → 用文件值；删掉该键 → 回退启动快照，避免“上一次的值粘住”
            if (!explicit("LLM_BASE_URL")) {
                String v = value(flat, "LLM_BASE_URL");
                baseUrl = v != null ? HttpLlmClient.resolveBaseUrl(v) : bootBaseUrl;
            }
            if (!explicit("LLM_PROVIDER")) {
                String v = value(flat, "LLM_PROVIDER");
                providerId = v != null ? v : bootProviderId;
            }
            if (!explicit("LLM_FAST_MODEL")) {
                String v = value(flat, "LLM_FAST_MODEL");
                fastModel = v != null ? v : bootFastModel;
            }
            if (!explicit("LLM_DEEP_MODEL")) {
                String v = value(flat, "LLM_DEEP_MODEL");
                deepModel = v != null ? v : bootDeepModel;
            }
            if (!explicit("LLM_THINKING_MODEL")) {
                String v = value(flat, "LLM_THINKING_MODEL");
                thinkingModel = v != null ? v : bootThinkingModel;
            }
            if (!explicit("LLM_THINKING_MODE")) {
                String v = value(flat, "LLM_THINKING_MODE");
                thinkingMode = v != null ? v.toLowerCase() : bootThinkingMode;
            }
        } catch (Exception e) {
            LOG.debug("[runtime] config reload skipped: {}", e.getMessage());
        }
    }

    private static String value(Map<String, String> flat, String key) {
        String v = flat.get(key);
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static boolean explicit(String key) {
        String prop = System.getProperty(key);
        if (prop != null && !prop.isBlank()) return true;
        String fprop = System.getProperty("FREEWAY_" + key);
        if (fprop != null && !fprop.isBlank()) return true;
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) return true;
        String fenv = System.getenv("FREEWAY_" + key);
        return fenv != null && !fenv.isBlank();
    }

    private static long stamp(Path file) {
        try {
            return file != null && Files.isRegularFile(file)
                ? Files.getLastModifiedTime(file).toMillis() : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /** 按 baseUrl 推断 provider（与配置中心目录保持一致的常见主机）。 */
    static String detectProvider(String baseUrl) {
        var p = LlmProviders.detect(baseUrl);
        return p != null ? p.id() : "custom";
    }

    private static boolean isThinkingProvider(String provider, String baseUrl) {
        String p = provider == null ? "" : provider.toLowerCase();
        if (p.equals("deepseek") || p.equals("mimo")) return true;
        String u = baseUrl == null ? "" : baseUrl.toLowerCase();
        return u.contains("deepseek") || u.contains("xiaomimimo") || u.contains("mimo");
    }

    private static String valueOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    /**
     * 显式环境变量/系统属性（含 {@code FREEWAY_} 前缀与 {@code DEEPSEEK_API_KEY} 回退）
     * 存在时不跟随文件——与 ConfigBootstrap 的优先级一致。
     */
    private static boolean explicitKeyOverride() {
        for (String key : new String[] {
            "LLM_API_KEY", "FREEWAY_LLM_API_KEY", "DEEPSEEK_API_KEY", "FREEWAY_DEEPSEEK_API_KEY"
        }) {
            String prop = System.getProperty(key);
            if (prop != null && !prop.isBlank()) return true;
            String env = System.getenv(key);
            if (env != null && !env.isBlank()) return true;
        }
        return false;
    }

    private static String normalize(String value) {
        return ApiKeySanitizer.sanitize(value);
    }
}
