package com.jujin.harness.app.boot;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.harness.diagnosis.LlmRuntimeConfig;
import com.jujin.harness.kernel.ApiKeySanitizer;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.kernel.config.ConfigFile;
import com.jujin.harness.kernel.config.LlmProviders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * `/setup` 的 LLM 配置入口（审计 2026-11-19；2026-12-02 扩展到 provider/模型）。
 *
 * <p>保存即热生效：先更新 {@link LlmRuntimeConfig}（客户端/就绪探针立即读到），
 * 再合并写回当前生效的配置文件（{@code config.toml} 优先，回退 {@code config.json}；
 * 保留其它键，原子写，POSIX 600，JSON 为 pretty 格式）。
 *
 * <p>支持只改 key 的旧调用，也支持一次性保存 provider/baseUrl/fast/deep 模型；
 * 未提供的字段按“目录默认 → 当前运行时值”补齐，不会把已有模型清空。
 */
public final class LlmSetupService {

    private static final Logger LOG = LoggerFactory.getLogger(LlmSetupService.class);

    static final int MIN_KEY_LEN = 8;
    static final int MAX_KEY_LEN = 512;
    /** 本地无鉴权端点（Ollama）的占位 key：满足非空校验，服务端通常会忽略。 */
    static final String LOCAL_KEY_PLACEHOLDER = "local-no-key";

    private final LlmRuntimeConfig credentials;
    /** 保留注入（旧调用/状态展示），模型值现在以运行时配置为准。 */
    private final SymbolSource symbols;
    private final Path configFile;

    @Inject
    public LlmSetupService(LlmRuntimeConfig credentials, SymbolSource symbols) {
        this(credentials, symbols, null);
    }

    LlmSetupService(LlmRuntimeConfig credentials, SymbolSource symbols, Path configFile) {
        this.credentials = credentials;
        this.symbols = symbols;
        this.configFile = configFile;
    }

    /** GET：只回显脱敏 key 与网关/模型名，永不返回完整 key。 */
    public Map<String, Object> status() {
        var m = new LinkedHashMap<String, Object>();
        m.put("configured", credentials.configured());
        m.put("masked", credentials.masked());
        m.put("baseUrl", credentials.baseUrl());
        m.put("providerId", credentials.providerId());
        m.put("fastModel", credentials.fastModel());
        m.put("deepModel", credentials.deepModel());
        m.put("thinkingModel", credentials.thinkingModel());
        m.put("thinkingMode", credentials.thinkingMode());
        m.put("thinkingEnabled", credentials.thinkingEnabled());
        return m;
    }

    /** 兼容旧入口：只改 key/baseUrl。 */
    public Map<String, Object> save(String apiKey, String baseUrl) throws Exception {
        return save(apiKey, baseUrl, null, null, null, null, null);
    }

