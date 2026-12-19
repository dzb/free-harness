package com.jujin.harness.app;

import com.jujin.harness.app.ops.AdminAuth;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** D13 全局 /api/** 鉴权边界：路径规范化与 loopback/token 判定、非 loopback 无 token 启动失败。 */
class ApiAuthFilterTest {

    @Test
    void apiPathDetectionCoversEncodedTraversalAndExcludesHealth() {
        assertTrue(ApiAuthFilter.isApiPath("/api"));
        assertTrue(ApiAuthFilter.isApiPath("/api/quote/600519"));
        assertTrue(ApiAuthFilter.isApiPath("/%61pi/quote/600519"), "编码首段不能绕过");
        assertTrue(ApiAuthFilter.isApiPath("/api/%71uote"), "编码子段不能绕过");
        assertTrue(ApiAuthFilter.isApiPath("/healthz/../api/quote"), ".. 归约后命中 /api");
        assertTrue(ApiAuthFilter.isApiPath("/api%2fquote"), "%2f 解码后命中 /api");
        assertTrue(ApiAuthFilter.isApiPath("/%ZZbad"), "畸形路径保守按 /api 处理");
        assertFalse(ApiAuthFilter.isApiPath("/healthz"));
        assertFalse(ApiAuthFilter.isApiPath("/api-other"));
        assertFalse(ApiAuthFilter.isApiPath("/"));
        assertFalse(ApiAuthFilter.isApiPath(null));
    }

    @Test
    void loopbackTrustedNonLoopbackRequiresConfiguredToken() {
        // loopback 免 token
        assertTrue(AdminAuth.apiAllowed(null, "127.0.0.1", ""));
        assertTrue(AdminAuth.apiAllowed(null, "0:0:0:0:0:0:0:1", ""));
        assertTrue(AdminAuth.apiAllowed("tok", "127.0.0.1", ""));
        // 非 loopback：无 token 配置 → 一律拒绝（即使带 header）
        assertFalse(AdminAuth.apiAllowed(null, "192.168.1.10", "Bearer tok"));
        assertFalse(AdminAuth.apiAllowed("  ", "10.0.0.2", "Bearer tok"));
        // 非 loopback：配置 token 后头缺失/错误拒绝、正确放行、大小写 Bearer 兼容
        assertFalse(AdminAuth.apiAllowed("secret", "192.168.1.10", ""));
        assertFalse(AdminAuth.apiAllowed("secret", "192.168.1.10", "Bearer wrong"));
        assertFalse(AdminAuth.apiAllowed("secret", "192.168.1.10", "Basic secret"));
        assertTrue(AdminAuth.apiAllowed("secret", "192.168.1.10", "Bearer secret"));
        assertTrue(AdminAuth.apiAllowed("secret", "192.168.1.10", "bearer secret"));
    }

    @Test
    void nonLoopbackBindWithoutTokenFailsFastDecision() {
        assertNull(AdminAuth.bindAuthFailure("127.0.0.1", null), "loopback 无 token 允许启动");
        assertNull(AdminAuth.bindAuthFailure("localhost", ""));
        assertNull(AdminAuth.bindAuthFailure("0.0.0.0", "secret"), "非 loopback 已配置 token 允许");
        String failure = AdminAuth.bindAuthFailure("0.0.0.0", null);
        assertNotNull(failure, "非 loopback 未配置 token 必须 fail-fast");
        assertTrue(failure.contains("HARNESS_ADMIN_TOKEN"));
        assertNotNull(AdminAuth.bindAuthFailure("192.168.1.5", "   "), "空白 token 视为未配置");
    }
}
