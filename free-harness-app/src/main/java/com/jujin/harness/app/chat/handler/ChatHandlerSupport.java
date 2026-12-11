package com.jujin.harness.app.chat.handler;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatMessage;
import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.freeway.http.HttpExchange;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** chat 路由组共用的 HTTP/JSON 支撑（B4 拆分；行为与原 ChatHandlers 私有方法一致）。 */
final class ChatHandlerSupport {

    private ChatHandlerSupport() {}

    static String accountId(HttpExchange ctx) {
        return ctx.queryParam("accountId").orElse(ChatSessionStore.DEFAULT_ACCOUNT);
    }

    static String accountOf(ChatAgent agent, String sessionId) {
        String account = agent.sessionAccount(sessionId);
        return account != null ? account : ChatSessionStore.DEFAULT_ACCOUNT;
    }

    /** 审批/模式端点共用归属校验：会话必须属于请求用户与账户（旧会话无 owner 时放行）。 */
    static boolean requireSessionAccess(HttpExchange ctx, ChatAgent agent,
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

    /** 逗号分隔的 query 参数 → List（attachmentIds=a,b）。 */
    static List<String> queryList(HttpExchange ctx, String key) {
        String v = ctx.queryParam(key).orElse("");
        if (v.isBlank()) return List.of();
        var out = new ArrayList<String>();
        for (String s : v.split(",")) if (!s.isBlank()) out.add(s.strip());
        return out;
    }

    @SuppressWarnings("unchecked")
    static List<String> bodyList(Map<String, Object> body, String key) {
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

    /** 会话消息 → 历史 API JSON（文本 + 可选结构化 blocks，刷新可恢复工具轨迹）。 */
    static Map<String, Object> messageJson(ChatMessage m) {
        var out = new LinkedHashMap<String, Object>();
        out.put("role", m.role().name().toLowerCase());
        out.put("content", m.content() != null ? m.content() : "");
        out.put("timestamp", m.timestamp() != null
            ? m.timestamp().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            : 0L);
        if (m.hasBlocks()) {
            out.put("blocks", ChatSessionStore.blocksToJson(m.blocks()));
        }
        return out;
    }

    /** 会话运行态 → JSON（status/stop/clear 共用）。 */
    static Map<String, Object> statusMap(ChatAgent.ChatSessionStatus s) {
        var m = new LinkedHashMap<String, Object>();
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
}
