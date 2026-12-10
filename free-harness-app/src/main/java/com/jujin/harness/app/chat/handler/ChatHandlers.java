package com.jujin.harness.app.chat.handler;

import com.jujin.harness.app.web.HandlerSupport;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.ops.AdminAuth;
import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TickerNormalizer;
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
            if (sessionId != null && !sessionId.isBlank()
                    && !HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;

            if (message == null || message.isBlank()) {
                ctx.sendJson(400, Map.of("error", "message is required"));
                return;
            }

            String accountId = (String) body.get("accountId");
            if (accountId != null && !accountId.isBlank()
                    && !HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            ChatAgent.ChatResponse response = chatAgent.chat(
                userId, message, null, sessionId, bodyList(body, "attachmentIds"), accountId);

            if (response instanceof ChatAgent.ChatResponse.BusyResponse) {
                ctx.sendJson(409, serializeResponse(response));
                return;
            }
            ctx.sendJson(200, serializeResponse(response));
        }
    }

    /** GET /api/chat/search?q=&userId=&accountId=&limit= — 当前用户跨会话消息搜索。 */
    public static final class SearchMessages implements RouteHandler {
        private final ChatSessionStore sessions;
        public SearchMessages(@Inject ChatSessionStore sessions) { this.sessions = sessions; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            String accountId = accountId(ctx);
            String q = ctx.queryParam("q").orElse("").strip();
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            if (q.isBlank()) {
                ctx.sendJson(400, Map.of("error", "q is required"));
                return;
            }
            int limit = 30;
            try {
                limit = Math.max(1, Math.min(50,
                    Integer.parseInt(ctx.queryParam("limit").orElse("30"))));
            } catch (Exception ignored) { }
            var hits = sessions.search(userId, accountId, q, limit);
            ctx.sendJson(200, Map.of(
                "query", q,
                "count", hits.size(),
                "hits", hits.stream().map(h -> {
                    var m = new java.util.LinkedHashMap<String, Object>();
                    m.put("sessionId", h.sessionId());
                    m.put("sessionTitle", h.sessionTitle());
                    m.put("role", h.role());
                    m.put("messageIndex", h.messageIndex());
                    m.put("timestamp", h.timestamp());
                    m.put("snippet", h.snippet());
                    return m;
                }).toList()));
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
                // 归属校验：不能凭 sessionId 读取其他用户的会话（与 clear/status/stop 同口径）。
                String owner = chatAgent.sessionOwner(sessionId);
                if (owner != null && !owner.equals(userId)) {
                    ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                    return;
                }
                if (!accountId.equals(accountOf(chatAgent, sessionId))) {
                    ctx.sendJson(404, Map.of("error", "会话不属于当前账户")); return;
                }
                var messages = chatAgent.messages(sessionId).stream()
                    .map(ChatHandlers::messageJson)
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
     * GET /api/chat/stream?userId=&message= - 对话 SSE 流（工具调用渐进可见；旧客户/ TUI 兼容）。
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
     * 只发块协议事件；旧 GET 客户端（TUI）同时识别 block_* 与旧字段。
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
            if (!sessionId.isBlank()
                    && !HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String accountId = ctx.queryParam("accountId").orElse("");
            if (!accountId.isBlank()
                    && !HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            streamChat(ctx, chatAgent, userId, message, sessionId, accountId,
                queryList(ctx, "attachmentIds"));
        }
    }

    /**
     * POST /api/chat/stream — 与 GET 同一 SSE 协议，message 走 JSON body，
     * 避免长消息/附件列表撞 URL 长度上限。旧 GET 保留给 TUI/旧客户端。
     */
    public static final class ChatStreamPost implements RouteHandler {
        private final ChatAgent chatAgent;
        private final LlmReadiness llm;
        public ChatStreamPost(@Inject ChatAgent chatAgent, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.chatAgent = chatAgent;
        }
        @Override @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String userId = body.get("userId") instanceof String s
                ? s : ChatAgent.DEFAULT_USER_ID;
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            String message = body.get("message") instanceof String s ? s : "";
            if (message.isBlank()) {
                ctx.sendJson(400, Map.of("error", "message is required"));
                return;
            }
            String sessionId = body.get("sessionId") instanceof String s ? s : "";
            if (!sessionId.isBlank()
                    && !HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String accountId = body.get("accountId") instanceof String s ? s : "";
            if (!accountId.isBlank()
                    && !HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            streamChat(ctx, chatAgent, userId, message, sessionId, accountId,
                bodyList(body, "attachmentIds"));
        }
    }

    /** GET/POST 共用的 SSE 执行体（调用方已完成参数校验）。 */
    private static void streamChat(HttpExchange ctx, ChatAgent chatAgent, String userId,
                                   String message, String sessionId, String accountId,
                                   List<String> attachmentIds) throws Exception {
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
                if (response instanceof ChatAgent.ChatResponse.BusyResponse busy) {
                    synchronized (emitter) {
                        emitter.send(JsonUtils.toJson(Map.of(
                            "status", "error",
                            "condition", "busy",
                            "message", busy.text())));
                    }
                    return;
                }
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
                .map(ChatHandlers::messageJson)
                .toList();
            ctx.sendJson(200, Map.of("userId", userId, "sessionId", switched, "messages", messages));
        }
    }

    /** POST /api/chat/diagnosis — 深度诊断 SSE 结束后把最终报告补写进 chat 历史。 */
    public static final class RecordDiagnosis implements RouteHandler {
        private final ChatAgent chatAgent;
        public RecordDiagnosis(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String sessionId = body.get("sessionId") instanceof String s ? s : "";
            String code = body.get("code") instanceof String s ? s : "";
            if (sessionId.isBlank() || code.isBlank()) {
                ctx.sendJson(400, Map.of("error", "sessionId 与 code 必填"));
                return;
            }
            if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String userId = body.get("userId") instanceof String s
                ? s : ChatAgent.DEFAULT_USER_ID;
            String accountId = body.get("accountId") instanceof String s && !s.isBlank()
                ? s : ChatSessionStore.DEFAULT_ACCOUNT;
            if (!requireSessionAccess(ctx, chatAgent, sessionId, userId, accountId)) return;
            String normalized = TickerNormalizer.normalize(code, Market.CN);
            if (normalized.isBlank()) {
                ctx.sendJson(400, Map.of("error", "无法识别的股票代码"));
                return;
            }
            boolean recorded = chatAgent.recordDeepDiagnosis(sessionId, normalized);
            ctx.sendJson(200, Map.of("recorded", recorded, "code", normalized));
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

    /** 会话消息 → 历史 API JSON（文本 + 可选结构化 blocks，刷新可恢复工具轨迹）。 */
    private static Map<String, Object> messageJson(com.jujin.harness.app.chat.ChatMessage m) {
        var out = new java.util.LinkedHashMap<String, Object>();
        out.put("role", m.role().name().toLowerCase());
        out.put("content", m.content() != null ? m.content() : "");
        out.put("timestamp", m.timestamp() != null
            ? m.timestamp().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            : 0L);
        if (m.hasBlocks()) {
            out.put("blocks", com.jujin.harness.app.chat.ChatSessionStore.blocksToJson(m.blocks()));
        }
        return out;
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
        // 兼容 GET 的逗号串搬进 JSON body；空串/空白视为无附件。
        if (v instanceof String s && !s.isBlank()) {
            var out = new ArrayList<String>();
            for (String part : s.split(",")) if (!part.isBlank()) out.add(part.strip());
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

    /** POST /api/chat/session/truncate?sessionId=&content=&index= — 编辑重发（content 优先，index 兼容）。 */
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
            // 归属校验（与 clear/status 同口径）：允许编辑非当前会话，但不能跨用户/账户。
            String owner = chatAgent.sessionOwner(sessionId);
            if (owner != null && !owner.equals(userId)) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            if (!accountId.equals(accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户")); return;
            }
            String content = ctx.queryParam("content").orElse("");
            String indexRaw = ctx.queryParam("index").orElse("");
            boolean truncated;
            boolean persisted;
            try {
                if (!content.isBlank()) {
                    Integer hint = null;
                    try {
                        if (!indexRaw.isBlank()) hint = Integer.parseInt(indexRaw);
                    } catch (NumberFormatException ignored) { /* content 仍可定位 */ }
                    var outcome = chatAgent.truncateForEditWithResult(sessionId, content, hint);
                    truncated = outcome.truncated();
                    persisted = outcome.persisted();
                } else {
                    int index;
                    try { index = Integer.parseInt(indexRaw); }
                    catch (NumberFormatException e) {
                        ctx.sendJson(400, Map.of("error", "index must be int")); return;
                    }
                    if (index < 0) {
                        ctx.sendJson(400, Map.of("error", "index must be >= 0")); return;
                    }
                    var outcome = chatAgent.truncateMessagesWithResult(sessionId, index);
                    truncated = outcome.removed() > 0;
                    persisted = outcome.persisted();
                }
                if (!truncated) {
                    ctx.sendJson(404, Map.of("error", "未找到要编辑的 user 消息"));
                    return;
                }
            } catch (ChatAgent.SessionBusyException busy) {
                ctx.sendJson(409, Map.of(
                    "error", busy.getMessage(),
                    "status", statusMap(busy.status)));
                return;
            }
            ctx.sendJson(200, Map.of("sessionId", sessionId,
                "truncatedFrom", content.isBlank() ? "index" : "content",
                "persisted", persisted));
        }
    }

    /** POST /api/chat/session/regenerate — 从最后一条 user 起截断，供“重新生成”。 */
    public static final class RegenerateSession implements RouteHandler {
        private final ChatAgent chatAgent;
        private final LlmReadiness llm;
        public RegenerateSession(@Inject ChatAgent chatAgent, @Inject LlmReadiness llm) {
            this.chatAgent = chatAgent;
            this.llm = llm;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            String sessionId = ctx.queryParam("sessionId").orElse("");
            if (sessionId.isBlank()
                || !HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            String accountId = accountId(ctx);
            if (!requireSessionAccess(ctx, chatAgent, sessionId, userId, accountId)) return;
            ChatAgent.Regenerated regenerated;
            try {
                regenerated = chatAgent.truncateForRegenerate(sessionId);
            } catch (ChatAgent.SessionBusyException busy) {
                ctx.sendJson(409, Map.of(
                    "error", busy.getMessage(),
                    "status", statusMap(busy.status)));
                return;
            }
            if (regenerated == null) {
                ctx.sendJson(404, Map.of("error", "会话没有可重新生成的 user 消息"));
                return;
            }
            var out = new java.util.LinkedHashMap<String, Object>();
            out.put("sessionId", sessionId);
            out.put("regenerated", true);
            out.put("message", regenerated.message());
            out.put("attachmentIds", regenerated.attachmentIds());
            out.put("persisted", regenerated.persisted());
            ctx.sendJson(200, out);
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
            if (!sessionId.isBlank()
                    && !HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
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
            try {
                chatAgent.clearSession(sessionId);
            } catch (ChatAgent.SessionBusyException busy) {
                ctx.sendJson(409, Map.of(
                    "error", busy.getMessage(),
                    "status", statusMap(busy.status)));
                return;
            }
            ctx.sendJson(200, Map.of("success", true, "cleared", sessionId));
        }
    }

    /** GET /api/chat/status — 会话运行态（busy / pendingHitl / removable）。 */
    public static final class GetChatStatus implements RouteHandler {
        private final ChatAgent chatAgent;
        public GetChatStatus(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String sessionId = ctx.queryParam("sessionId").orElse("");
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            String accountId = accountId(ctx);
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            if (sessionId.isBlank()) sessionId = chatAgent.currentSession(userId, accountId);
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(200, Map.of("sessionId", "", "busy", false, "admitting", false,
                    "pendingHitl", 0, "queuedSteers", 0, "cancelRequested", false,
                    "occupied", false, "removable", true));
                return;
            }
            if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String owner = chatAgent.sessionOwner(sessionId);
            if (owner != null && !owner.equals(userId)) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            if (!accountId.equals(accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
                return;
            }
            ctx.sendJson(200, statusMap(chatAgent.status(sessionId)));
        }
    }

    /** POST /api/chat/stop — 停止当前会话的 chat 运行（不清历史、不删会话）。 */
    public static final class StopChat implements RouteHandler {
        private final ChatAgent chatAgent;
        public StopChat(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String sessionId = body.get("sessionId") instanceof String s ? s : "";
            String userId = body.get("userId") instanceof String s
                ? s : ChatAgent.DEFAULT_USER_ID;
            String accountId = body.get("accountId") instanceof String s && !s.isBlank()
                ? s : com.jujin.harness.app.chat.ChatSessionStore.DEFAULT_ACCOUNT;
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            if (sessionId.isBlank()) sessionId = chatAgent.currentSession(userId, accountId);
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(200, Map.of("stopped", false, "sessionId", ""));
                return;
            }
            if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String owner = chatAgent.sessionOwner(sessionId);
            if (owner != null && !owner.equals(userId)) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            if (!accountId.equals(accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
                return;
            }
            boolean stopped = chatAgent.stop(sessionId);
            ctx.sendJson(200, Map.of("stopped", stopped, "sessionId", sessionId,
                "status", statusMap(chatAgent.status(sessionId))));
        }
    }

    /** POST /api/chat/queue — 运行中排队（当前 run 结束后自动执行一条）。 */
    public static final class QueueChat implements RouteHandler {
        private final ChatAgent chatAgent;
        public QueueChat(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            // 不预检 LLM：只有会话已有活跃 run 才会受理排队，而活跃 run 意味着 LLM 已就绪。
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String userId = body.get("userId") instanceof String s
                ? s : ChatAgent.DEFAULT_USER_ID;
            String message = body.get("message") instanceof String s ? s : "";
            String sessionId = body.get("sessionId") instanceof String s ? s : "";
            String accountId = body.get("accountId") instanceof String s && !s.isBlank()
                ? s : com.jujin.harness.app.chat.ChatSessionStore.DEFAULT_ACCOUNT;
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            if (message.isBlank()) {
                ctx.sendJson(400, Map.of("error", "message is required"));
                return;
            }
            if (message.length() > 2000) {
                ctx.sendJson(400, Map.of("error", "message 不能超过 2000 字符"));
                return;
            }
            if (sessionId.isBlank()) sessionId = chatAgent.currentSession(userId, accountId);
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(409, Map.of("queued", false, "reason", "no_active_run",
                    "sessionId", ""));
                return;
            }
            if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String owner = chatAgent.sessionOwner(sessionId);
            if (owner != null && !owner.equals(userId)) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            if (!accountId.equals(accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
                return;
            }
            var result = chatAgent.enqueue(userId, message, sessionId,
                bodyList(body, "attachmentIds"), accountId);
            if (result.queued()) {
                ctx.sendJson(202, Map.of("queued", true, "sessionId", sessionId,
                    "queueId", result.queueId(), "position", 1));
                return;
            }
            ctx.sendJson(409, Map.of("queued", false, "reason", result.reason(),
                "sessionId", sessionId));
        }
    }

    /** GET /api/chat/queue?sessionId= — 当前会话排队状态（客户端轮询）。 */
    public static final class GetQueue implements RouteHandler {
        private final ChatAgent chatAgent;
        public GetQueue(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String sessionId = ctx.queryParam("sessionId").orElse("");
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            String accountId = accountId(ctx);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            if (sessionId.isBlank()) sessionId = chatAgent.currentSession(userId, accountId);
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(200, Map.of("queued", false));
                return;
            }
            if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String owner = chatAgent.sessionOwner(sessionId);
            if (owner != null && !owner.equals(userId)) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            if (!accountId.equals(accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
                return;
            }
            var snapshot = chatAgent.queueStatus(sessionId);
            if (snapshot == null) {
                ctx.sendJson(200, Map.of("queued", false, "sessionId", sessionId));
                return;
            }
            var m = new java.util.LinkedHashMap<String, Object>();
            m.put("queued", "queued".equals(snapshot.state()));
            m.put("sessionId", sessionId);
            m.put("queueId", snapshot.queueId());
            m.put("state", snapshot.state());
            m.put("preview", snapshot.preview());
            m.put("createdAt", snapshot.createdAt());
            if (snapshot.error() != null) m.put("error", snapshot.error());
            ctx.sendJson(200, m);
        }
    }

    /** DELETE /api/chat/queue?sessionId= — 取消进行中的排队，或清理已结束状态。 */
    public static final class ClearQueue implements RouteHandler {
        private final ChatAgent chatAgent;
        public ClearQueue(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String sessionId = ctx.queryParam("sessionId").orElse("");
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            String accountId = accountId(ctx);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            if (sessionId.isBlank()) sessionId = chatAgent.currentSession(userId, accountId);
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(200, Map.of("cleared", false, "sessionId", ""));
                return;
            }
            if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String owner = chatAgent.sessionOwner(sessionId);
            if (owner != null && !owner.equals(userId)) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            if (!accountId.equals(accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
                return;
            }
            ctx.sendJson(200, Map.of("cleared", chatAgent.clearQueue(sessionId),
                "sessionId", sessionId));
        }
    }

    /** POST /api/chat/steer — 运行中插话（只入当前 run 邮箱，不新起一轮）。 */
    public static final class SteerChat implements RouteHandler {
        private final ChatAgent chatAgent;
        public SteerChat(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String sessionId = body.get("sessionId") instanceof String s ? s : "";
            String message = body.get("message") instanceof String s ? s : "";
            String userId = body.get("userId") instanceof String s
                ? s : ChatAgent.DEFAULT_USER_ID;
            String accountId = body.get("accountId") instanceof String s && !s.isBlank()
                ? s : com.jujin.harness.app.chat.ChatSessionStore.DEFAULT_ACCOUNT;
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            if (sessionId.isBlank()) sessionId = chatAgent.currentSession(userId, accountId);
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(409, Map.of("steered", false, "reason", "no_active_run",
                    "sessionId", ""));
                return;
            }
            if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String owner = chatAgent.sessionOwner(sessionId);
            if (owner != null && !owner.equals(userId)) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            if (!accountId.equals(accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
                return;
            }
            var result = chatAgent.steer(sessionId, message);
            if (result.steered()) {
                ctx.sendJson(200, Map.of("steered", true, "sessionId", sessionId,
                    "queuedSteers", result.queuedSteers(),
                    "status", statusMap(chatAgent.status(sessionId))));
                return;
            }
            int httpStatus = switch (result.reason()) {
                case "message_too_long", "empty_message" -> 400;
                default -> 409;
            };
            ctx.sendJson(httpStatus, Map.of("steered", false, "reason", result.reason(),
                "sessionId", sessionId, "queuedSteers", result.queuedSteers()));
        }
    }

    /** POST /api/chat/hitl/respond — 审批决定（approve/reject/skip，可带备注/记住/参数修正）。 */
    private static String accountOf(ChatAgent agent, String sessionId) {
        String account = agent.sessionAccount(sessionId);
        return account != null ? account
            : com.jujin.harness.app.chat.ChatSessionStore.DEFAULT_ACCOUNT;
    }

    /** 审批/模式端点共用归属校验：会话必须属于请求用户与账户（旧会话无 owner 时放行）。 */
    private static boolean requireSessionAccess(HttpExchange ctx, ChatAgent agent,
                                                String sessionId, String userId,
                                                String accountId) throws Exception {
        if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return false;
        if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return false;
        String owner = agent.sessionOwner(sessionId);
        if (owner != null && !owner.equals(userId)) {
            ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
            return false;
        }
        if (!accountId.equals(accountOf(agent, sessionId))) {
            ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
            return false;
        }
        return true;
    }

    public static final class RespondHitl implements RouteHandler {
        private final ChatAgent chatAgent;
        private final AdminAuth auth;
        public RespondHitl(@Inject ChatAgent chatAgent, @Inject AdminAuth auth) {
            this.chatAgent = chatAgent;
            this.auth = auth;
        }
        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;   // 审批是安全操作：仅 loopback 或 admin token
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
            String userId = body.get("userId") instanceof String s
                ? s : ChatAgent.DEFAULT_USER_ID;
            String accountId = body.get("accountId") instanceof String s && !s.isBlank()
                ? s : ChatSessionStore.DEFAULT_ACCOUNT;
            if (!requireSessionAccess(ctx, chatAgent, sessionId, userId, accountId)) return;

            com.jujin.harness.agent.approval.ApprovalDecision d;
            try {
                var action = com.jujin.harness.agent.approval.ApprovalAction.parse(decision);
                String comment = body.get("comment") instanceof String c ? c : "";
                boolean remember = Boolean.TRUE.equals(body.get("remember"));
                Map<String, Object> modified = body.get("modifiedArgs") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m : null;
                d = new com.jujin.harness.agent.approval.ApprovalDecision(
                    action, comment, remember, modified);
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()
                    + "（可用 approve/allow、reject/deny、skip）"));
                return;
            }

            if ("1".equals(ctx.queryParam("stream").orElse(""))) {
                streamRespond(ctx, toolCallId, d, sessionId);
                return;
            }
            ChatAgent.ChatResponse response = chatAgent.resume(toolCallId, d, sessionId);
            if (response == null) {
                ctx.sendJson(404, Map.of("error", "挂起单不存在、已过期或不属于当前会话: "
                    + toolCallId));
                return;
            }
            if (response instanceof ChatAgent.ChatResponse.BusyResponse) {
                ctx.sendJson(409, serializeResponse(response));
                return;
            }
            ctx.sendJson(200, serializeResponse(response));
        }

        /** 最后一张卡决策后流式续跑；未齐备的批次只返回剩余卡。 */
        private void streamRespond(HttpExchange ctx, String toolCallId,
                                   com.jujin.harness.agent.approval.ApprovalDecision d,
                                   String sessionId) throws Exception {
            String runId = newRunId();
            try (SseEmitter emitter = ctx.sse()) {
                var heartbeat = HandlerSupport.startHeartbeat(emitter, HandlerSupport.HEARTBEAT_SECONDS);
                try {
                    startSse(emitter, runId);
                    ChatAgent.ChatResponse response = chatAgent.resume(
                        toolCallId, d, sessionId, new SseChatListener(emitter, runId));
                    if (response == null) {
                        sendError(emitter, new IllegalStateException(
                            "挂起单不存在、已过期或不属于当前会话: " + toolCallId), runId);
                    } else if (response instanceof ChatAgent.ChatResponse.BusyResponse busy) {
                        sendBusy(emitter, busy.text(), runId);
                    } else {
                        sendResult(emitter, response, runId);
                    }
                } catch (Exception e) {
                    sendError(emitter, e, runId);
                } finally {
                    sendDone(emitter, runId);
                    heartbeat.shutdown();
                }
            }
        }
    }

    /** GET /api/chat/hitl/pending?sessionId= — 当前会话未决批次（刷新/重启 TUI 后恢复）。 */
    public static final class PendingHitl implements RouteHandler {
        private final ChatAgent chatAgent;
        private final AdminAuth auth;
        public PendingHitl(@Inject ChatAgent chatAgent, @Inject AdminAuth auth) {
            this.chatAgent = chatAgent;
            this.auth = auth;
        }
        @Override
        public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String sessionId = ctx.queryParam("sessionId").orElse("");
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(400, Map.of("error", "sessionId 必填"));
                return;
            }
            if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            String accountId = accountId(ctx);
            if (!requireSessionAccess(ctx, chatAgent, sessionId, userId, accountId)) return;
            var pending = chatAgent.pendingApprovals(sessionId);
            var arr = new java.util.ArrayList<Map<String, Object>>();
            for (var p : pending) {
                var m = new java.util.LinkedHashMap<String, Object>();
                m.put("batchId", p.batchId());
                m.put("sessionId", p.sessionId());
                m.put("createdAt", p.createdAt());
                m.put("degraded", p.degraded());
                m.put("calls", p.calls().stream().map(c -> {
                    var cm = new java.util.LinkedHashMap<String, Object>();
                    cm.put("toolCallId", c.toolCallId());
                    cm.put("toolName", c.toolName());
                    cm.put("toolArgsJson", c.toolArgsJson());
                    cm.put("title", ChatAgent.approvalTitle(c.toolName()));
                    cm.put("summary", ChatAgent.approvalSummary(c.toolArgsJson()));
                    cm.put("reason", c.reason());
                    cm.put("readOnly", c.readOnly());
                    cm.put("alwaysAsk", c.alwaysAsk());
                    cm.put("decided", p.decisions().containsKey(c.toolCallId()));
                    return cm;
                }).toList());
                arr.add(m);
            }
            ctx.sendJson(200, Map.of("pending", arr));
        }
    }

    /** GET /api/chat/approval/mode?sessionId= — 会话审批模式与记忆条数。 */
    public static final class GetApprovalMode implements RouteHandler {
        private final ChatAgent chatAgent;
        private final AdminAuth auth;
        public GetApprovalMode(@Inject ChatAgent chatAgent, @Inject AdminAuth auth) {
            this.chatAgent = chatAgent;
            this.auth = auth;
        }
        @Override
        public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String sessionId = ctx.queryParam("sessionId").orElse("");
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(400, Map.of("error", "sessionId 必填"));
                return;
            }
            if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            String accountId = accountId(ctx);
            if (!requireSessionAccess(ctx, chatAgent, sessionId, userId, accountId)) return;
            var scope = chatAgent.approvalScope(sessionId);
            ctx.sendJson(200, Map.of("sessionId", sessionId, "mode", scope.mode().wire(),
                "remembered", scope.rememberedCount()));
        }
    }

    /** POST /api/chat/approval/mode — {sessionId, mode: ask|auto|readonly}。 */
    public static final class SetApprovalMode implements RouteHandler {
        private final ChatAgent chatAgent;
        private final AdminAuth auth;
        public SetApprovalMode(@Inject ChatAgent chatAgent, @Inject AdminAuth auth) {
            this.chatAgent = chatAgent;
            this.auth = auth;
        }
        @Override
        public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String sessionId = (String) body.get("sessionId");
            String mode = (String) body.get("mode");
            if (sessionId == null || sessionId.isBlank() || mode == null || mode.isBlank()) {
                ctx.sendJson(400, Map.of("error", "sessionId 与 mode 必填"));
                return;
            }
            if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String userId = body.get("userId") instanceof String s
                ? s : ChatAgent.DEFAULT_USER_ID;
            String accountId = body.get("accountId") instanceof String s && !s.isBlank()
                ? s : ChatSessionStore.DEFAULT_ACCOUNT;
            if (!requireSessionAccess(ctx, chatAgent, sessionId, userId, accountId)) return;
            try {
                var parsed = com.jujin.harness.agent.approval.ApprovalMode.parse(mode);
                chatAgent.setApprovalMode(sessionId, parsed);
                ctx.sendJson(200, Map.of("sessionId", sessionId, "mode", parsed.wire(),
                    "remembered", chatAgent.approvalScope(sessionId).rememberedCount()));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()
                    + "（可用 ask/auto/readonly）"));
            }
        }
    }

    /** 会话运行态 → JSON（status/stop/clear 共用）。 */
    private static Map<String, Object> statusMap(ChatAgent.ChatSessionStatus s) {
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("sessionId", s.sessionId());
        m.put("busy", s.busy());
        m.put("admitting", s.admitting());
        m.put("pendingHitl", s.pendingHitl());
        m.put("queuedSteers", s.queuedSteers());
        if (s.activeRunId() != null) m.put("activeRunId", s.activeRunId());
        m.put("startedAt", s.startedAt());
        m.put("cancelRequested", s.cancelRequested());
        m.put("occupied", s.occupied());
        m.put("removable", s.removable());
        return m;
    }

    /**
     * 序列化ChatResponse为JSON
     */
    private static String newRunId() {
        return "run_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static void startSse(SseEmitter emitter, String runId) throws Exception {
        synchronized (emitter) {
            emitter.send(JsonUtils.toJson(Map.of("status", "reset", "runId", runId)));
            emitter.send(JsonUtils.toJson(Map.of("status", "start", "runId", runId)));
        }
    }

    private static void sendResult(SseEmitter emitter, ChatAgent.ChatResponse response,
                                   String runId) throws Exception {
        synchronized (emitter) {
            emitter.send(JsonUtils.toJson(Map.of(
                "status", "result", "runId", runId, "data", serializeResponse(response))));
        }
    }

    private static void sendBusy(SseEmitter emitter, String message, String runId) {
        try {
            synchronized (emitter) {
                emitter.send(JsonUtils.toJson(Map.of(
                    "status", "error", "condition", "busy", "message", message, "runId", runId)));
            }
        } catch (Exception ignored) { }
    }

    private static void sendError(SseEmitter emitter, Exception e, String runId) {
        try {
            synchronized (emitter) {
                emitter.send(JsonUtils.toJson(Map.of(
                    "status", "error", "runId", runId,
                    "message", DataUtils.errorMessage(e),
                    "condition", com.jujin.harness.diagnosis.LlmErrors.code(
                        com.jujin.harness.diagnosis.LlmErrors.classify(e)))));
            }
        } catch (Exception ignored) { }
    }

    private static void sendDone(SseEmitter emitter, String runId) {
        try {
            synchronized (emitter) {
                emitter.send(JsonUtils.toJson(Map.of("status", "done", "runId", runId)));
            }
        } catch (Exception ignored) { }
    }

    /** 流式恢复复用普通 chat 的块协议；只有最后一张卡真正续跑时才产生增量。 */
    private static final class SseChatListener implements ChatAgent.ChatListener {
        private final SseEmitter emitter;
        private final String runId;
        private final java.util.concurrent.atomic.AtomicInteger blockIndex =
            new java.util.concurrent.atomic.AtomicInteger(-1);
        private final java.util.concurrent.atomic.AtomicInteger textBlockIndex =
            new java.util.concurrent.atomic.AtomicInteger(-1);

        SseChatListener(SseEmitter emitter, String runId) {
            this.emitter = emitter;
            this.runId = runId;
        }

        @Override public void onToolUse(com.jujin.harness.agent.runner.AgentRunner.ToolUse use) {
            int useIdx = blockIndex.incrementAndGet();
            int resultIdx = blockIndex.incrementAndGet();
            synchronized (emitter) {
                try {
                    emitter.send(JsonUtils.toJson(Map.of(
                        "status", "block_start", "runId", runId, "index", useIdx,
                        "blockType", "tool_use", "tool", use.tool(),
                        "argsSummary", use.argsSummary() != null ? use.argsSummary() : "")));
                    emitter.send(JsonUtils.toJson(Map.of(
                        "status", "block_start", "runId", runId, "index", resultIdx,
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
                        int newIdx = blockIndex.incrementAndGet();
                        textBlockIndex.set(newIdx);
                        emitter.send(JsonUtils.toJson(Map.of(
                            "status", "block_start", "runId", runId, "index", newIdx,
                            "blockType", "text")));
                    }
                    emitter.send(JsonUtils.toJson(Map.of(
                        "status", "block_delta", "runId", runId,
                        "index", textBlockIndex.get(), "text", delta)));
                } catch (Exception ignored) { }
            }
        }

        @Override public void onUsage(com.jujin.harness.agent.runner.LlmUsage u) {
            synchronized (emitter) {
                try {
                    emitter.send(JsonUtils.toJson(Map.of(
                        "status", "usage", "runId", runId,
                        "prompt", u.promptTokens(),
                        "cacheHit", u.cacheHitTokens(),
                        "completion", u.completionTokens())));
                } catch (Exception ignored) { }
            }
        }
    }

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
