package com.jujin.harness.analyst;

import com.jujin.freeway.commons.json.JsonObject;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * LLM 客户端接口 — 分析引擎与 LLM API 之间的唯一契约。
 *
 * <p>两个核心方法覆盖了全部诊断场景：
 * <ul>
 *   <li>{@link #chatStructured} — 纯文本 prompt 返回结构化 JSON
 *   <li>{@link #chatWithTools} — 多轮工具调用 (tool_calls)
 * </ul>
 *
 * <p>IoC 绑定三种注入标识:
 * <ul>
 *   <li>{@code "fast"} — FastLlmClient (7 analysts + debate/risk + trader, default 16384 output tokens)
 *   <li>{@code "deep"} — DeepLlmClient (plan / catalyst / observer / neutral referee, default 16384)
 *   <li>{@code "thinking"} — ThinkingLlmClient (PM final, default 32768 with reasoning enabled —
 *       reasoning tokens count against the budget)
 * </ul>
 *
 * <p>All calls share a process-wide concurrency gate ({@code LLM_MAX_CONCURRENCY},
 * default 4) and status-aware retry: 429/408/5xx back off with exponential delay
 * honoring Retry-After; other 4xx fail fast. Unparseable or truncated
 * (finish_reason=length) responses raise IOException rather than degrade into
 * silent default decisions.
 * </ul>
 *
 * @see LlmClientDefault
 */
public interface LlmClient {

    /** 纯文本 prompt, 返回结构化 JSON。 */
    JsonObject chatStructured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException;

    /** 多轮工具调用 (tool_calls), 绑 executor 处理工具函数。 */
    JsonObject chatWithTools(
        String systemPrompt,
        String userMessage,
        List<Tool> tools,
        ToolExecutor executor,
        int maxTurns
    ) throws IOException, InterruptedException;

    /** 函数/工具定义 — 用于 tool_calls 模式。 */
    record Tool(String name, String description, Map<String, Object> parameters) {}

    /** 工具调用回执 — LLM 返回的调用记录。 */
    record ToolCall(String id, String name, JsonObject args) {}

    /** 工具函数执行器 — 每个被调用的工具函数由外部实现。 */
    @FunctionalInterface
    interface ToolExecutor {
        String execute(String toolName, JsonObject args);
    }

}
