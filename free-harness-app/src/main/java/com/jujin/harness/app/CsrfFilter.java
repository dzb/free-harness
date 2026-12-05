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
 *   <li>所有 {@code /api/} 请求（含 GET——部分 GET 会执行 agent/诊断；HEAD/OPTIONS 放行）</li>
 *   <li>带 {@code Origin}：必须与 {@code Host} 同源；本机 loopback 允许端口不同（Vite 代理）</li>
 *   <li>无 Origin 但带 {@code Referer}：同样校验；两者都没有 = curl/TUI/脚本，放行</li>
 *   <li>{@code Origin: null}（沙箱 iframe）→ 拒绝</li>
 * </ul>
 *
 * <p>非浏览器客户端不能伪造 Origin 的威胁模型不在本过滤器范围（它们本来就能直连）。
 */
public final class CsrfFilter implements HttpFilter {

    /** HEAD/OPTIONS 无副作用；GET 也保护——部分 GET 会执行 agent/诊断。 */
    private static final Set<String> SAFE_METHODS = Set.of("HEAD", "OPTIONS");

    @Override
    public void doFilter(HttpExchange ctx, RouteHandler next) throws Exception {
        String method = ctx.method() != null ? ctx.method().toUpperCase(Locale.ROOT) : "GET";
        String path = normalizedPath(ctx.path());
        if (SAFE_METHODS.contains(method) || !isApiPath(ctx, path)) {
            next.handle(ctx);
            return;
        }
        String host = ctx.header("Host", String.class).orElse(null);
        String origin = ctx.header("Origin", String.class).orElse(null);
        String referer = ctx.header("Referer", String.class).orElse(null);
        String fetchSite = ctx.header("Sec-Fetch-Site", String.class).orElse(null);

        // 现代浏览器即使 <img referrerpolicy=no-referrer> 也会带 Sec-Fetch-Site。
        // 这是对 Origin/Referer 缺失场景的兜底；无浏览器头的 curl/TUI 放行。
        if (fetchSite != null && "cross-site".equalsIgnoreCase(fetchSite.strip())) {
            reject(ctx);
            return;
        }
        // Sec-Fetch-Site: same-origin 已足够；其余按 Origin/Referer 与 Host 比对。
        boolean allowed = fetchSite != null && "same-origin".equalsIgnoreCase(fetchSite.strip());
        if (!allowed) {
            allowed = origin != null
                ? sameOrigin(origin, host)
                : (referer == null || sameOrigin(referer, host));
        }
        if (!allowed) {
            reject(ctx);
            return;
        }
        next.handle(ctx);
    }

    private static void reject(HttpExchange ctx) throws Exception {
        ctx.sendJson(403, Map.of(
            "error", "跨站请求被拒绝（Origin/Referer/Sec-Fetch-Site 与 Host 不同源）",
            "condition", "csrf_origin_mismatch"));
    }

    /**
     * 原始请求路径按段解码后再判断 API 前缀。
     * Freeway 的路由匹配会先 decodeSegment；只看原始 {@code startsWith("/api/")}
     * 会被 {@code /%61pi/...} 绕过。
     */
    static String normalizedPath(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String path = raw.startsWith("/") ? raw : "/" + raw;
        int slash = path.indexOf('/', 1);
        String first = slash < 0 ? path.substring(1) : path.substring(1, slash);
        String decoded = decodeSegment(first);
        if (decoded == null) return path;
        return "/" + decoded + (slash < 0 ? "" : path.substring(slash));
    }

    /** 解码单个路径段；不把 '+' 当空格（路径不等于 query）。 */
    static String decodeSegment(String segment) {
        if (segment == null) return null;
        try {
            return java.net.URI.create("http://localhost/" + segment).getPath().substring(1);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean isApiPath(HttpExchange ctx, String normalizedPath) {
        if (normalizedPath.startsWith("/api/")) return true;
        // 分发前的 preview 已把命中的路由模板放进 exchange；编码路径也能命中。
        String route = ctx.routePattern();
        return route != null && route.startsWith("/api/");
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

        HostPort host = parseHost(hostHeader, scheme);
        if (host == null) return false;
        if (!originHost.equalsIgnoreCase(host.name())) return false;
        if (originPort == host.port()) return true;
        return isLoopback(originHost) && isLoopback(host.name());
    }

    record HostPort(String name, int port) {}

    /** Host 头解析：支持 {@code host:port} 与 {@code [::1]:port}。 */
    static HostPort parseHost(String hostHeader, String scheme) {
        String host = hostHeader.strip();
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            if (end < 0) return null;
            String name = host.substring(0, end + 1);
            int port = defaultPort(scheme);
            if (end + 1 < host.length()) {
                if (host.charAt(end + 1) != ':') return null;
                try {
                    port = Integer.parseInt(host.substring(end + 2));
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            return new HostPort(name, port);
        }
        int colon = host.lastIndexOf(':');
        if (colon > 0 && host.indexOf(':') == colon) {
            try {
                return new HostPort(host.substring(0, colon),
                    Integer.parseInt(host.substring(colon + 1)));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return new HostPort(host, defaultPort(scheme));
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
