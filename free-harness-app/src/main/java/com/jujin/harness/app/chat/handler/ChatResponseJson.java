package com.jujin.harness.app.chat.handler;

import com.jujin.harness.app.chat.ChatAgent;

import java.util.Map;

/** ChatResponse → JSON（B4 拆分；所有分支与兼容字段原样保留）。 */
final class ChatResponseJson {

    private ChatResponseJson() {}

    static Map<String, Object> serializeResponse(ChatAgent.ChatResponse response) {
        return switch (response) {
            case ChatAgent.ChatResponse.TextResponse text -> {
                var m = new java.util.LinkedHashMap<String, Object>();
                m.put("type", "TEXT");
                m.put("text", text.text());
                if (text.report() != null && !text.report().isEmpty()) m.put("report", text.report());
                yield m;
            }
            case ChatAgent.ChatResponse.DiagnosisResponse diag -> Map.of(
                "type", "DIAGNOSIS",
                "text", diag.text(),
                "result", diag.result()
            );
            case ChatAgent.ChatResponse.DiagnosisStreamingResponse diagStream -> Map.of(
                "type", "DIAGNOSIS_STREAMING",
                "text", diagStream.text(),
                "code", diagStream.code(),
                "market", diagStream.market().name(),
                "streamUrl", diagStream.streamUrl(),
                "sessionId", diagStream.sessionId() == null ? "" : diagStream.sessionId()
            );
            case ChatAgent.ChatResponse.ProfileGuidanceResponse guidance -> Map.of(
                "type", "PROFILE_GUIDANCE",
                "text", guidance.text(),
                "guidance", guidance.guidance()
            );
            case ChatAgent.ChatResponse.ToolTraceResponse trace -> {
                var m = new java.util.LinkedHashMap<String, Object>();
                m.put("type", "TOOL_TRACE");
                m.put("text", trace.text());
                m.put("sessionId", trace.sessionId());
                m.put("tools", trace.tools().stream().map(t -> Map.of(
                    "tool", t.tool(),
                    "argsSummary", t.argsSummary() != null ? t.argsSummary() : "",
                    "resultSummary", t.resultSummary() != null ? t.resultSummary() : "",
                    "elapsedMs", t.elapsedMs())).toList());
                // block delta：完整块序列（前端可据此重建结构化消息）
                if (!trace.blocks().isEmpty()) {
                    m.put("blocks", trace.blocks().stream().map(b -> {
                        var bm = new java.util.LinkedHashMap<String, Object>();
                        bm.put("type", b.type());
                        switch (b) {
                            case com.jujin.harness.app.chat.MessageBlock.Text t -> bm.put("text", t.text());
                            case com.jujin.harness.app.chat.MessageBlock.Thinking th ->
                                bm.put("thinking", th.thinking());
                            case com.jujin.harness.app.chat.MessageBlock.ToolUse u -> {
                                bm.put("name", u.name());
                                bm.put("argsSummary", u.argsSummary());
                            }
                            case com.jujin.harness.app.chat.MessageBlock.ToolResult r -> {
                                bm.put("name", r.name());
                                bm.put("summary", r.summary());
                            }
                            case com.jujin.harness.app.chat.MessageBlock.Attachment a -> bm.put("name", a.name());
                        }
                        return bm;
                    }).toList());
                }
                yield m;
            }
            case ChatAgent.ChatResponse.ApprovalResponse appr -> {
                var m = new java.util.LinkedHashMap<String, Object>();
                m.put("type", "APPROVAL_REQUEST");
                m.put("text", appr.text());
                m.put("sessionId", appr.sessionId());
                m.put("batchId", appr.batchId());
                m.put("cards", appr.cards().stream().map(c -> {
                    var cm = new java.util.LinkedHashMap<String, Object>();
                    cm.put("callId", c.callId());
                    cm.put("toolCallId", c.callId());   // 兼容旧前端
                    cm.put("toolName", c.toolName());
                    cm.put("title", c.title());
                    cm.put("summary", c.summary());
                    cm.put("argsJson", c.argsJson());
                    cm.put("toolArgsJson", c.argsJson());   // 兼容旧前端
                    cm.put("reason", c.reason());
                    cm.put("alwaysAsk", c.alwaysAsk());
                    cm.put("expiresAt", c.expiresAt());
                    return cm;
                }).toList());
                // 兼容旧前端（单卡字段）
                m.put("toolCallId", appr.toolCallId());
                m.put("toolName", appr.toolName());
                m.put("toolArgsJson", appr.toolArgsJson());
                yield m;
            }
            case ChatAgent.ChatResponse.BusyResponse busy -> Map.of(
                "type", "BUSY",
                "text", busy.text(),
                "sessionId", busy.sessionId(),
                "pendingHitl", busy.pendingHitl()
            );
            case ChatAgent.ChatResponse.RecommendationsResponse recs -> Map.of(
                "type", "RECOMMENDATIONS",
                "text", recs.text(),
                "recommendations", recs.recommendations()
            );
            case ChatAgent.ChatResponse.ErrorResponse error -> Map.of(
                "type", "ERROR",
                "text", error.text(),
                "condition", error.condition()
            );
        };
    }
}
