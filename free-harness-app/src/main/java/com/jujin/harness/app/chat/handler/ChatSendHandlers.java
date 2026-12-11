package com.jujin.harness.app.chat.handler;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.event.ChatBlockEmitter;
import com.jujin.harness.app.chat.event.ChatEventSink;
import com.jujin.harness.app.chat.event.ChatEvents;
import com.jujin.harness.app.chat.event.SseChatEventSink;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.harness.diagnosis.LlmErrors;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.market.DataUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import java.util.Map;

/** 发送/流式对话路由（B4 拆分）。 */
public final class ChatSendHandlers {

    private ChatSendHandlers() {}

    /** POST /api/chat - 发送消息 */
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
                userId, message, null, sessionId,
                ChatHandlerSupport.bodyList(body, "attachmentIds"), accountId);

            if (response instanceof ChatAgent.ChatResponse.BusyResponse) {
                ctx.sendJson(409, ChatResponseJson.serializeResponse(response));
                return;
            }
            ctx.sendJson(200, ChatResponseJson.serializeResponse(response));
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
                ChatHandlerSupport.queryList(ctx, "attachmentIds"));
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
                ChatHandlerSupport.bodyList(body, "attachmentIds"));
        }
    }

    /** GET/POST 共用的 SSE 执行体（调用方已完成参数校验）。 */
    private static void streamChat(HttpExchange ctx, ChatAgent chatAgent, String userId,
                                   String message, String sessionId, String accountId,
                                   List<String> attachmentIds) throws Exception {
        try (SseEmitter emitter = ctx.sse()) {
            var heartbeat = HandlerSupport.startHeartbeat(emitter, HandlerSupport.HEARTBEAT_SECONDS);
            String runId = ChatSse.newRunId();
            String resolvedSession = sessionId.isBlank()
                ? chatAgent.currentSession(userId, accountId) : sessionId;
            final String eventSessionId = resolvedSession == null ? "" : resolvedSession;
            ChatEventSink sink = new SseChatEventSink(emitter);
            try {
                sink.emit(ChatEvents.start(eventSessionId, runId));
                ChatAgent.ChatResponse response = chatAgent.chat(userId, message,
                    new ChatBlockEmitter(sink, eventSessionId, runId),
                    sessionId, attachmentIds, accountId);

                if (response instanceof ChatAgent.ChatResponse.BusyResponse busy) {
                    sink.emit(ChatEvents.error(eventSessionId, runId, busy.text(), "busy"));
                    return;
                }
                sink.emit(ChatEvents.result(eventSessionId, runId,
                    ChatResponseJson.serializeResponse(response)));
            } catch (Exception e) {
                try {
                    sink.emit(ChatEvents.error(eventSessionId, runId, DataUtils.errorMessage(e),
                        LlmErrors.code(LlmErrors.classify(e))));
                } catch (Exception ignored) { }
            } finally {
                try {
                    sink.emit(ChatEvents.done(eventSessionId, runId));
                } catch (Exception ignored) { }
                heartbeat.shutdown();
            }
        }
    }
}
