package com.jujin.harness.app.chat.program.handler;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.app.chat.program.ProgramInboxStore;
import com.jujin.harness.app.web.HandlerSupport;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 程序通知 HTTP 面：列表 / 标记已读 / 清除。
 *
 * <p>归属校验复用 ChatAgent 的会话 owner/account；所有响应都带 sessionId。
 */
public final class ProgramNoticeHandlers {

    private ProgramNoticeHandlers() {}

    /** GET /api/program/notices?sessionId=&userId=&accountId=&unreadOnly= */
    public static final class ListNotices implements RouteHandler {
        private final ChatAgent chatAgent;
        private final ProgramInboxStore inbox;
        public ListNotices(@Inject ChatAgent chatAgent, @Inject ProgramInboxStore inbox) {
            this.chatAgent = chatAgent;
            this.inbox = inbox;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var ref = resolve(ctx, chatAgent, ctx.queryParam("sessionId").orElse(""),
                ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID),
                ctx.queryParam("accountId").orElse(ChatSessionStore.DEFAULT_ACCOUNT));
            if (ref == null) return;
            boolean unreadOnly = "true".equalsIgnoreCase(
                ctx.queryParam("unreadOnly").orElse("false"));
            List<?> notices = inbox.list(ref.sessionId, unreadOnly).stream()
                .map(n -> n.toMap()).toList();
            var m = new LinkedHashMap<String, Object>();
            m.put("sessionId", ref.sessionId);
            m.put("unread", inbox.unread(ref.sessionId));
            m.put("notices", notices);
            ctx.sendJson(200, m);
        }
    }

    /** POST /api/program/notices/read — body {noticeId} 空/缺省 = 全部已读。 */
    public static final class MarkRead implements RouteHandler {
        private final ChatAgent chatAgent;
        private final ProgramInboxStore inbox;
        public MarkRead(@Inject ChatAgent chatAgent, @Inject ProgramInboxStore inbox) {
            this.chatAgent = chatAgent;
            this.inbox = inbox;
        }
        @Override @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            var ref = resolve(ctx, chatAgent,
                body.get("sessionId") instanceof String s ? s : "",
                body.get("userId") instanceof String s && !s.isBlank()
                    ? s : ChatAgent.DEFAULT_USER_ID,
                body.get("accountId") instanceof String s && !s.isBlank()
                    ? s : ChatSessionStore.DEFAULT_ACCOUNT);
            if (ref == null) return;
            Object noticeIdRaw = body.get("noticeId");
            if (noticeIdRaw != null && !(noticeIdRaw instanceof String)) {
                ctx.sendJson(400, Map.of("error", "noticeId 必须是字符串"));
                return;
            }
            String noticeId = noticeIdRaw instanceof String s ? s.strip() : "";
            int updated;
            if (noticeId.isEmpty()) {
                updated = inbox.markAllRead(ref.sessionId);
            } else {
                updated = inbox.markRead(ref.sessionId, noticeId) ? 1 : 0;
            }
            ctx.sendJson(200, Map.of("sessionId", ref.sessionId, "updated", updated));
        }
    }

    /** DELETE /api/program/notices?sessionId=&userId=&accountId= — 清空收件箱。 */
    public static final class Clear implements RouteHandler {
        private final ChatAgent chatAgent;
        private final ProgramInboxStore inbox;
        public Clear(@Inject ChatAgent chatAgent, @Inject ProgramInboxStore inbox) {
            this.chatAgent = chatAgent;
            this.inbox = inbox;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var ref = resolve(ctx, chatAgent, ctx.queryParam("sessionId").orElse(""),
                ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID),
                ctx.queryParam("accountId").orElse(ChatSessionStore.DEFAULT_ACCOUNT));
            if (ref == null) return;
            int cleared = inbox.clearCount(ref.sessionId);
            ctx.sendJson(200, Map.of("sessionId", ref.sessionId, "cleared", cleared));
        }
    }

    private record SessionRef(String sessionId) {}

    /** 解析并校验会话归属；失败时已写响应并返回 null。sessionId 空 → 当前会话。 */
    static SessionRef resolve(HttpExchange ctx, ChatAgent chatAgent, String sessionId,
                              String userId, String accountId) throws Exception {
        if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return null;
        if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return null;
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = chatAgent.currentSession(userId, accountId);
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(400, Map.of("error", "sessionId is required"));
                return null;
            }
        }
        if (!sessionId.matches("[A-Za-z0-9._-]{1,64}")) {
            ctx.sendJson(400, Map.of("error", "非法 sessionId: " + sessionId));
            return null;
        }
        String owner = chatAgent.sessionOwner(sessionId);
        if (owner != null && !owner.equals(userId)) {
            ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
            return null;
        }
        if (!accountId.equals(chatAgent.sessionAccount(sessionId))) {
            ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
            return null;
        }
        return new SessionRef(sessionId);
    }
}
