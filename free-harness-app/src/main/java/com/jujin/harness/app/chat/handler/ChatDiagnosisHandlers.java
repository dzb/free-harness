package com.jujin.harness.app.chat.handler;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/** 深度诊断补写路由（B4 拆分）。 */
public final class ChatDiagnosisHandlers {

    private ChatDiagnosisHandlers() {}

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
            if (!ChatHandlerSupport.requireSessionAccess(ctx, chatAgent, sessionId, userId,
                accountId)) return;
            String normalized = TickerNormalizer.normalize(code, Market.CN);
            if (normalized.isBlank()) {
                ctx.sendJson(400, Map.of("error", "无法识别的股票代码"));
                return;
            }
            boolean recorded = chatAgent.recordDeepDiagnosis(sessionId, normalized);
            ctx.sendJson(200, Map.of("recorded", recorded, "code", normalized));
        }
    }
}
