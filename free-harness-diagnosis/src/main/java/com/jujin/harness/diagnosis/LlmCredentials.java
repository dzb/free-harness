package com.jujin.harness.diagnosis;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.harness.kernel.ApiKeySanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * LLM 凭据单一持有者（审计 2026-11-19 · /setup 密钥入口）。
 *
 * <p>启动时从配置快照初始化；{@code POST /api/setup/llm} 可运行时热更新
 * {@code apiKey}/{@code baseUrl}——客户端每次请求读这里，无需重启。
 * 模型名/预算等其余配置仍走启动期 {@code @Symbol}（改动需重启）。
 */
public final class LlmCredentials {

    private static final Logger LOG = LoggerFactory.getLogger(LlmCredentials.class);

    private volatile String apiKey;
    private volatile String baseUrl;

    /** 容器注入（@Symbol 快照）；也可直接以字符串显式构造（测试/兼容）。 */
    @Inject
    public LlmCredentials(
        @Symbol("${LLM_API_KEY:}") String apiKey,
        @Symbol("${LLM_BASE_URL:https://api.deepseek.com/v1}") String baseUrl
    ) {
        this.apiKey = normalize(apiKey);
        // 老用户 config.json 里的脏值（终端括起粘贴残留）→ 内存清洗 + 告警，不回写文件
        if (ApiKeySanitizer.changed(apiKey, this.apiKey)) {
            LOG.warn(ApiKeySanitizer.warning("LLM_API_KEY", apiKey, this.apiKey));
        }
        this.baseUrl = HttpLlmClient.resolveBaseUrl(baseUrl);
    }

    public String apiKey() {
        return apiKey;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public boolean configured() {
        return apiKey != null && !apiKey.isBlank();
    }

    /** 热更新；{@code baseUrl} 为 null/blank 时保留现值。 */
    public synchronized void update(String apiKey, String baseUrl) {
        this.apiKey = normalize(apiKey);
        if (baseUrl != null && !baseUrl.isBlank()) {
            this.baseUrl = HttpLlmClient.resolveBaseUrl(baseUrl.trim());
        }
    }

    /** 脱敏展示：只保留末 4 位。 */
    public String masked() {
        String key = apiKey;
        return key != null && key.length() > 4 ? "…" + key.substring(key.length() - 4) : "null";
    }

    private static String normalize(String value) {
        return ApiKeySanitizer.sanitize(value);
    }
}
