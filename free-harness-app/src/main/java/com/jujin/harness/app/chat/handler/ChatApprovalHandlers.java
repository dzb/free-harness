package com.jujin.harness.app.chat.handler;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.app.chat.event.ChatBlockEmitter;
import com.jujin.harness.app.chat.event.ChatEventSink;
import com.jujin.harness.app.chat.event.SseChatEventSink;
import com.jujin.harness.app.ops.AdminAuth;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/** HITL 审批 / 审批模式路由（B4 拆分）。 */
public final class ChatApprovalHandlers {

    private ChatApprovalHandlers() {}

    /** POST /api/chat/hitl/respond — 审批决定（approve/reject/skip，可带备注/记住/参数修正）。 */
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
            if (!ChatHandlerSupport.requireSessionAccess(ctx, chatAgent, sessionId, userId,
                accountId)) return;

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
                ctx.sendJson(409, ChatResponseJson.serializeResponse(response));
                return;
            }
            ctx.sendJson(200, ChatResponseJson.serializeResponse(response));
        }

        /** 最后一张卡决策后流式续跑；未齐备的批次只返回剩余卡。 */
        private void streamRespond(HttpExchange ctx, String toolCallId,
                                   com.jujin.harness.agent.approval.ApprovalDecision d,
                                   String sessionId) throws Exception {
            String runId = ChatSse.newRunId();
            try (SseEmitter emitter = ctx.sse()) {
                var heartbeat = HandlerSupport.startHeartbeat(emitter, HandlerSupport.HEARTBEAT_SECONDS);
                ChatEventSink sink = new SseChatEventSink(emitter);
                try {
                    ChatSse.startSse(sink, sessionId, runId);
                    ChatAgent.ChatResponse response = chatAgent.resume(
                        toolCallId, d, sessionId,
                        new ChatBlockEmitter(sink, sessionId, runId));
                    if (response == null) {
                        ChatSse.sendError(sink, sessionId, runId, new IllegalStateException(
                            "挂起单不存在、已过期或不属于当前会话: " + toolCallId));
                    } else if (response instanceof ChatAgent.ChatResponse.BusyResponse busy) {
                        ChatSse.sendBusy(sink, sessionId, runId, busy.text());
                    } else {
                        ChatSse.sendResult(sink, sessionId, runId, response);
                    }
                } catch (Exception e) {
                    ChatSse.sendError(sink, sessionId, runId, e);
                } finally {
                    ChatSse.sendDone(sink, sessionId, runId);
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
            String accountId = ChatHandlerSupport.accountId(ctx);
            if (!ChatHandlerSupport.requireSessionAccess(ctx, chatAgent, sessionId, userId,
                accountId)) return;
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
            String accountId = ChatHandlerSupport.accountId(ctx);
            if (!ChatHandlerSupport.requireSessionAccess(ctx, chatAgent, sessionId, userId,
                accountId)) return;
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
            if (!ChatHandlerSupport.requireSessionAccess(ctx, chatAgent, sessionId, userId,
                accountId)) return;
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
}
