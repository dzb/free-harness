package com.jujin.harness.app;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.harness.app.ops.AdminAuth;

/**
 * 全局 /api/** 传输鉴权（单用户本地模型）：
 * loopback 来源 = 本机 OS 用户边界信任；非 loopback 必须配置 HARNESS_ADMIN_TOKEN 并携带
 * Authorization: Bearer，否则全部 /api/** 返回 401。非 /api 路径（/healthz、静态前端）不受阻。
 */
public final class ApiAuthFilter implements HttpFilter {

    private final AdminAuth auth;

    public ApiAuthFilter(AdminAuth auth) { this.auth = auth; }

    @Override
    public void doFilter(HttpExchange ctx, RouteHandler next) throws Exception {
        if (auth == null || !isApiPath(ctx.path())) {
            next.handle(ctx);
            return;
        }
        if (!auth.requireApi(ctx)) return;
        next.handle(ctx);
    }

    /** 规范化路径（解码 %xx、反斜杠折叠、消解 . / ..）后判断是否落在 /api 下；畸形路径保守认作 /api。 */
    public static boolean isApiPath(String raw) {
        if (raw == null) return false;
        String decoded;
        try {
            decoded = java.net.URI.create("http://localhost"
                + (raw.startsWith("/") ? raw : "/" + raw)).getPath();
            if (decoded == null) return true;
        } catch (RuntimeException e) {
            return true; // 无法安全判定 → 保守按 /api 处理
        }
        decoded = decoded.replace('\\', '/');
        var stack = new java.util.ArrayDeque<String>();
        for (String part : decoded.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                if (!stack.isEmpty()) stack.removeLast();
            } else {
                stack.addLast(part);
            }
        }
        String norm = "/" + String.join("/", stack);
        return norm.equals("/api") || norm.startsWith("/api/");
    }
}
