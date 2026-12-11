package com.jujin.harness.app.chat.handler;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/** 运行态/停止/排队/插话路由（B4 拆分）。 */
public final class ChatRunHandlers {

    private ChatRunHandlers() {}

    /** GET /api/chat/status — 会话运行态（busy / pendingHitl / removable）。 */
    public static final class GetChatStatus implements RouteHandler {
        private final ChatAgent chatAgent;
        public GetChatStatus(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String sessionId = ctx.queryParam("sessionId").orElse("");
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            String accountId = ChatHandlerSupport.accountId(ctx);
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
            if (!accountId.equals(ChatHandlerSupport.accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
                return;
            }
            ctx.sendJson(200, ChatHandlerSupport.statusMap(chatAgent.status(sessionId)));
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
                ? s : ChatSessionStore.DEFAULT_ACCOUNT;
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
            if (!accountId.equals(ChatHandlerSupport.accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
                return;
            }
            boolean stopped = chatAgent.stop(sessionId);
            ctx.sendJson(200, Map.of("stopped", stopped, "sessionId", sessionId,
                "status", ChatHandlerSupport.statusMap(chatAgent.status(sessionId))));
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
                ? s : ChatSessionStore.DEFAULT_ACCOUNT;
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
            if (!accountId.equals(ChatHandlerSupport.accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
                return;
            }
            var result = chatAgent.enqueue(userId, message, sessionId,
                ChatHandlerSupport.bodyList(body, "attachmentIds"), accountId);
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
            String accountId = ChatHandlerSupport.accountId(ctx);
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
            if (!accountId.equals(ChatHandlerSupport.accountOf(chatAgent, sessionId))) {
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
            String accountId = ChatHandlerSupport.accountId(ctx);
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
            if (!accountId.equals(ChatHandlerSupport.accountOf(chatAgent, sessionId))) {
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
                ? s : ChatSessionStore.DEFAULT_ACCOUNT;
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
            if (!accountId.equals(ChatHandlerSupport.accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
                return;
            }
            var result = chatAgent.steer(sessionId, message);
            if (result.steered()) {
                ctx.sendJson(200, Map.of("steered", true, "sessionId", sessionId,
                    "queuedSteers", result.queuedSteers(),
                    "status", ChatHandlerSupport.statusMap(chatAgent.status(sessionId))));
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
}
