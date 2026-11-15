package com.jujin.harness.analysis.handler;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.market.DataUtils;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Handler 通用样板 — 12 个 handler 文件 × 21 处逐字重复的三种模式收口
 * （审计 2026-11-15 重复清理）。
 *
 * <p>三件事：
 * <ul>
 *   <li>{@link #requireLlm} — LLM 未配置时统一 503 + 帮助文案（21 处逐字）</li>
 *   <li>{@link #requireSafeId} — userId/sessionId 白名单校验（ChatHandlers 内 9 处）</li>
 *   <li>{@link #startHeartbeat} — SSE 15s 保活（诊断流与对话流两份逐字）</li>
 * </ul>
 *
 * <p>不收敛的部分（有意保留）：各 handler 的 400 文案确实不同，属业务分支；
 * 分页/序列化样板不存在（已在 DataUtils 与 Serialization 中）。
 */
public final class Handlers {

    private Handlers() {}

    private static final String ID_PATTERN_MSG = "must match [A-Za-z0-9._-]{1,64}";

    /**
     * LLM 未就绪 → 503 + 帮助文案并返回 false（调用方 {@code if (!ok) return;}）。
     * 已就绪返回 true。
     */
    public static boolean requireLlm(HttpExchange ctx, LlmReadiness llm) throws Exception {
        if (llm != null && llm.ready()) return true;
        ctx.sendJson(503, LlmReadiness.HELP);
        return false;
    }

    /**
     * 安全标识校验（userId / sessionId 参与文件名拼接，必须过白名单）。
     * 非法 → 400 + {@code error: "<label> must match ..."} 并返回 false。
     */
    public static boolean requireSafeId(HttpExchange ctx, String value, String label)
            throws Exception {
        if (value != null && DataUtils.isSafeId(value)) return true;
        ctx.sendJson(400, Map.of("error", label + " " + ID_PATTERN_MSG));
        return false;
    }

    /** 两个标识一起校验（session 端点常见组合）；任一非法即写 400 并返回 false。 */
    public static boolean requireSafeIds(HttpExchange ctx, String sessionId, String userId)
            throws Exception {
        return requireSafeId(ctx, userId, "userId") && requireSafeId(ctx, sessionId, "sessionId");
    }

    /**
     * SSE 保活 — 每 {@code seconds} 秒发一行注释（浏览器不超时）。
     * 发送失败即自停。调用方负责在 finally 中 {@code shutdown()}。
     */
    public static ScheduledExecutorService startHeartbeat(SseEmitter emitter, int seconds) {
        var exec = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "sse-heartbeat");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleAtFixedRate(() -> {
            synchronized (emitter) {
                try {
                    emitter.send(": heartbeat\n\n");
                } catch (Exception e) {
                    exec.shutdown();
                }
            }
        }, seconds, seconds, TimeUnit.SECONDS);
        return exec;
    }

    /** SSE 心跳默认间隔（诊断/对话流共用）。 */
    public static final int HEARTBEAT_SECONDS = 15;

    /** 500 统一响应（catch 块样板；走 DataUtils.errorMessage 防 null message NPE）。 */
    public static void internalError(HttpExchange ctx, Exception e) throws Exception {
        ctx.sendJson(500, Map.of("error", DataUtils.errorMessage(e)));
    }
}
