package com.jujin.harness.app;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.harness.app.ops.AdminAuth;

/**
 * 对话/审批端点传输鉴权 — 非 loopback 必须有 admin token。
 *
 * <p>chat 会话可以驱动工具执行；审批端点还可以切换会话的审批模式。仅给
 * `hitl/respond` 加鉴权不够：攻击者仍可用 queue/steer/chat 驱动一个 auto 会话。
 * 因此整组 `/api/chat/**` 统一走 {@link AdminAuth#requireStrict}：
 * loopback 直接放行；非 loopback 必须配置 HARNESS_ADMIN_TOKEN 并带 Bearer。
 *
 * <p>直接暴露到局域网的 Web/TUI 不会自动携带 Bearer；这类部署应使用带鉴权的
 * loopback 反向代理（反代后 remoteAddress 为本机），或使用带 Authorization 的 API 客户端。
 */
public final class ChatAuthFilter implements HttpFilter {

    private final AdminAuth auth;

    public ChatAuthFilter(AdminAuth auth) { this.auth = auth; }

    @Override
    public void doFilter(HttpExchange ctx, RouteHandler next) throws Exception {
        if (auth == null || !isChatPath(ctx.path())) {
            next.handle(ctx);
            return;
        }
        if (!auth.requireStrict(ctx)) return;
        next.handle(ctx);
    }

    static boolean isChatPath(String raw) {
        if (raw == null) return false;
        String path;
        try {
            // 解码整条路径（不只首段）：/api/%63hat/stream 也必须覆盖。
            path = java.net.URI.create("http://localhost"
                + (raw.startsWith("/") ? raw : "/" + raw)).getPath();
        } catch (RuntimeException e) {
            path = raw;
        }
        // /api/programmatic 不得误命中：只认 /api/program 与 /api/program/ 前缀。
        return path.equals("/api/chat") || path.startsWith("/api/chat/")
            || path.equals("/api/program") || path.startsWith("/api/program/");
    }
}
