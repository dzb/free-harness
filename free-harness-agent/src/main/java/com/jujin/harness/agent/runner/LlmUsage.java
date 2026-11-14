package com.jujin.harness.agent.runner;

/**
 * 单轮 token 用量（chat-demo usage 带内观测对标）。
 *
 * <p>prompt-cache 命中率 = cacheHit / prompt——"prompt 前缀稳定性"纪律的
 * 可测量证据（前缀漂移会立刻反映在命中率上）。
 *
 * @param promptTokens    输入 token（含命中部分）
 * @param cacheHitTokens  其中由上游 prompt cache 命中的部分（网关不报时为 -1）
 * @param completionTokens 输出 token
 */
public record LlmUsage(long promptTokens, long cacheHitTokens, long completionTokens) {

    public static final LlmUsage UNKNOWN = new LlmUsage(-1, -1, -1);

    public boolean known() { return promptTokens >= 0; }

    /** 缓存命中率（0-100 整数；无数据返回 -1）。 */
    public int cacheHitPercent() {
        if (promptTokens <= 0 || cacheHitTokens < 0) return -1;
        return Math.round(cacheHitTokens * 100f / promptTokens);
    }
}
