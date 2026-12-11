package com.jujin.harness.app.chat.handler;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/** 历史/检索路由（B4 拆分）。 */
public final class ChatHistoryHandlers {

    private ChatHistoryHandlers() {}

    /** GET /api/chat/search?q=&userId=&accountId=&limit= — 当前用户跨会话消息搜索。 */
    public static final class SearchMessages implements RouteHandler {
        private final ChatSessionStore sessions;
        public SearchMessages(@Inject ChatSessionStore sessions) { this.sessions = sessions; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            String accountId = ChatHandlerSupport.accountId(ctx);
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

    /** GET /api/chat/history - 获取对话历史 */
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
            String accountId = ChatHandlerSupport.accountId(ctx);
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
                if (!accountId.equals(ChatHandlerSupport.accountOf(chatAgent, sessionId))) {
                    ctx.sendJson(404, Map.of("error", "会话不属于当前账户")); return;
                }
                var messages = chatAgent.messages(sessionId).stream()
                    .map(ChatHandlerSupport::messageJson)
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
}
