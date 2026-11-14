package com.jujin.harness.diagnosis.runner;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.runner.TurnChat;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.diagnosis.LlmClient;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * {@link TurnChat} 端口的 LLM 适配器 — 把 {@link LlmClient}（diagnosis 域）
 * 适配成 agent 模块自由循环执行器（AgentRunner）所需的每轮原语。
 * 端口在 agent、实现在消费侧，依赖方向 diagnosis → agent 保持不变。
 */
public final class LlmTurnChat implements TurnChat {

    private final LlmClient client;

    public LlmTurnChat(LlmClient client) {
        this.client = client;
    }

    @Override
    public TurnReply turn(List<Map<String, Object>> messages, List<ToolDef> tools)
        throws IOException, InterruptedException {
        var r = client.chatTurn(messages, tools);
        var calls = r.toolCalls() == null ? List.<ToolCall>of()
            : r.toolCalls().stream()
                .map(tc -> new ToolCall(tc.id(), tc.name(), tc.args()))
                .toList();
        return new TurnReply(r.content(), calls, r.rawToolCalls(), r.usage());
    }

    @Override
    public TurnReply turn(List<Map<String, Object>> messages, List<ToolDef> tools,
                          java.util.function.Consumer<String> onDelta)
        throws IOException, InterruptedException {
        com.jujin.harness.diagnosis.LlmClient.TurnReply r;
        try {
            r = client.chatTurnStream(messages, tools, onDelta);
        } catch (UnsupportedOperationException e) {
            return turn(messages, tools);   // 该 client 不支持流式 → 回落
        }
        var calls = r.toolCalls() == null ? List.<ToolCall>of()
            : r.toolCalls().stream()
                .map(tc -> new ToolCall(tc.id(), tc.name(), tc.args()))
                .toList();
        return new TurnReply(r.content(), calls, r.rawToolCalls(), r.usage());
    }

    @Override
    public JsonObject structured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException {
        return client.chatStructured(systemPrompt, userMessage);
    }
}
