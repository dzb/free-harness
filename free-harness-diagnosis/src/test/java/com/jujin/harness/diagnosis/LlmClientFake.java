package com.jujin.harness.diagnosis;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * {@link LlmClient} 的测试桩 — 返回录制的固定 JSON。
 *
 * <p>用法:
 * <pre>{@code
 * var fake = LlmClientFake.of("{\"decision\":\"BUY\",\"position\":80,\"confidence\":75}");
 * var result = fake.chatStructured("prompt", "msg");
 * assertEquals("BUY", result.getString("decision"));
 * }</pre>
 *
 * <p>也可用 {@link #chatStructured} 与 {@link #chatWithTools} 分别设不同响应,
 * 或者用 {@link #respond(JsonObject, JsonObject)} 构造双响应实例。
 */
public class LlmClientFake implements LlmClient {

    private final JsonObject structuredResponse;
    private final JsonObject toolsResponse;

    /** 两个方法返回同一固定 JSON。 */
    public LlmClientFake(JsonObject fixedResponse) {
        this.structuredResponse = fixedResponse;
        this.toolsResponse = fixedResponse;
    }

    /** chatStructured / chatWithTools 各自用不同响应。 */
    public LlmClientFake(JsonObject structuredResponse, JsonObject toolsResponse) {
        this.structuredResponse = structuredResponse;
        this.toolsResponse = toolsResponse;
    }

    /** 从 JSON 字符串创建, 两方法返回同一固定响应。 */
    public static LlmClientFake of(String json) {
        return new LlmClientFake(JsonUtils.parseObject(json));
    }

    /** 构造双响应实例 — chatStructured 与 chatWithTools 各一个。 */
    public static LlmClientFake respond(JsonObject structured, JsonObject tools) {
        return new LlmClientFake(structured, tools);
    }

    @Override
    public JsonObject chatStructured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException {
        return structuredResponse;
    }

    @Override
    public JsonObject chatWithTools(
        String systemPrompt,
        String userMessage,
        List<com.jujin.harness.agent.tool.ToolDef> tools,
        ToolExecutor executor,
        int maxTurns
    ) throws IOException, InterruptedException {
        return toolsResponse;
    }
    @Override
    public TurnReply chatTurn(List<Map<String, Object>> messages,
                              List<com.jujin.harness.agent.tool.ToolDef> tools) {
        return new TurnReply(toolsResponse.getString("content"), List.of(), null);
    }

    @Override
    public JsonObject chatWithToolsResume(
        List<Map<String, Object>> messages,
        List<com.jujin.harness.agent.tool.ToolDef> tools,
        ToolExecutor executor,
        int maxTurns
    ) throws IOException, InterruptedException {
        return toolsResponse;
    }
}
