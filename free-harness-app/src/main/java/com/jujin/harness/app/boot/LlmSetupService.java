package com.jujin.harness.app.boot;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.harness.diagnosis.LlmCredentials;
import com.jujin.harness.kernel.AtomicWrite;
import com.jujin.harness.kernel.DataLayout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * `/setup` 的 LLM 密钥入口（审计 2026-11-19）。
 *
 * <p>保存即热生效：先更新 {@link LlmCredentials}（客户端/就绪探针立即读到），
 * 再合并写回 {@code ~/.free-harness/config.json}（保留其它键，原子写，POSIX 600）。
 * 模型名等仍走启动配置，不在本入口修改。
 */
public final class LlmSetupService {

    private static final Logger LOG = LoggerFactory.getLogger(LlmSetupService.class);

    static final int MIN_KEY_LEN = 8;
    static final int MAX_KEY_LEN = 512;

    private final LlmCredentials credentials;
    private final SymbolSource symbols;
    private final Path configFile;

    @Inject
    public LlmSetupService(LlmCredentials credentials, SymbolSource symbols) {
        this(credentials, symbols, DataLayout.configJson());
    }

    LlmSetupService(LlmCredentials credentials, SymbolSource symbols, Path configFile) {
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
        m.put("fastModel", symbols != null ? symbols.resolve("LLM_FAST_MODEL", "") : "");
        m.put("deepModel", symbols != null ? symbols.resolve("LLM_DEEP_MODEL", "") : "");
        return m;
    }

    /** POST：校验 → 热生效 → 持久化。 */
    public Map<String, Object> save(String apiKey, String baseUrl) throws Exception {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("apiKey 不能为空");
        }
        String key = apiKey.trim();
        if (key.length() < MIN_KEY_LEN || key.length() > MAX_KEY_LEN) {
            throw new IllegalArgumentException("apiKey 长度异常（" + MIN_KEY_LEN + "–" + MAX_KEY_LEN + "）");
        }
        String url = baseUrl == null ? null : baseUrl.trim();
        if (url != null && !url.isEmpty()
            && !url.startsWith("http://") && !url.startsWith("https://")) {
            throw new IllegalArgumentException("baseUrl 必须以 http:// 或 https:// 开头");
        }
        credentials.update(key, url);   // 热生效：客户端与 /api/analysis/health 立即一致
        writeConfig(key, url);
        var out = new LinkedHashMap<>(status());
        out.put("applied", true);
        return out;
    }

    private void writeConfig(String key, String url) throws Exception {
        JsonObject root = null;
        try {
            if (configFile != null && Files.exists(configFile)) {
                root = JsonUtils.parseObject(Files.readString(configFile));
            }
        } catch (Exception e) {
            // 配置损坏：备份后重建，保底可恢复
            if (configFile != null && Files.exists(configFile)) {
                Files.copy(configFile, configFile.resolveSibling("config.json.bak"),
                    StandardCopyOption.REPLACE_EXISTING);
                LOG.warn("[setup] config.json unreadable, backed up before rewrite: {}", e.getMessage());
            }
        }
        if (root == null) root = JsonUtils.object();
        // 终端括起粘贴残留（ESC[200~ …）落盘前清洗；值被改动时只报长度，绝不打印 key
        String cleanKey = com.jujin.harness.kernel.ApiKeySanitizer.sanitize(key);
        if (com.jujin.harness.kernel.ApiKeySanitizer.changed(key, cleanKey)) {
            LOG.warn("检测到 LLM_API_KEY 含控制字符已清理（原长 {} → 清理后 {}）",
                key == null ? 0 : key.length(), cleanKey.length());
        }
        root.put("LLM_API_KEY", cleanKey);
        if (url != null && !url.isBlank()) root.put("LLM_BASE_URL", url);

        var parent = configFile.getParent();
        if (parent != null) Files.createDirectories(parent);
        AtomicWrite.write(configFile, JsonUtils.toJson(root.toMap()));
        try {
            Files.setPosixFilePermissions(configFile,
                PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统：忽略
        }
        LOG.info("[setup] LLM key saved (masked …{})", key.substring(Math.max(0, key.length() - 4)));
    }
}
