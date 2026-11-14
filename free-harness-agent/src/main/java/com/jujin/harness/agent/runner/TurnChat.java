package com.jujin.harness.agent.runner;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.tool.ToolDef;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 单轮对话端口 — AgentRunner 的 LLM 依赖倒置（六边形端口）。
 *
 * <p>agent 模块保持域无关：不依赖任何 LLM 客户端实现。适配器在消费侧
 * （diagnosis 的 {@code LlmTurnChat} 包装 {@code LlmClient}）。
 *
 * <p>messages 为 LLM 消息线格式（role/content/tool_calls/tool_call_id 的 Map——
 * 与 {@code LlmClient.chatWithToolsResume}（已退役，恢复流改经 AgentRunner.resume）同一线格式。）
 */
public interface TurnChat {

    /**
     * 单轮工具对话 — 循环控制权在调用方（AgentRunner 每轮决定继续/收尾/压缩）。
     *
     * @return 模型文本（toolCalls 为空时即最终回答候选）+ 工具调用清单
     */
    TurnReply turn(List<Map<String, Object>> messages, List<ToolDef> tools)
        throws IOException, InterruptedException;

    /**
     * 流式轮 — delta 观察者路径（答案 token 级流式）。缺省回落非流式
     * （实现方按能力覆盖；观察者不可用时调用方本就不传）。
     */
    default TurnReply turn(List<Map<String, Object>> messages, List<ToolDef> tools,
                           java.util.function.Consumer<String> onDelta)
        throws IOException, InterruptedException {
        return turn(messages, tools);
    }

    /** 结构化辅助调用（进度自检 / 过程压缩摘要）— 与主循环共用并发闸门与重试。 */
    JsonObject structured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException;

    /**
     * 单轮回执。{@code rawToolCalls} 为响应体里的原始 tool_calls（JsonArray，
     * 原样透传回 assistant 消息——防线格式重建踩模型/网关兼容坑）；为 null 时
     * AgentRunner 按 {@code toolCalls} 重建。
     */
    record TurnReply(String content, List<ToolCall> toolCalls, Object rawToolCalls,
                     LlmUsage usage) {
        public TurnReply(String content, List<ToolCall> toolCalls, Object rawToolCalls) {
            this(content, toolCalls, rawToolCalls, null);
        }
    }

    /** 工具调用记录（与 LlmClient.ToolCall 同形——端口自有，防跨模块耦合）。 */
    record ToolCall(String id, String name, JsonObject args) {}
}
