package com.jujin.harness.infra.web;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 搜索凭据：热更新 / 脱敏 / 端点拼接 / 联网开关。 */
class SearchCredentialsTest {

    private static SearchCredentials creds() {
        return new SearchCredentials("", null, null, false);
    }

    @Test
    void hotUpdateTakesEffectImmediately() {
        var c = creds();
        assertFalse(c.configured());
        assertFalse(c.enabled());

        c.update("sk-abcdefgh", "https://api.deepseek.com", "deepseek,ddg", true, false);

        assertTrue(c.configured());
        assertTrue(c.enabled());
        assertEquals("https://api.deepseek.com", c.baseUrl());
        assertEquals(List.of("deepseek", "ddg"), c.backendList());
    }

    @Test
    void maskedNeverLeaksFullKey() {
        var c = creds();
        c.update("sk-secret-1234", null, null, null, false);
        assertEquals("…1234", c.masked());
        assertFalse(c.masked().contains("secret"));
        assertEquals("…", new SearchCredentials("abc", null, null, false).masked(),
            "过短的 key 只给省略号");
        assertNull(creds().masked(), "未配置 → null（不是空串）");
    }

    @Test
    void clearSemantics() {
        var c = creds();
        c.update("sk-x", null, null, null, false);
        assertTrue(c.configured());

        c.update(null, null, null, null, true);      // clear=true
        assertFalse(c.configured());

        c.update("sk-y", null, null, null, false);
        c.update("", null, null, null, false);       // 空串 = 清除
        assertFalse(c.configured(), "空串等同清除");
    }

    @Test
    void versionBumpsOnEveryUpdate() {
        var c = creds();
        long v0 = c.version();
        c.update("k", null, null, null, false);
        long v1 = c.version();
        assertTrue(v1 > v0, "更新要 bump version（WebToolsService 据此重建链）");

        c.setEnabled(true);
        long v2 = c.version();
        assertTrue(v2 > v1, "开关也算一次变更");
        c.setEnabled(true);   // 同值幂等
        assertEquals(v2, c.version(), "重复设置同一值不重复 bump");
    }

    @Test
    void endpointHandlesStandaloneAndV1Base() {
        // 站根 → 拼 /v1/...
        assertEquals("https://api.deepseek.com/v1/tools/search",
            SearchCredentials.endpoint("https://api.deepseek.com", "/v1/tools/search"));
        // 老配置 base 已带 /v1 → 不重复拼
        assertEquals("https://api.deepseek.com/v1/tools/search",
            SearchCredentials.endpoint("https://api.deepseek.com/v1", "/v1/tools/search"));
        // 尾斜杠
        assertEquals("https://gw.example.com/v1/tools/fetch",
            SearchCredentials.endpoint("https://gw.example.com/", "/v1/tools/fetch"));
        // 自定义网关 + 已带 /v1/
        assertEquals("https://gw.example.com/openai/v1/tools/search",
            SearchCredentials.endpoint("https://gw.example.com/openai/v1/", "/v1/tools/search"));
    }

    @Test
    void backendsAreNormalized() {
        assertEquals("deepseek,ddg", SearchCredentials.normalizeBackends(null));
        assertEquals("deepseek,ddg", SearchCredentials.normalizeBackends("  "));
        assertEquals("ddg,deepseek", SearchCredentials.normalizeBackends(" DDG , deepseek "));
        assertEquals("deepseek,ddg", SearchCredentials.normalizeBackends("deepseek,deepseek,ddg"),
            "重复项去重");
    }

    @Test
    void disabledByDefaultMeansNoTools() {
        // 缺省 WEB_TOOLS_ENABLED=false（容器 @Symbol 默认）——这里用等价构造
        var c = creds();
        assertFalse(c.enabled());
        var svc = new WebToolsService(null, c, null);
        assertEquals(2, svc.tools().size(), "关闭时工具仍列出（否则模型看不到开启入口）");
        assertEquals("联网未开启或未配置搜索密钥：说\"打开联网\"或到 /setup 配置",
            assertDoesNotThrow(() -> svc.execute(WebToolsService.TOOL_WEB_SEARCH, null)),
            "关闭时不发任何请求，直接给可操作提示");
    }

    @Test
    void probeWhenDisabledNeverRequestsAndExplains() {
        var c = creds();   // 默认关闭
        var svc = new WebToolsService(null, c, null);
        var r = svc.probe("ping", 1);
        assertFalse(r.enabled(), "关闭时 enabled=false");
        assertFalse(r.ok());
        assertTrue(r.detail().contains("联网已关闭"), r.detail());
        assertTrue(r.results().isEmpty());
        assertNull(r.backend(), "关闭时不碰任何后端");
    }

    @Test
    void enableToggleRestoresTools() {
        var c = creds();
        var svc = new WebToolsService(null, c, null);
        c.setEnabled(true);
        assertTrue(svc.enabled());
        assertEquals(2, svc.tools().size(), "开启后依然两件套");
    }
}
