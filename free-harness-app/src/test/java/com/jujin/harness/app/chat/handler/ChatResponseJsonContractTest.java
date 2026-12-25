package com.jujin.harness.app.chat.handler;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatMessage;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B4 拆分后的 JSON/HTTP 支撑契约（包内直接测试）：
 * ChatResponseJson 的 TEXT/BUSY/APPROVAL_REQUEST/ERROR 分支与兼容字段，
 * ChatHandlerSupport 的 statusMap/messageJson/bodyList/queryList 边界。
 */
class ChatResponseJsonContractTest {

    @Test
    void textBusyAndErrorBranches() {
        var text = ChatResponseJson.serializeResponse(ChatAgent.ChatResponse.text("你好"));
        assertEquals("TEXT", text.get("type"));
        assertEquals("你好", text.get("text"));
        assertFalse(text.containsKey("report"), "无结构化报告时保持旧 TEXT 形状");
        var withReport = ChatResponseJson.serializeResponse(ChatAgent.ChatResponse.textReport(
            "文本回退", Map.of("code", "300750", "decision", "UNDERWEIGHT")));
        assertEquals("TEXT", withReport.get("type"), "type 仍为 TEXT——Web 端兼容");
        assertEquals("文本回退", withReport.get("text"));
        assertEquals("300750", ((Map<?, ?>) withReport.get("report")).get("code"));

        var busy = ChatResponseJson.serializeResponse(
            ChatAgent.ChatResponse.busy("s1", 3, "忙"));
        assertEquals("BUSY", busy.get("type"));
        assertEquals("s1", busy.get("sessionId"));
        assertEquals(3, busy.get("pendingHitl"));
        assertEquals("忙", busy.get("text"));

        var error = ChatResponseJson.serializeResponse(
            new ChatAgent.ChatResponse.ErrorResponse("出错了", "llm"));
        assertEquals("ERROR", error.get("type"));
        assertEquals("出错了", error.get("text"));
        assertEquals("llm", error.get("condition"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void approvalRequestKeepsCallIdAndToolCallIdCompatibility() {
        var card = new ChatAgent.ApprovalCard("call-1", "memory_write", "写入记忆",
            "k=v", "{\"k\":\"v\"}", "需要审批", true, "2026-01-01T00:00:00Z");
        var response = new ChatAgent.ChatResponse.ApprovalResponse(
            "待审批", "s1", "b-1", List.of(card), "call-1", "memory_write", "{\"k\":\"v\"}");

        var json = ChatResponseJson.serializeResponse(response);

        assertEquals("APPROVAL_REQUEST", json.get("type"));
        assertEquals("s1", json.get("sessionId"));
        assertEquals("b-1", json.get("batchId"));
        assertEquals("call-1", json.get("toolCallId"));
        assertEquals("memory_write", json.get("toolName"));
        assertEquals("{\"k\":\"v\"}", json.get("toolArgsJson"));

        var cards = (List<Map<String, Object>>) json.get("cards");
        assertEquals(1, cards.size());
        var c = cards.get(0);
        assertEquals("call-1", c.get("callId"));
        assertEquals("call-1", c.get("toolCallId"), "旧前端兼容字段必须同值");
        assertEquals("{\"k\":\"v\"}", c.get("argsJson"));
        assertEquals("{\"k\":\"v\"}", c.get("toolArgsJson"), "旧前端兼容字段必须同值");
        assertEquals(true, c.get("alwaysAsk"));
        assertEquals("2026-01-01T00:00:00Z", c.get("expiresAt"));
    }

    @Test
    void statusMapOmitsNullActiveRun() {
        var idle = new ChatAgent.ChatSessionStatus("s1", false, false, 0, 0,
            null, 0L, false, false, true);
        var idleJson = ChatHandlerSupport.statusMap(idle);
        assertFalse(idleJson.containsKey("activeRunId"), "null runId 不应落 JSON");
        assertEquals(true, idleJson.get("removable"));
        assertEquals(false, idleJson.get("occupied"));

        var busy = new ChatAgent.ChatSessionStatus("s1", true, false, 2, 1,
            "run-9", 123L, true, true, false);
        var busyJson = ChatHandlerSupport.statusMap(busy);
        assertEquals("run-9", busyJson.get("activeRunId"));
        assertEquals(2, busyJson.get("pendingHitl"));
        assertEquals(1, busyJson.get("queuedSteers"));
        assertEquals(true, busyJson.get("cancelRequested"));
    }

    @Test
    void messageJsonAndBodyListBoundaries() {
        var json = ChatHandlerSupport.messageJson(ChatMessage.user("你好"));
        assertEquals("user", json.get("role"));
        assertEquals("你好", json.get("content"));
        assertTrue((long) json.get("timestamp") > 0L);
        assertFalse(json.containsKey("blocks"), "无 blocks 不输出 blocks 字段");

        assertEquals(List.of(), ChatHandlerSupport.bodyList(Map.of(), "attachmentIds"));
        assertEquals(List.of("a", "b"),
            ChatHandlerSupport.bodyList(Map.of("attachmentIds",
                java.util.Arrays.asList("a", null, "b")), "attachmentIds"));
        assertEquals(List.of("a", "b"),
            ChatHandlerSupport.bodyList(Map.of("attachmentIds", " a, b ,, "), "attachmentIds"),
            "逗号串兼容 + 去空白/空段");
        assertEquals(List.of(), ChatHandlerSupport.bodyList(
            Map.of("attachmentIds", "   "), "attachmentIds"));
    }

    @Test
    void queryListTrimsAndDropsBlankSegments() {
        HttpExchange ctx = (HttpExchange) Proxy.newProxyInstance(
            HttpExchange.class.getClassLoader(),
            new Class<?>[]{HttpExchange.class},
            (proxy, method, args) -> {
                if (method.getName().equals("queryParam")) {
                    String key = (String) args[0];
                    return "attachmentIds".equals(key)
                        ? Optional.of(" a, b ,, c ") : Optional.empty();
                }
                return defaultValue(method.getReturnType());
            });

        assertEquals(List.of("a", "b", "c"),
            ChatHandlerSupport.queryList(ctx, "attachmentIds"));
        assertEquals(List.of(), ChatHandlerSupport.queryList(ctx, "missing"));
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return 0;
    }
}
