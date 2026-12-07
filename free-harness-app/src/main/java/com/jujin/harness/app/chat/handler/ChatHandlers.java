package com.jujin.harness.app.chat.handler;

import com.jujin.harness.app.web.HandlerSupport;

import com.jujin.harness.app.chat.ChatAgent;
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

/**
 * Chat相关HTTP端点
 */
public final class ChatHandlers {

    private ChatHandlers() {}

    private static String accountId(HttpExchange ctx) {
        return ctx.queryParam("accountId").orElse(
            com.jujin.harness.app.chat.ChatSessionStore.DEFAULT_ACCOUNT);
    }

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
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            Map<String, Object> body = ctx.bodyAsJson(Map.class);

            String userId = (String) body.getOrDefault("userId", ChatAgent.DEFAULT_USER_ID);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            String message = (String) body.get("message");
            String sessionId = (String) body.get("sessionId");

            if (message == null || message.isBlank()) {
                ctx.sendJson(400, Map.of("error", "message is required"));
                return;
            }

            String accountId = (String) body.get("accountId");
            if (accountId != null && !accountId.isBlank()
                    && !HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            ChatAgent.ChatResponse response = chatAgent.chat(
                userId, message, null, sessionId, bodyList(body, "attachmentIds"), accountId);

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
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            String accountId = accountId(ctx);
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;

            // ?sessionId= → 附带该会话的原始消息流（前端刷新恢复对话用）
            String sessionId = ctx.queryParam("sessionId").orElse("");
            if (sessionId.isBlank()) sessionId = chatAgent.currentSession(userId, accountId);
            if (sessionId == null) sessionId = "";   // 该用户从未建会话（TUI 新用户等）
            if (!sessionId.isBlank()) {
                if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
                if (!accountId.equals(accountOf(chatAgent, sessionId))) {
                    ctx.sendJson(404, Map.of("error", "会话不属于当前账户")); return;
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
                    "sessions", chatAgent.sessions(userId, accountId),
                    "current", sessionId,
                    "sessionId", sessionId,
                    "messages", messages
                ));
                return;
            }

