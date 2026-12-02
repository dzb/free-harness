package com.jujin.harness.diagnosis;

import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/**
 * LLM availability gate — the single runtime source of truth.
 *
 * <p>读 {@link LlmRuntimeConfig}（启动配置快照 + {@code /api/setup/llm} 热更新），
 * 与客户端共用同一凭据，路由与调用永不打架。所有 LLM 依赖 handler 注入本类，
 * 未配置时返回 {@code 503}——路由始终已绑定。
 */
public final class LlmReadiness {

    /** 统一 503 文案（零门禁：不挡进界面，只在用到 LLM 时按这个口径报）。 */
    public static final Map<String, String> HELP = Map.of(
        "error", "LLM 未配置：请在 /setup 配置 API Key",
        "help", "界面其它功能照常可用；配置后立即生效，无需重启");

    private final LlmRuntimeConfig credentials;

    @Inject
    public LlmReadiness(LlmRuntimeConfig credentials) {
        this.credentials = credentials;
    }

    public boolean ready() {
        return credentials != null && credentials.configured();
    }
}
