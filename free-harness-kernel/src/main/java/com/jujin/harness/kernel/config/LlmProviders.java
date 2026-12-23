package com.jujin.harness.kernel.config;

import java.util.List;

/**
 * LLM 供应商目录 — TUI/Web setup、运行时配置与文档共用的单一真源。
 *
 * <p>只收录 <b>OpenAI Chat Completions 兼容</b>的端点（`{base}/chat/completions`、
 * Bearer key、`tool_calls`）。Anthropic / Gemini 原生 / Azure OpenAI 的协议不同，
 * 需要适配层，不在此目录中；它们可以走 one-api/LiteLLM 等兼容网关后填 custom。
 *
 * <p>默认模型只是“开箱可用”的建议值：供应商会改模型名，setup 会优先用
 * {@code /models} 探测结果让用户选择；探测不可用时才回退到这里。
 */
public final class LlmProviders {

    /** DeepSeek 默认端点/模型（@Symbol 默认与运行期默认的唯一编译期常量源）。 */
    public static final String DEFAULT_BASE_URL = "https://api.deepseek.com/v1";
    public static final String DEFAULT_FAST_MODEL = "deepseek-v4-flash";
    public static final String DEFAULT_DEEP_MODEL = "deepseek-v4-pro";

    /** 一个供应商预设。{@code keyOptional} 用于本地 Ollama 之类无鉴权端点。 */
    public record Provider(String id, String label, String baseUrl,
                           String fastModel, String deepModel,
                           boolean keyOptional, String docsUrl) {}

    private static final List<Provider> ALL = List.of(
        new Provider("deepseek", "DeepSeek", DEFAULT_BASE_URL,
            DEFAULT_FAST_MODEL, DEFAULT_DEEP_MODEL, false,
            "https://api-docs.deepseek.com"),
        new Provider("openai", "OpenAI", "https://api.openai.com/v1",
            "gpt-4.1-mini", "gpt-4.1", false,
            "https://platform.openai.com/docs"),
        new Provider("moonshot", "Moonshot Kimi", "https://api.moonshot.cn/v1",
            "kimi-k2", "kimi-k2", false,
            "https://platform.moonshot.cn/docs"),
        new Provider("zhipu", "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4",
            "glm-4.6", "glm-4.6", false,
            "https://open.bigmodel.cn/dev/api"),
        new Provider("qwen", "阿里百炼 Qwen", "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "qwen-plus", "qwen-max", false,
            "https://help.aliyun.com/zh/model-studio/"),
        new Provider("siliconflow", "SiliconFlow", "https://api.siliconflow.cn/v1",
            "", "", false, "https://docs.siliconflow.cn"),
        new Provider("openrouter", "OpenRouter", "https://openrouter.ai/api/v1",
            "", "", false, "https://openrouter.ai/docs"),
        new Provider("mimo", "小米 MiMo", "https://api.xiaomimimo.com/v1",
            "mimo-v2.6-flash", "mimo-v2.6-flash", false, ""),
        new Provider("ollama", "Ollama / 本地", "http://127.0.0.1:11434/v1",
            "", "", true, "https://docs.ollama.com/openai"),
        new Provider("custom", "自定义兼容端点", "",
            "", "", false, "")
    );

    private LlmProviders() {}

    public static List<Provider> all() { return ALL; }

    public static Provider byId(String id) {
        if (id == null) return null;
        for (Provider p : ALL) if (p.id().equalsIgnoreCase(id.trim())) return p;
        return null;
    }

    /** 按 baseUrl 推断（与运行时配置的 auto thinking 判定保持同一套主机特征）。 */
    public static Provider detect(String baseUrl) {
        if (baseUrl == null) return byId("custom");
        String u = baseUrl.toLowerCase();
        if (u.contains("deepseek")) return byId("deepseek");
        if (u.contains("xiaomimimo") || u.contains("mimo")) return byId("mimo");
        if (u.contains("openai.com")) return byId("openai");
        if (u.contains("moonshot")) return byId("moonshot");
        if (u.contains("bigmodel")) return byId("zhipu");
        if (u.contains("dashscope")) return byId("qwen");
        if (u.contains("siliconflow")) return byId("siliconflow");
        if (u.contains("openrouter")) return byId("openrouter");
        if (u.contains("11434")) return byId("ollama");
        return byId("custom");
    }

    /** 生效 provider：显式 id 优先，否则按 baseUrl 推断。 */
    public static Provider resolve(String providerId, String baseUrl) {
        Provider p = byId(providerId);
        if (p != null) return p;
        return detect(baseUrl);
    }
}
