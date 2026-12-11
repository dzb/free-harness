package com.jujin.harness.app.chat.handler;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/** 会话生命周期路由（B4 拆分）。 */
public final class ChatSessionHandlers {

    private ChatSessionHandlers() {}

    /** POST /api/chat/session/new?userId= — 新建会话并切为当前（多会话切换器）。 */
    public static final class NewSession implements RouteHandler {
        private final ChatAgent chatAgent;
        public NewSession(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            String accountId = ChatHandlerSupport.accountId(ctx);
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
            String accountId = ChatHandlerSupport.accountId(ctx);
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            String switched = chatAgent.useSession(userId, accountId, sessionId);
            if (switched == null) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            var messages = chatAgent.messages(sessionId).stream()
                .map(ChatHandlerSupport::messageJson)
                .toList();
            ctx.sendJson(200, Map.of("userId", userId, "sessionId", switched, "messages", messages));
        }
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
            String accountId = ChatHandlerSupport.accountId(ctx);
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            if (!accountId.equals(ChatHandlerSupport.accountOf(chatAgent, sessionId))) {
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
            String accountId = ChatHandlerSupport.accountId(ctx);
            if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return;
            // 归属校验（与 clear/status 同口径）：允许编辑非当前会话，但不能跨用户/账户。
            String owner = chatAgent.sessionOwner(sessionId);
            if (owner != null && !owner.equals(userId)) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
                return;
            }
            if (!accountId.equals(ChatHandlerSupport.accountOf(chatAgent, sessionId))) {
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
                    "status", ChatHandlerSupport.statusMap(busy.status)));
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
            String accountId = ChatHandlerSupport.accountId(ctx);
            if (!ChatHandlerSupport.requireSessionAccess(ctx, chatAgent, sessionId, userId,
                accountId)) return;
            ChatAgent.Regenerated regenerated;
            try {
                regenerated = chatAgent.truncateForRegenerate(sessionId);
            } catch (ChatAgent.SessionBusyException busy) {
                ctx.sendJson(409, Map.of(
                    "error", busy.getMessage(),
                    "status", ChatHandlerSupport.statusMap(busy.status)));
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

    /** DELETE /api/chat/session - 清空会话 */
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
            String accountId = ChatHandlerSupport.accountId(ctx);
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
            if (!accountId.equals(ChatHandlerSupport.accountOf(chatAgent, sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户")); return;
            }
            try {
                chatAgent.clearSession(sessionId);
            } catch (ChatAgent.SessionBusyException busy) {
                ctx.sendJson(409, Map.of(
                    "error", busy.getMessage(),
                    "status", ChatHandlerSupport.statusMap(busy.status)));
                return;
            }
            ctx.sendJson(200, Map.of("success", true, "cleared", sessionId));
        }
    }
}