            var sessions = chatAgent.sessions(userId, accountId);
            var current = chatAgent.currentSession(userId, accountId);
            ctx.sendJson(200, Map.of(
                "userId", userId,
                "accountId", accountId,
                "sessions", sessions,
                "current", current == null ? "" : current
            ));
        }
    }

    /**
     * GET /api/chat/stream?userId=&message= - 对话 SSE 流（工具调用渐进可见）。
     *
     * <p>事件序列（block delta 模型，2026-11-16）：
     * <pre>
     * start                                   会话开始
     * block_start {index, blockType, ...}     text / tool_use / tool_result 块开始
     * block_delta {index, text}               text 块的增量（前端按 index 累加）
     * usage {prompt, cacheHit, completion}    token 用量
     * result {data}                           最终结果（含完整 blocks 序列）
     * error {condition, message}              错误（condition 供前端映射文案）
     * </pre>
     * 兼容：旧客户端只看 delta/tool 事件仍可工作——新事件是增量补充。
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
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            String message = ctx.queryParam("message").orElse("");
            if (message.isBlank()) {
                ctx.sendJson(400, Map.of("error", "message is required"));
                return;
            }
            String sessionId = ctx.queryParam("sessionId").orElse("");
            String accountId = ctx.queryParam("accountId").orElse("");
            if (!accountId.isBlank()
                    && !HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            var attachmentIds = queryList(ctx, "attachmentIds");
            try (SseEmitter emitter = ctx.sse()) {
                var heartbeat = HandlerSupport.startHeartbeat(emitter, HandlerSupport.HEARTBEAT_SECONDS);
                try {
                    synchronized (emitter) { emitter.send(JsonUtils.toJson(Map.of("status", "start"))); }
                    // 块索引（block delta）：前端按 (index,type) 累积渲染。
                    // 工具块一对占两个 index（tool_use + tool_result）；正文块单向累加。
                    var blockIndex = new java.util.concurrent.atomic.AtomicInteger(-1);
                    var textBlockIndex = new java.util.concurrent.atomic.AtomicInteger(-1);
                    ChatAgent.ChatResponse response = chatAgent.chat(userId, message, new ChatAgent.ChatListener() {
                        @Override public void onToolUse(com.jujin.harness.agent.runner.AgentRunner.ToolUse use) {
                            int useIdx = blockIndex.incrementAndGet();
                            int resultIdx = blockIndex.incrementAndGet();
                            synchronized (emitter) {
                                try {
                                    // 块开始：工具调用（args 摘要）+ 工具结果（结果摘要）成对下发
                                    emitter.send(JsonUtils.toJson(Map.of(
                                        "status", "block_start", "index", useIdx,
                                        "blockType", "tool_use", "tool", use.tool(),
                                        "argsSummary", use.argsSummary() != null ? use.argsSummary() : "")));
                                    emitter.send(JsonUtils.toJson(Map.of(
                                        "status", "block_start", "index", resultIdx,
                                        "blockType", "tool_result", "tool", use.tool(),
                                        "summary", use.resultSummary() != null ? use.resultSummary() : "",
                                        "elapsedMs", use.elapsedMs())));
                                } catch (Exception ignored) { }
                            }
                        }
                        @Override public void onDelta(String delta) {
                            int idx = textBlockIndex.get();
                            synchronized (emitter) {
                                try {
                                    if (idx < 0) {
                                        // 首个增量：开一个 text 块
                                        int newIdx = blockIndex.incrementAndGet();
                                        textBlockIndex.set(newIdx);
                                        emitter.send(JsonUtils.toJson(Map.of(
                                            "status", "block_start", "index", newIdx,
                                            "blockType", "text")));
                                    }
                                    emitter.send(JsonUtils.toJson(Map.of(
                                        "status", "block_delta",
                                        "index", textBlockIndex.get(), "text", delta)));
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
                    }, sessionId, attachmentIds, accountId);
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
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            String accountId = accountId(ctx);
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            String sessionId = chatAgent.createSession(userId, accountId);
            ctx.sendJson(200, Map.of("userId", userId, "accountId", accountId,
                "sessionId", sessionId));
        }
    }

    /** POST /api/chat/session/switch?userId=&sessionId= — 切换当前会话（多会话切换器）。 */
    public static final class SwitchSession implements RouteHandler {
        private final ChatAgent chatAgent;
        public SwitchSession(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            String sessionId = ctx.queryParam("sessionId").orElse("");
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            if (sessionId.isBlank()
                || !HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String accountId = accountId(ctx);
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            String switched = chatAgent.useSession(userId, accountId, sessionId);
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
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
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
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            if (sessionId.isBlank()
                || !HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String accountId = accountId(ctx);
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            if (!accountId.equals(accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户")); return;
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
            if (sessionId.isBlank()
                || !HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            String accountId = accountId(ctx);
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            // 归属校验（与 switch 同口径）
            String owner = chatAgent.currentSession(userId, accountId);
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
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            String sessionId = ctx.queryParam("sessionId").orElse("");
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            String accountId = accountId(ctx);
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            // 未指定 sessionId → 清当前用户/账户的活动会话
            if (sessionId.isBlank()) sessionId = chatAgent.currentSession(userId, accountId);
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
            if (!accountId.equals(accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户")); return;
            }
            chatAgent.clearSession(sessionId);
            ctx.sendJson(200, Map.of("success", true, "cleared", sessionId));
        }
    }

    /** POST /api/chat/hitl/respond — 审批决定（allow/deny），恢复挂起的对话。 */
    private static String accountOf(ChatAgent agent, String sessionId) {
        String account = agent.sessionAccount(sessionId);
        return account != null ? account
            : com.jujin.harness.app.chat.ChatSessionStore.DEFAULT_ACCOUNT;
    }

    public static final class RespondHitl implements RouteHandler {
        private final ChatAgent chatAgent;
        public RespondHitl(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String toolCallId = (String) body.get("toolCallId");
            String decision = (String) body.get("decision");
            String sessionId = (String) body.get("sessionId");
            if (toolCallId == null || toolCallId.isBlank()
                    || decision == null || decision.isBlank()) {
                ctx.sendJson(400, Map.of("error", "toolCallId 与 decision 必填"));
                return;
            }
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(400, Map.of("error", "sessionId 必填（审批必须绑定发起会话）"));
                return;
            }
            if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            ChatAgent.ChatResponse response = chatAgent.resume(toolCallId, decision, sessionId);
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