    /**
     * POST：校验 → 热生效 → 持久化。
     *
     * @param apiKey        显式 key；null/空白表示保留现值（本地 provider 可用占位）
     * @param baseUrl       显式网关；空白时按 provider 目录默认值
     * @param providerId    目录 id；空白时按 baseUrl/当前值推断
     * @param fastModel     空白时按目录默认 → 当前值
     * @param deepModel     空白时按目录默认 → 当前值 → fast
     * @param thinkingModel 空白时保留现值（thinking 档最终回退 deep）
     * @param thinkingMode  auto|on|off；空白时保留现值
     */
    public Map<String, Object> save(String apiKey, String baseUrl, String providerId,
                                    String fastModel, String deepModel,
                                    String thinkingModel, String thinkingMode) throws Exception {
        var def = LlmProviders.resolve(providerId, baseUrl == null ? credentials.baseUrl() : baseUrl);
        String pid = providerId != null && !providerId.isBlank()
            ? providerId.trim() : (def != null ? def.id() : "");
        if (LlmProviders.byId(pid) == null) {
            throw new IllegalArgumentException("未知 providerId: " + pid);
        }
        if (def == null) def = LlmProviders.byId(pid);

        String url = trimToNull(baseUrl);
        if (url == null && def != null) url = trimToNull(def.baseUrl());
        if (url != null && !url.startsWith("http://") && !url.startsWith("https://")) {
            throw new IllegalArgumentException("baseUrl 必须以 http:// 或 https:// 开头");
        }

        String key = trimToNull(apiKey);
        if (key == null) {
            if (def != null && def.keyOptional()) {
                key = LOCAL_KEY_PLACEHOLDER;
            } else if (!credentials.configured()) {
                throw new IllegalArgumentException("apiKey 不能为空");
            }
            // 已配置且本次未传 key → 保留现值（update 传 null）
        }
        if (key != null && (key.length() < MIN_KEY_LEN || key.length() > MAX_KEY_LEN)) {
            throw new IllegalArgumentException(
                "apiKey 长度异常（" + MIN_KEY_LEN + "–" + MAX_KEY_LEN + "）");
        }

        String fast = firstNonBlank(fastModel,
            def != null ? def.fastModel() : null, credentials.fastModel());
        if (fast == null || fast.isBlank()) {
            throw new IllegalArgumentException("fastModel 不能为空：请先探测并选择模型");
        }
        String deep = firstNonBlank(deepModel,
            def != null ? def.deepModel() : null, credentials.deepModel(), fast);

        credentials.update(key, url, pid, fast, deep, thinkingModel, thinkingMode);
        // 只把调用方显式给的模型写盘；只改 key 的旧调用不覆盖文件里已有模型
        writeConfig(key, url, pid, fastModel, deepModel, thinkingModel, thinkingMode);

        var out = new LinkedHashMap<>(status());
        out.put("applied", true);
        return out;
    }

    /** 当前写入目标：显式路径（测试）或配置目录里生效的格式（TOML 优先）。 */
    private ConfigFile.Active active() {
        if (configFile == null) return ConfigFile.resolve(DataLayout.configDir());
        var format = configFile.toString().toLowerCase().endsWith(".toml")
            ? ConfigFile.Format.TOML : ConfigFile.Format.JSON;
        return new ConfigFile.Active(configFile, format);
    }

    private void writeConfig(String key, String url, String providerId,
                             String fastModel, String deepModel,
                             String thinkingModel, String thinkingMode) throws Exception {
        var active = active();
        Map<String, Object> root;
        try {
            root = new LinkedHashMap<>(ConfigFile.readTree(active));
        } catch (Exception e) {
            // 配置损坏：备份后重建，保底可恢复
            root = new LinkedHashMap<>();
            if (active.exists()) {
                Files.copy(active.path(),
                    active.path().resolveSibling(active.path().getFileName() + ".bak"),
                    StandardCopyOption.REPLACE_EXISTING);
                LOG.warn("[setup] {} unreadable, backed up before rewrite: {}",
                    active.path(), e.getMessage());
            }
        }
        if (key != null) {
            // 终端括起粘贴残留（ESC[200~ …）落盘前清洗；值被改动时只报长度，绝不打印 key
            String cleanKey = ApiKeySanitizer.sanitize(key);
            if (ApiKeySanitizer.changed(key, cleanKey)) {
                LOG.warn("检测到 LLM_API_KEY 含控制字符已清理（原长 {} → 清理后 {}）",
                    key.length(), cleanKey.length());
            }
            root.put("LLM_API_KEY", cleanKey);
        }
        if (url != null && !url.isBlank()) root.put("LLM_BASE_URL", url);
        if (providerId != null && !providerId.isBlank()) root.put("LLM_PROVIDER", providerId);
        if (fastModel != null && !fastModel.isBlank()) root.put("LLM_FAST_MODEL", fastModel);
        if (deepModel != null && !deepModel.isBlank()) root.put("LLM_DEEP_MODEL", deepModel);
        if (thinkingModel != null && !thinkingModel.isBlank()) {
            root.put("LLM_THINKING_MODEL", thinkingModel);
        }
        if (thinkingMode != null && !thinkingMode.isBlank()) {
            root.put("LLM_THINKING_MODE", thinkingMode);
        }

        ConfigFile.write(active, root);
        LOG.info("[setup] LLM config saved (provider={}, fast={}, deep={}, masked {})",
            providerId, fastModel, deepModel,
            credentials.masked());
    }

    private static String trimToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }
}
