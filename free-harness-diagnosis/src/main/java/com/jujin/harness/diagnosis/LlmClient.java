package com.jujin.harness.diagnosis;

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

    /**
     * 客户端身份（网关+模型+输出预算等决定行为的配置指纹）——诊断缓存指纹消费，
     * 换模型/网关/预算必须换指纹（审计 2026-11-18 P1-3）。
     */
    default String identity() { return getClass().getSimpleName(); }

    /** 纯文本 prompt, 返回结构化 JSON。 */
    JsonObject chatStructured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException;

    /** 多轮工具调用 (tool_calls), 绑 executor 处理工具函数。工具定义统一为 {@link ToolDef}。 */
    JsonObject chatWithTools(
        String systemPrompt,
        String userMessage,
        List<com.jujin.harness.agent.tool.ToolDef> tools,
        ToolExecutor executor,
        int maxTurns
    ) throws IOException, InterruptedException;

    /**
     * 流式单轮 — 答案 token 级流式（AgentRunner deltaObserver 路径）。
     * delta 为 content 增量；缺省不支持（调用方回落非流式）。
     */
    default TurnReply chatTurnStream(java.util.List<Map<String, Object>> messages,
                                     java.util.List<com.jujin.harness.agent.tool.ToolDef> tools,
                                     java.util.function.Consumer<String> onDelta)
        throws IOException, InterruptedException {
        throw new UnsupportedOperationException("streaming not supported by this client");
    }

    /**
     * 单轮工具对话 — AgentRunner 的每轮原语（循环控制权在调用方，
     * 见 agent/runner/AgentRunner）。与 {@link #chatWithTools} 共用并发闸门与重试。
     */
    default TurnReply chatTurn(List<Map<String, Object>> messages,
                               List<com.jujin.harness.agent.tool.ToolDef> tools)
        throws IOException, InterruptedException {
        throw new UnsupportedOperationException("chatTurn 仅 AgentRunner 消费路径需要实现");
    }

    /** 单轮回执 — content 为模型文本，toolCalls 为空即最终回答候选；usage 可空。 */
    record TurnReply(String content, List<ToolCall> toolCalls, Object rawToolCalls,
                     com.jujin.harness.agent.runner.LlmUsage usage) {
        public TurnReply(String content, List<ToolCall> toolCalls, Object rawToolCalls) {
            this(content, toolCalls, rawToolCalls, null);
        }
    }

    /** 工具调用回执 — LLM 返回的调用记录。 */
    record ToolCall(String id, String name, JsonObject args) {}

    /**
     * 工具审批挂起 — chat 会话的恢复流（诊断循环不可恢复，走"待审批"文本）。
     *
     * <p>携带恢复所需全部状态：到挂起点为止的完整对话（最后一条是含 tool_calls 的
     * assistant 消息——恢复后**复用原 tool_call id** 追加 tool 结果，防决策失配，
     * 见 assessment 防御细节 #1）。
     */
    final class ChatSuspendedException extends RuntimeException {
        public final List<Map<String, Object>> messages;
        public final String toolCallId;
        public final String toolName;
        public final JsonObject args;
        public ChatSuspendedException(List<Map<String, Object>> messages,
                                      String toolCallId, String toolName, JsonObject args,
                                      Throwable cause) {
            super("工具调用待人工审批: " + toolName + " — " + cause.getMessage(), cause);
            this.messages = messages;
            this.toolCallId = toolCallId;
            this.toolName = toolName;
            this.args = args;
        }
    }

    /** 工具函数执行器 — 每个被调用的工具函数由外部实现。 */
    @FunctionalInterface
    interface ToolExecutor {
        String execute(String toolName, JsonObject args);
    }

}
