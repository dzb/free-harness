package com.jujin.harness.diagnosis;

import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/**
 * LLM availability gate — the single runtime source of truth.
 *
 * <p>读 {@link LlmCredentials}（启动配置快照 + {@code /api/setup/llm} 热更新），
 * 与客户端共用同一凭据，路由与调用永不打架。所有 LLM 依赖 handler 注入本类，
 * 未配置时返回 {@code 503}——路由始终已绑定。
 */
public final class LlmReadiness {

    /** Shared 503 body (same shape the old bind-time gate returned). */
    public static final Map<String, String> HELP = Map.of("error", "LLM not configured",
        "help", "Set env: LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL");

    private final LlmCredentials credentials;

    @Inject
    public LlmReadiness(LlmCredentials credentials) {
        this.credentials = credentials;
    }

    public boolean ready() {
        return credentials != null && credentials.configured();
    }
}
