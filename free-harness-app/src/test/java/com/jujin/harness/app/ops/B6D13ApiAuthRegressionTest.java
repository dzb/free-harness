package com.jujin.harness.app.ops;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.harness.app.ApiAuthFilter;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** D13 独立回归：ApiAuthFilter / AdminAuth 路径规范化、loopback 豁免、Bearer 与启动失败语义。 */
class B6D13ApiAuthRegressionTest {

    private record Captured(int status, Object body) {}

    private static HttpExchange exchange(String path, String remote, String auth,
                                         Captured[] out) {
        return (HttpExchange) Proxy.newProxyInstance(
            HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "path": return path;
                    case "remoteAddress": return remote;
                    case "header":
                        String name = String.valueOf(args[0]);
                        return "Authorization".equalsIgnoreCase(name) && auth != null
                            ? Optional.of(auth) : Optional.empty();
                    case "sendJson":
                        @SuppressWarnings("unchecked")
                        var body = args[1] instanceof Map<?, ?> m ? (Object) m : args[1];
                        out[0] = new Captured((Integer) args[0], body);
                        return proxy;
                    case "status": return out[0] != null ? out[0].status() : 0;
                    case "toString": return "fake-exchange";
                    case "hashCode": return 1;
                    case "equals": return proxy == args[0];
                    default:
                        Class<?> rt = method.getReturnType();
                        if (!rt.isPrimitive()) return null;
                        if (rt == boolean.class) return false;
                        if (rt == int.class) return 0;
                        if (rt == long.class) return 0L;
                        return null;
                }
            });
    }

    private static Captured invoke(ApiAuthFilter filter, String path, String remote,
                                   String auth, AtomicInteger nextCalls) throws Exception {
        var out = new Captured[1];
        filter.doFilter(exchange(path, remote, auth, out), ctx -> {
            nextCalls.incrementAndGet();
        });
        return out[0];
    }

    @Test
    void pathNormalizationCoversEncodingsTraversalCaseQueryAndMalformed() {
        for (String p : List.of(
                "/api", "/api/quote/600519", "/api/ADMIN/import",
                "//api//quote", "/./api/quote", "/x/../api/quote",
                "/api/./quote", "/api/quote/../admin",
                "/%61pi/quote", "/api/%71uote", "/api%2fquote", "/api%2Fquote",
                "/api%5cquote", "/api%5Cquote", "/healthz/../api/quote",
                "/api?x=1", "/api/quote?next=/healthz",
                "/%ZZbad", "/api%")) {
            assertTrue(ApiAuthFilter.isApiPath(p), "应识别为 /api 路径: " + p);
        }
        for (String p : List.of(
                "/healthz", "/healthz?x=/api", "/", "/api-other", "/apiary/x",
                "/api/../healthz", "/api/..%2fadmin", "/foo/../healthz",
                "/assets/app.js", "/API/quote")) {
            assertFalse(ApiAuthFilter.isApiPath(p), "不应误判为 /api 路径: " + p);
        }
        assertFalse(ApiAuthFilter.isApiPath(null));
    }

    @Test
    void filterAllowsHealthLoopbackAndValidBearerAndBlocksOtherApiPaths() throws Exception {
        var auth = new AdminAuth("s3cret");
        var filter = new ApiAuthFilter(auth);

        // /healthz 非 loopback 也放行
        var next = new AtomicInteger();
        var cap = invoke(filter, "/healthz", "192.168.1.30", null, next);
        assertEquals(1, next.get());
        assertNull(cap, "/healthz 不应写 401");

        // loopback 免 token（IPv4/IPv6）
        for (String loop : List.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1")) {
            next.set(0);
            cap = invoke(filter, "/api/quote/600519", loop, null, next);
            assertEquals(1, next.get(), "loopback 应免 token: " + loop);
            assertNull(cap);
        }
        // 非 /api 静态路径放行
        next.set(0);
        cap = invoke(filter, "/assets/index.js", "10.0.0.8", null, next);
        assertEquals(1, next.get());
        assertNull(cap);

        // 非 loopback 无/错/畸形 token → 401 且不调用 next
        for (String header : List.of("", "Bearer wrong", "Basic s3cret", "Bearer",
                "Bearer    ", "Bearer s3cret extra")) {
            next.set(0);
            cap = invoke(filter, "/api/quote/600519", "192.168.1.30", header, next);
            assertEquals(0, next.get(), "非法/缺失凭据不得放行: " + header);
            assertNotNull(cap);
            assertEquals(401, cap.status(), "header=" + header);
            assertTrue(String.valueOf(cap.body()).contains("admin token required"),
                String.valueOf(cap.body()));
        }

        // 正确 Bearer（大小写/多余空白兼容）放行
        for (String header : List.of("Bearer s3cret", "bearer s3cret",
                "  Bearer   s3cret  ")) {
            next.set(0);
            cap = invoke(filter, "/api/quote/600519", "192.168.1.30", header, next);
            assertEquals(1, next.get(), "正确 token 应放行: " + header);
            assertNull(cap);
        }

        // 编码/穿越/畸形路径不得绕过鉴权
        for (String path : List.of(
                "/%61pi/quote/600519", "/api%2fquote", "/api%2Fquote", "/api%5cquote",
                "//api//quote", "/./api/quote", "/healthz/../api/quote",
                "/api/quote/../admin", "/api?x=1", "/%ZZbad", "/api\\quote")) {
            next.set(0);
            cap = invoke(filter, path, "10.0.0.9", null, next);
            assertEquals(0, next.get(), "路径变体不得绕过 /api 鉴权: " + path);
            assertNotNull(cap, "应返回 401: " + path);
            assertEquals(401, cap.status());
        }
    }

    @Test
    void loopbackAndTokenMatrixPlusBindFailureCleanupSemantics() throws Exception {
        // loopback 判定
        for (String loop : List.of("127.0.0.1", "127.0.0.2", "::1",
                "0:0:0:0:0:0:0:1", "localhost", "LOCALHOST")) {
            assertTrue(AdminAuth.isLoopback(loop), "应判定 loopback: " + loop);
            assertTrue(AdminAuth.apiAllowed(null, loop, ""), "loopback 无 token 应放行: " + loop);
            assertNull(AdminAuth.bindAuthFailure(loop, null), "loopback 绑定不失败: " + loop);
        }
        for (String nonLoop : List.of("10.0.0.2", "192.168.1.10", "172.16.0.1",
                "not-an-ip")) {
            assertFalse(AdminAuth.isLoopback(nonLoop), "应判定非 loopback: " + nonLoop);
            assertFalse(AdminAuth.apiAllowed(null, nonLoop, "Bearer x"),
                "非 loopback 未配置 token 必须拒绝: " + nonLoop);
            assertFalse(AdminAuth.apiAllowed("   ", nonLoop, "Bearer x"),
                "空白 token 视为未配置: " + nonLoop);
            assertFalse(AdminAuth.apiAllowed("secret", nonLoop, "Bearer wrong"));
            assertFalse(AdminAuth.apiAllowed("secret", nonLoop, ""));
            assertTrue(AdminAuth.apiAllowed(" secret ", nonLoop, "Bearer secret"),
                "已配置 token + 非 loopback 正确 Bearer 应放行: " + nonLoop);
            assertTrue(AdminAuth.apiAllowed("secret", nonLoop, "bearer secret"));
        }

        // 未配置 token 的 AdminAuth 对非 loopback 即使带 header 也 401
        var noTokenFilter = new ApiAuthFilter(new AdminAuth((String) null));
        var next = new AtomicInteger();
        var cap = invoke(noTokenFilter, "/api/quote", "10.1.2.3", "Bearer anything", next);
        assertEquals(0, next.get());
        assertNotNull(cap);
        assertEquals(401, cap.status());

        // bindAuthFailure：非 loopback 无 token 返回 fail-fast 原因与清理指引
        String fail = AdminAuth.bindAuthFailure("0.0.0.0", null);
        assertNotNull(fail, "非 loopback 无 token 必须拒绝启动");
        assertTrue(fail.contains("拒绝以开放 API 启动"), fail);
        assertTrue(fail.contains("0.0.0.0"), fail);
        assertTrue(fail.contains(AdminAuth.TOKEN_KEY), fail);
        assertTrue(fail.contains("改回 127.0.0.1"), "应含清理/修复指引: " + fail);
        assertNotNull(AdminAuth.bindAuthFailure("192.168.1.5", "   "),
            "空白 token 视为未配置");
        assertNull(AdminAuth.bindAuthFailure("0.0.0.0", "  token  "),
            "非 loopback 已配置 token 允许启动");
    }
}
