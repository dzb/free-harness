package com.jujin.harness.app.ops;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A16 回归（审计 2026-11-19 R4）：管理端点鉴权的判定逻辑——
 * token 只对非 loopback 来源生效；Bearer 解析与常量时间比较；
 * 绑定 host 的 loopback 分类与启动告警文案。
 */
class AdminAuthTest {

    @Test
    void tokenRequiredOnlyForNonLoopbackClients() {
        assertTrue(AdminAuth.tokenRequirementApplies(true, "10.1.2.3"));
        assertFalse(AdminAuth.tokenRequirementApplies(true, "127.0.0.1"));
        assertFalse(AdminAuth.tokenRequirementApplies(true, "::1"));
        assertFalse(AdminAuth.tokenRequirementApplies(false, "10.1.2.3"),
            "未配置 token 时维持现状（loopback 单机默认）");
    }

    @Test
    void bearerComparison() {
        assertTrue(AdminAuth.allowsConfiguredToken(null, null), "未配置 token 一律放行");
        assertTrue(AdminAuth.allowsConfiguredToken("s3cret", "Bearer s3cret"));
        assertTrue(AdminAuth.allowsConfiguredToken("s3cret", "bearer s3cret"), "前缀大小写不敏感");
        assertFalse(AdminAuth.allowsConfiguredToken("s3cret", "Bearer wrong"));
        assertFalse(AdminAuth.allowsConfiguredToken("s3cret", "s3cret"), "缺 Bearer 前缀不放行");
        assertFalse(AdminAuth.allowsConfiguredToken("s3cret", null));
        assertFalse(AdminAuth.allowsConfiguredToken("s3cret", "Bearer "));
    }

    @Test
    void loopbackClassification() {
        assertTrue(AdminAuth.isLoopback("127.0.0.1"));
        assertTrue(AdminAuth.isLoopback("127.8.9.10"));
        assertTrue(AdminAuth.isLoopback("::1"));
        assertTrue(AdminAuth.isLoopback("0:0:0:0:0:0:0:1"));
        assertTrue(AdminAuth.isLoopback("localhost"));
        assertTrue(AdminAuth.isLoopback("LOCALHOST"));
        assertFalse(AdminAuth.isLoopback("10.1.2.3"));
        assertFalse(AdminAuth.isLoopback("0.0.0.0"));
        assertFalse(AdminAuth.isLoopback("::"), "unspecified 不是 loopback");
        assertFalse(AdminAuth.isLoopback(null));
        assertFalse(AdminAuth.isLoopback(""));
    }

    @Test
    void exposureWarningShape() {
        assertNull(AdminAuth.exposureWarning("127.0.0.1", false), "loopback 不告警");
        assertNull(AdminAuth.exposureWarning("localhost", true));

        String noToken = AdminAuth.exposureWarning("0.0.0.0", false);
        assertNotNull(noToken);
        assertTrue(noToken.contains("未配置") && noToken.contains("HARNESS_ADMIN_TOKEN"),
            "非 loopback 且无 token 必须明确点名风险与配置项: " + noToken);

        String withToken = AdminAuth.exposureWarning("0.0.0.0", true);
        assertNotNull(withToken);
        assertTrue(withToken.contains("HARNESS_ADMIN_TOKEN"));
        assertFalse(withToken.contains("开放"), "已配置 token 时不应再报开放: " + withToken);
    }
}
