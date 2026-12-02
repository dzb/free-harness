package com.jujin.harness.app;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.RouteHandler;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * CSRF/同源守卫 — 浏览器跨站写请求一律 403（P1）。
 *
 * <p>背景：服务默认只绑 loopback、无身份认证；恶意网页可对 {@code 127.0.0.1:port}
 * 发 `text/plain` POST（简单请求，不触发 CORS 预检），改写 LLM baseUrl、触发全市场任务
 * 或写账户。CORS 只阻止"读响应"，不阻止"写副作用"。
 *
 * <p>规则：
 * <ul>
 *   <li>只拦写方法（POST/PUT/PATCH/DELETE）且路径 {@code /api/} 前缀</li>
 *   <li>带 {@code Origin}：必须与 {@code Host} 同源；本机 loopback 允许端口不同（Vite 代理）</li>
 *   <li>无 Origin 但带 {@code Referer}：同样校验；两者都没有 = curl/TUI/脚本，放行</li>
 *   <li>{@code Origin: null}（沙箱 iframe）→ 拒绝</li>
 * </ul>
 *
 * <p>非浏览器客户端不能伪造 Origin 的威胁模型不在本过滤器范围（它们本来就能直连）。
 */
public final class CsrfFilter implements HttpFilter {

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    @Override
    public void doFilter(HttpExchange ctx, RouteHandler next) throws Exception {
        String method = ctx.method() != null ? ctx.method().toUpperCase(Locale.ROOT) : "GET";
        String path = ctx.path() != null ? ctx.path() : "";
        if (SAFE_METHODS.contains(method) || !path.startsWith("/api/")) {
            next.handle(ctx);
            return;
        }
        String host = ctx.header("Host", String.class).orElse(null);
        String origin = ctx.header("Origin", String.class).orElse(null);
        String referer = ctx.header("Referer", String.class).orElse(null);

        boolean allowed = origin != null
            ? sameOrigin(origin, host)
            : (referer == null || sameOrigin(referer, host));
        if (!allowed) {
            ctx.sendJson(403, Map.of(
                "error", "跨站写请求被拒绝（Origin/Referer 与 Host 不同源）",
                "condition", "csrf_origin_mismatch"));
            return;
        }
        next.handle(ctx);
    }

    /** Origin/Referer URL 是否与 Host 同源；loopback 允许端口不同（开发代理）。 */
    static boolean sameOrigin(String originOrReferer, String hostHeader) {
        if (originOrReferer == null || hostHeader == null || hostHeader.isBlank()) return false;
        String raw = originOrReferer.strip();
        if (raw.equalsIgnoreCase("null")) return false;
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (RuntimeException e) {
            return false;
        }
        String originHost = uri.getHost();
        if (originHost == null || originHost.isBlank()) return false;
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "http";
        int originPort = uri.getPort() > 0 ? uri.getPort() : defaultPort(scheme);

        String host = hostHeader.strip();
        String hostName = host;
        int hostPort = defaultPort(scheme);
        int colon = host.lastIndexOf(':');
        if (colon > 0 && host.indexOf(':') == colon) {   // 非 IPv6 字面量
            hostName = host.substring(0, colon);
            try {
                hostPort = Integer.parseInt(host.substring(colon + 1));
            } catch (NumberFormatException e) {
                return false;
            }
        }
        if (!originHost.equalsIgnoreCase(hostName)) return false;
        if (originPort == hostPort) return true;
        return isLoopback(originHost) && isLoopback(hostName);
    }

    private static int defaultPort(String scheme) {
        return "https".equals(scheme) ? 443 : 80;
    }

    private static boolean isLoopback(String host) {
        return "localhost".equalsIgnoreCase(host)
            || "127.0.0.1".equals(host)
            || "::1".equals(host)
            || "[::1]".equals(host);
    }
}
