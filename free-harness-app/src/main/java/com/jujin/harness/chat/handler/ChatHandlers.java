package com.jujin.harness.chat.handler;

import com.jujin.harness.chat.ChatAgent;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.market.DataUtils;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Chat相关HTTP端点
 */
public final class ChatHandlers {

    private ChatHandlers() {}

    /**
     * POST /api/chat - 发送消息
     */
    public static final class SendMessage implements RouteHandler {
        private final ChatAgent chatAgent;

        private final LlmReadiness llm;
        public SendMessage(@Inject ChatAgent chatAgent, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.chatAgent = chatAgent;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            Map<String, Object> body = ctx.bodyAsJson(Map.class);

            String userId = (String) body.getOrDefault("userId", ChatAgent.DEFAULT_USER_ID);
            if (!DataUtils.isSafeId(userId)) {
                ctx.sendJson(400, Map.of("error", "userId must match [A-Za-z0-9._-]{1,64}"));
                return;
            }
            String message = (String) body.get("message");
            String sessionId = (String) body.get("sessionId");

            if (message == null || message.isBlank()) {
                ctx.sendJson(400, Map.of("error", "message is required"));
                return;
            }

            ChatAgent.ChatResponse response = chatAgent.chat(
                userId, message, null, sessionId, bodyList(body, "attachmentIds"));

            ctx.sendJson(200, serializeResponse(response));
        }
    }

    /**
     * GET /api/chat/history - 获取对话历史
     */
    public static final class GetHistory implements RouteHandler {
        private final ChatAgent chatAgent;

        private final LlmReadiness llm;
        public GetHistory(@Inject ChatAgent chatAgent, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.chatAgent = chatAgent;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!DataUtils.isSafeId(userId)) {
                ctx.sendJson(400, Map.of("error", "userId must match [A-Za-z0-9._-]{1,64}"));
                return;
            }

            // ?sessionId= → 附带该会话的原始消息流（前端刷新恢复对话用）
            String sessionId = ctx.queryParam("sessionId").orElse("");
            if (sessionId.isBlank()) sessionId = chatAgent.currentSession(userId);
            if (sessionId == null) sessionId = "";   // 该用户从未建会话（TUI 新用户等）
            if (!sessionId.isBlank()) {
                if (!DataUtils.isSafeId(sessionId)) {
                    ctx.sendJson(400, Map.of("error", "sessionId must match [A-Za-z0-9._-]{1,64}"));
                    return;
                }
                var messages = chatAgent.messages(sessionId).stream()
                    .map(m -> Map.of("role", m.role().name().toLowerCase(),
                        "content", m.content() != null ? m.content() : "",
                        "timestamp", m.timestamp() != null
                            ? m.timestamp().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                            : 0L))
                    .toList();
                ctx.sendJson(200, Map.of(
                    "userId", userId,
                    "sessions", chatAgent.sessions(userId),
                    "current", sessionId,
                    "sessionId", sessionId,
                    "messages", messages
                ));
                return;
            }

