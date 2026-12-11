package com.jujin.harness.app.goal.handler;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.app.goal.Goal;
import com.jujin.harness.app.goal.GoalStatus;
import com.jujin.harness.app.goal.GoalStore;
import com.jujin.harness.app.web.HandlerSupport;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话目标 HTTP 面 — 用户/前端直接建、改、查、清目标，不经过 LLM。
 *
 * <p>目标归属于会话；所有端点先过 session 归属与账户校验，再读写 GoalStore。
 * 模型侧的同名动作走 {@code GoalAbility} 工具，不经过本 handler。
 */
public final class GoalHandlers {

    private GoalHandlers() {}

    /** GET /api/goals?sessionId=&userId=&accountId= — 当前会话目标。 */
    public static final class GetGoal implements RouteHandler {
        private final ChatAgent chatAgent;
        private final GoalStore goals;
        public GetGoal(@Inject ChatAgent chatAgent, @Inject GoalStore goals) {
            this.chatAgent = chatAgent;
            this.goals = goals;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var ref = resolve(ctx, chatAgent, ctx.queryParam("sessionId").orElse(""),
                ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID),
                ctx.queryParam("accountId").orElse(ChatSessionStore.DEFAULT_ACCOUNT));
            if (ref == null) return;
            Goal goal = goals.get(ref.sessionId);
            var m = new LinkedHashMap<String, Object>();
            m.put("sessionId", ref.sessionId);
            m.put("goal", goal == null ? null : goal.toMap());
            m.put("auto", goals.getAuto(ref.sessionId).toMap());
            ctx.sendJson(200, m);
        }
    }

    /** POST /api/goals — 新建目标（单会话单槽；已有目标需先 DELETE）。 */
    public static final class CreateGoal implements RouteHandler {
        private final ChatAgent chatAgent;
        private final GoalStore goals;
        public CreateGoal(@Inject ChatAgent chatAgent, @Inject GoalStore goals) {
            this.chatAgent = chatAgent;
            this.goals = goals;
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
            String objective = body.get("objective") instanceof String s ? s : "";
            String criteria = body.get("successCriteria") instanceof String s ? s : "";
            var r = goals.create(ref.sessionId, objective, criteria);
            if (!r.ok()) {
                int code = r.error().contains("已存在") ? 409 : 400;
                ctx.sendJson(code, Map.of("error", r.error()));
                return;
            }
            ctx.sendJson(201, Map.of("sessionId", ref.sessionId, "goal", r.goal().toMap()));
        }
    }

    /** POST /api/goals/update — 修改状态/进度/下一步/结果（用户侧）。 */
    public static final class UpdateGoal implements RouteHandler {
        private final ChatAgent chatAgent;
        private final GoalStore goals;
        public UpdateGoal(@Inject ChatAgent chatAgent, @Inject GoalStore goals) {
            this.chatAgent = chatAgent;
            this.goals = goals;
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

            String statusRaw = body.get("status") instanceof String s ? s : null;
            GoalStatus status = null;
            if (statusRaw != null && !statusRaw.isBlank()) {
                status = GoalStatus.parse(statusRaw);
                if (status == null) {
                    ctx.sendJson(400, Map.of("error", "未知目标状态：" + statusRaw
                        + "（可用 pursuing/paused/blocked/achieved/abandoned）"));
                    return;
                }
            }
            var patch = new GoalStore.Patch(status,
                body.get("progress") instanceof String s ? s : null,
                body.get("nextStep") instanceof String s ? s : null,
                body.get("lastResult") instanceof String s ? s : null,
                body.get("reason") instanceof String s ? s : null);
            if (patch.empty()) {
                ctx.sendJson(400, Map.of("error", "没有要更新的字段"));
                return;
            }
            var r = goals.update(ref.sessionId, patch);
            if (!r.ok()) {
                int code = r.error().contains("没有目标") ? 404 : 409;
                ctx.sendJson(code, Map.of("error", r.error()));
                return;
            }
            ctx.sendJson(200, Map.of("sessionId", ref.sessionId, "goal", r.goal().toMap()));
        }
    }

    /** DELETE /api/goals?sessionId= — 清除目标（任意状态）。 */
    public static final class ClearGoal implements RouteHandler {
        private final ChatAgent chatAgent;
        private final GoalStore goals;
        public ClearGoal(@Inject ChatAgent chatAgent, @Inject GoalStore goals) {
            this.chatAgent = chatAgent;
            this.goals = goals;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var ref = resolve(ctx, chatAgent, ctx.queryParam("sessionId").orElse(""),
                ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID),
                ctx.queryParam("accountId").orElse(ChatSessionStore.DEFAULT_ACCOUNT));
            if (ref == null) return;
            boolean cleared = goals.clear(ref.sessionId);
            ctx.sendJson(200, Map.of("sessionId", ref.sessionId, "cleared", cleared));
        }
    }

    private record SessionRef(String sessionId, String userId) {}

    /**
     * 解析并校验会话归属；失败时已写响应并返回 null。
     * sessionId 为空时回落到当前会话。
     */
    private static SessionRef resolve(HttpExchange ctx, ChatAgent chatAgent,
                                      String sessionId, String userId, String accountId)
            throws Exception {
        if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return null;
        if (!HandlerSupport.requireSafeId(ctx, accountId, "accountId")) return null;
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = chatAgent.currentSession(userId, accountId);
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(400, Map.of("error", "sessionId is required"));
                return null;
            }
        }
        if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return null;
        String owner = chatAgent.sessionOwner(sessionId);
        if (owner != null && !owner.equals(userId)) {
            ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户: " + sessionId));
            return null;
        }
        if (!accountId.equals(chatAgent.sessionAccount(sessionId))) {
            ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
            return null;
        }
        return new SessionRef(sessionId, userId);
    }
}