            var sessions = chatAgent.sessions(userId);
            ctx.sendJson(200, Map.of(
                "userId", userId,
                "sessions", sessions,
                "current", chatAgent.currentSession(userId) == null
                    ? "" : chatAgent.currentSession(userId)
            ));
        }
    }

    /**
     * GET /api/chat/stream?userId=&message= - 对话 SSE 流（工具调用渐进可见）。
     *
     * <p>事件序列：{@code {status:"start"}} → {@code {status:"tool",...}}×N →
     * {@code {status:"result", data:<POST /api/chat 同形状>}}。
     * result 事件复用 serializeResponse 形状——前端 applyChatResponse 一套逻辑通吃。
     * 断连不中止服务端对话（结果照常落会话历史，刷新可恢复）。
     */
    public static final class ChatStream implements RouteHandler {
        private final ChatAgent chatAgent;
        private final LlmReadiness llm;
        public ChatStream(@Inject ChatAgent chatAgent, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.chatAgent = chatAgent;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!DataUtils.isSafeId(userId)) {
                ctx.sendJson(400, Map.of("error", "userId must match [A-Za-z0-9._-]{1,64}"));
                return;
            }
            String message = ctx.queryParam("message").orElse("");
            if (message.isBlank()) {
                ctx.sendJson(400, Map.of("error", "message is required"));
                return;
            }
            String sessionId = ctx.queryParam("sessionId").orElse("");
            var attachmentIds = queryList(ctx, "attachmentIds");
            try (SseEmitter emitter = ctx.sse()) {
                var heartbeat = Executors.newSingleThreadScheduledExecutor();
                heartbeat.scheduleAtFixedRate(() -> {
                    synchronized (emitter) {
                        try { emitter.send(": heartbeat\n\n"); } catch (Exception e) { heartbeat.shutdown(); }
                    }
                }, 15, 15, TimeUnit.SECONDS);
                try {
                    synchronized (emitter) { emitter.send(JsonUtils.toJson(Map.of("status", "start"))); }
                    ChatAgent.ChatResponse response = chatAgent.chat(userId, message, new ChatAgent.ChatListener() {
                        @Override public void onToolUse(com.jujin.harness.agent.runner.AgentRunner.ToolUse use) {
                            synchronized (emitter) {
                                try {
                                    emitter.send(JsonUtils.toJson(Map.of(
                                        "status", "tool",
                                        "tool", use.tool(),
                                        "argsSummary", use.argsSummary() != null ? use.argsSummary() : "",
                                        "elapsedMs", use.elapsedMs())));
                                } catch (Exception ignored) { }
                            }
                        }
                        @Override public void onDelta(String delta) {
                            synchronized (emitter) {
                                try {
                                    emitter.send(JsonUtils.toJson(Map.of("status", "delta", "text", delta)));
                                } catch (Exception ignored) { }
                            }
                        }
                        @Override public void onUsage(com.jujin.harness.agent.runner.LlmUsage u) {
                            synchronized (emitter) {
                                try {
                                    emitter.send(JsonUtils.toJson(Map.of(
                                        "status", "usage",
                                        "prompt", u.promptTokens(),
                                        "cacheHit", u.cacheHitTokens(),
                                        "completion", u.completionTokens())));
                                } catch (Exception ignored) { }
                            }
                        }
                    }, sessionId, attachmentIds);
                    synchronized (emitter) {
                        emitter.send(JsonUtils.toJson(Map.of(
                            "status", "result", "data", serializeResponse(response))));
                    }
                } catch (Exception e) {
                    try {
                        synchronized (emitter) {
                            emitter.send(JsonUtils.toJson(Map.of(
                                "status", "error",
                                "message", DataUtils.errorMessage(e),
                                "condition", com.jujin.harness.diagnosis.LlmErrors.code(
                                    com.jujin.harness.diagnosis.LlmErrors.classify(e)))));
                        }
                    } catch (Exception ignored) { }
                } finally {
                    heartbeat.shutdown();
                }
            }
        }
    }

    /** POST /api/chat/session/new?userId= — 新建会话并切为当前（多会话切换器）。 */
    public static final class NewSession implements RouteHandler {
        private final ChatAgent chatAgent;
        public NewSession(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!DataUtils.isSafeId(userId)) {
                ctx.sendJson(400, Map.of("error", "userId must match [A-Za-z0-9._-]{1,64}"));
                return;
            }
            String sessionId = chatAgent.createSession(userId);
            ctx.sendJson(200, Map.of("userId", userId, "sessionId", sessionId));
        }
    }

    /** POST /api/chat/session/switch?userId=&sessionId= — 切换当前会话（多会话切换器）。 */
    public static final class SwitchSession implements RouteHandler {
        private final ChatAgent chatAgent;
        public SwitchSession(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            String sessionId = ctx.queryParam("sessionId").orElse("");
            if (!DataUtils.isSafeId(userId)) {
                ctx.sendJson(400, Map.of("error", "userId must match [A-Za-z0-9._-]{1,64}"));
                return;
            }
            if (sessionId.isBlank() || !DataUtils.isSafeId(sessionId)) {
                ctx.sendJson(400, Map.of("error", "sessionId must match [A-Za-z0-9._-]{1,64}"));
                return;
            }
            String switched = chatAgent.useSession(userId, sessionId);
            if (switched == null) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            var messages = chatAgent.messages(sessionId).stream()
                .map(m -> Map.of("role", m.role().name().toLowerCase(),
                    "content", m.content() != null ? m.content() : "",
                    "timestamp", m.timestamp() != null
                        ? m.timestamp().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                        : 0L))
                .toList();
            ctx.sendJson(200, Map.of("userId", userId, "sessionId", switched, "messages", messages));
        }
    }

    /** POST /api/chat/attachment — 上传附件（base64 JSON；存 sessions/attachments/{userId}/）。 */
    public static final class UploadAttachment implements RouteHandler {
        private final ChatAgent chatAgent;
        public UploadAttachment(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String userId = (String) body.getOrDefault("userId", ChatAgent.DEFAULT_USER_ID);
            if (!DataUtils.isSafeId(userId)) {
                ctx.sendJson(400, Map.of("error", "userId must match [A-Za-z0-9._-]{1,64}"));
                return;
            }
            try {
                var att = chatAgent.attachments().save(userId,
                    (String) body.get("name"), (String) body.get("mime"),
                    (String) body.get("base64"));
                ctx.sendJson(200, Map.of("attachmentId", att.id(), "name", att.name(),
                    "kind", att.kind(), "mime", att.mime(), "size", att.size()));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            }
        }
    }

    /** 逗号分隔的 query 参数 → List（attachmentIds=a,b）。 */
    private static List<String> queryList(HttpExchange ctx, String key) {
        String v = ctx.queryParam(key).orElse("");
        if (v.isBlank()) return List.of();
        var out = new ArrayList<String>();
        for (String s : v.split(",")) if (!s.isBlank()) out.add(s.strip());
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<String> bodyList(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v instanceof List<?> l) {
            var out = new ArrayList<String>();
            for (Object o : l) if (o != null) out.add(o.toString());
            return out;
        }
        return List.of();
    }

    /** POST /api/chat/session/rename?userId=&sessionId=&title= — 会话改名（空 title 清除）。 */
    public static final class RenameSession implements RouteHandler {
        private final ChatAgent chatAgent;
        public RenameSession(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            String sessionId = ctx.queryParam("sessionId").orElse("");
            String title = ctx.queryParam("title").orElse("");
            if (!DataUtils.isSafeId(userId)) {
                ctx.sendJson(400, Map.of("error", "userId must match [A-Za-z0-9._-]{1,64}"));
                return;
            }
            if (sessionId.isBlank() || !DataUtils.isSafeId(sessionId)) {
                ctx.sendJson(400, Map.of("error", "sessionId must match [A-Za-z0-9._-]{1,64}"));
                return;
            }
            if (!chatAgent.renameSession(userId, sessionId, title)) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            ctx.sendJson(200, Map.of("sessionId", sessionId,
                "title", title != null ? title.strip() : ""));
        }
    }

    /** POST /api/chat/session/truncate?sessionId=&index= — 从 index 起截断（消息编辑重发）。 */
    public static final class TruncateSession implements RouteHandler {
        private final ChatAgent chatAgent;
        public TruncateSession(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String sessionId = ctx.queryParam("sessionId").orElse("");
            if (sessionId.isBlank() || !DataUtils.isSafeId(sessionId)) {
                ctx.sendJson(400, Map.of("error", "sessionId must match [A-Za-z0-9._-]{1,64}"));
                return;
            }
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!DataUtils.isSafeId(userId)) {
                ctx.sendJson(400, Map.of("error", "userId must match [A-Za-z0-9._-]{1,64}"));
                return;
            }
            // 归属校验（与 switch 同口径）
            String owner = chatAgent.currentSession(userId);
            if (!sessionId.equals(owner)) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            int index;
            try { index = Integer.parseInt(ctx.queryParam("index").orElse("")); }
            catch (NumberFormatException e) { ctx.sendJson(400, Map.of("error", "index must be int")); return; }
            if (index < 0) { ctx.sendJson(400, Map.of("error", "index must be >= 0")); return; }
            chatAgent.truncateMessages(sessionId, index);
            ctx.sendJson(200, Map.of("sessionId", sessionId, "truncatedFrom", index));
        }
    }

    /**
     * DELETE /api/chat/session - 清空会话
     */
    public static final class ClearSession implements RouteHandler {
        private final ChatAgent chatAgent;

        private final LlmReadiness llm;
        public ClearSession(@Inject ChatAgent chatAgent, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.chatAgent = chatAgent;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            String sessionId = ctx.queryParam("sessionId").orElse("");
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!DataUtils.isSafeId(userId)) {
                ctx.sendJson(400, Map.of("error", "userId must match [A-Za-z0-9._-]{1,64}"));
                return;
            }
            // 未指定 sessionId → 清当前用户的活动会话
            if (sessionId.isBlank()) sessionId = chatAgent.currentSession(userId);
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(200, Map.of("success", true, "cleared", ""));
                return;
            }
            // 归属校验（2026-11-15 补）：此前任何 userId 都能删任何会话
            String owner = chatAgent.sessionOwner(sessionId);
            if (owner != null && !owner.equals(userId)) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            chatAgent.clearSession(sessionId);
            ctx.sendJson(200, Map.of("success", true, "cleared", sessionId));
        }
    }

    /** POST /api/chat/hitl/respond — 审批决定（allow/deny），恢复挂起的对话。 */
    public static final class RespondHitl implements RouteHandler {
        private final ChatAgent chatAgent;
        public RespondHitl(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String toolCallId = (String) body.get("toolCallId");
            String decision = (String) body.get("decision");
            if (toolCallId == null || toolCallId.isBlank()
                    || decision == null || decision.isBlank()) {
                ctx.sendJson(400, Map.of("error", "toolCallId 与 decision 必填"));
                return;
            }
            ChatAgent.ChatResponse response = chatAgent.resume(toolCallId, decision);
            if (response == null) {
                ctx.sendJson(404, Map.of("error", "挂起单不存在或已过期: " + toolCallId));
                return;
            }
            ctx.sendJson(200, serializeResponse(response));
        }
    }

    /**
     * 序列化ChatResponse为JSON
     */
    private static Map<String, Object> serializeResponse(ChatAgent.ChatResponse response) {
        return switch (response) {
            case ChatAgent.ChatResponse.TextResponse text -> Map.of(
                "type", "TEXT",
                "text", text.text()
            );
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
                "streamUrl", diagStream.streamUrl()
            );
            case ChatAgent.ChatResponse.ProfileGuidanceResponse guidance -> Map.of(
                "type", "PROFILE_GUIDANCE",
                "text", guidance.text(),
                "guidance", guidance.guidance()
            );
            case ChatAgent.ChatResponse.ToolTraceResponse trace -> Map.of(
                "type", "TOOL_TRACE",
                "text", trace.text(),
                "sessionId", trace.sessionId(),
                "tools", trace.tools().stream().map(t -> Map.of(
                    "tool", t.tool(),
                    "argsSummary", t.argsSummary() != null ? t.argsSummary() : "",
                    "resultSummary", t.resultSummary() != null ? t.resultSummary() : "",
                    "elapsedMs", t.elapsedMs())).toList()
            );
            case ChatAgent.ChatResponse.ApprovalResponse appr -> Map.of(
                "type", "APPROVAL_REQUEST",
                "text", appr.text(),
                "sessionId", appr.sessionId(),
                "toolCallId", appr.toolCallId(),
                "toolName", appr.toolName(),
                "toolArgsJson", appr.toolArgsJson()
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
