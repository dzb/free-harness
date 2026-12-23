package com.jujin.harness.infra.web;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 搜索凭据：热更新 / 脱敏 / 端点拼接 / 联网开关。 */
class SearchCredentialsTest {

    private static SearchCredentials creds() {
        return new SearchCredentials("", null, null, "false");   // 显式关闭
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
    void dirtyKeyFromConfigIsSanitizedOnRead() {
        // 2026-11-21 实机：config.json 里的 key 混入终端括起粘贴残留（尾部 ESC 丢失形态）
        String dirty = "\u001b[200~sk-abc123[201~";
        var c = new SearchCredentials(dirty, null, null, "false");

        assertEquals("sk-abc123", c.apiKey(), "读取侧必须兜底（老用户升级上来就能用）");
        assertTrue(c.configured());
        assertEquals("…c123", c.masked());
        assertFalse(c.apiKey().contains("201~"), "残留标记必须剥掉");
    }

    @Test
    void hotUpdateAlsoSanitizes() {
        var c = creds();
        c.update("  \u001b[200~sk-xyz789\u001b[201~  ", null, null, true, false);
        assertEquals("sk-xyz789", c.apiKey(), "热更新路径同一套清洗");
    }

    @Test
    void maskedNeverLeaksFullKey() {
        var c = creds();
        c.update("sk-secret-1234", null, null, null, false);
        assertEquals("…1234", c.masked());
        assertFalse(c.masked().contains("secret"));
        assertEquals("…", new SearchCredentials("abc", null, null, "false").masked(),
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

        // update(key) 已把开关自动置 true；这里显式切到 false 才算一次变更
        c.setEnabled(false);
        long v2 = c.version();
        assertTrue(v2 > v1, "开关也算一次变更");
        c.setEnabled(false);   // 同值幂等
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
        var tools = svc.tools();
        assertEquals(2, tools.size(), "关闭时工具仍列出（否则模型看不到开启入口）");
        assertEquals("web_search", tools.get(0).name());
        assertEquals("web_fetch", tools.get(1).name());
        assertTrue(tools.get(0).readOnly());
        assertEquals(com.jujin.harness.agent.tool.ToolDef.ResourceClass.NETWORK,
            tools.get(0).resourceClass());
        assertTrue(tools.get(0).inputSchema().contains("\"query\""));
        assertTrue(tools.get(1).inputSchema().contains("\"url\""));
        assertEquals("联网未开启或未配置搜索密钥：说\"打开联网\"或到 /setup 配置",
            assertDoesNotThrow(() -> svc.execute(WebToolsService.TOOL_WEB_SEARCH, null)),
            "关闭时不发任何请求，直接给可操作提示");
    }

    // ── 三态联网开关（显式值优先；未设过 → 跟随是否有搜索 Key） ──

    @Test
    void triStateUnsetWithKeyIsEnabled() {
        var c = new SearchCredentials("sk-abc", null, null, "");   // 从未设过 + 有 key
        assertTrue(c.enabled(), "没设过 + 有 key → 默认开启");
        assertEquals("auto-key", c.enabledSource());
    }

    @Test
    void triStateUnsetWithoutKeyIsDisabled() {
        var c = new SearchCredentials("", null, null, "");         // 从未设过 + 无 key
        assertFalse(c.enabled());
        assertEquals("auto-key", c.enabledSource());
        assertFalse(new SearchCredentials("", null, null, null).enabled(), "null 也按未设置");
        assertFalse(new SearchCredentials("", null, null, "garbage").enabled(), "非法值按未设置");
    }

    @Test
    void triStateExplicitFalseWinsOverKey() {
        var c = new SearchCredentials("sk-abc", null, null, "false");
        assertFalse(c.enabled(), "显式 false 不被 key 覆盖（尊重已有实例的显式意图）");
        assertEquals("explicit", c.enabledSource());
    }

    @Test
    void triStateExplicitTrueWinsWithoutKey() {
        var c = new SearchCredentials("", null, null, "true");
        assertTrue(c.enabled(), "显式 true 即使没 key 也开");
        assertEquals("explicit", c.enabledSource());
    }

    @Test
    void postKeyWithoutEnabledTurnsWebOn() {
        var c = new SearchCredentials("", null, null, "");          // 未设置
        c.update("sk-new", null, null, null, false);                // 传 key、不传 enabled
        assertTrue(c.enabled(), "刚配了 key = 想用联网");
        assertEquals("explicit", c.enabledSource(), "落盘为显式 true");
    }

    @Test
    void clearTurnsWebOff() {
        var c = new SearchCredentials("sk-abc", null, null, "");
        assertTrue(c.enabled());
        c.update(null, null, null, null, true);                     // clear
        assertFalse(c.enabled(), "清空 key → 关闭");
        assertEquals("explicit", c.enabledSource());
    }

    @Test
    void explicitEnabledArgAlwaysWins() {
        var c = new SearchCredentials("", null, null, "");
        c.update("sk-new", null, null, Boolean.FALSE, false);       // 带 key 但显式关
        assertFalse(c.enabled(), "显式传 enabled 以传入为准");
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

    // ── 权威站点白名单 ───────────────────────────────────────

    @org.junit.jupiter.api.Test
    void authoritativeDomainsMatchHostAndSubdomains() {
        var c = new SearchCredentials("", null, null, "");
        org.junit.jupiter.api.Assertions.assertTrue(c.isAuthoritative("https://www.csrc.gov.cn/csrc/"));
        org.junit.jupiter.api.Assertions.assertTrue(c.isAuthoritative("https://static.cninfo.com.cn/finalpage/x.pdf"));
        org.junit.jupiter.api.Assertions.assertTrue(c.isAuthoritative("https://www.stats.gov.cn/sj/"));
        org.junit.jupiter.api.Assertions.assertFalse(c.isAuthoritative("https://finance.sina.com.cn/"));
        org.junit.jupiter.api.Assertions.assertFalse(c.isAuthoritative("https://evilgov.cn/x"));
        org.junit.jupiter.api.Assertions.assertFalse(c.isAuthoritative(null));
    }

    @org.junit.jupiter.api.Test
    void authoritativeDomainsConfigurableAndNormalized() {
        var c = new SearchCredentials("", null, null, "", "HTTPS://www.CSRC.gov.cn/path, foo.com,foo.com ,bad");
        var d = c.authoritativeDomains();
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of("csrc.gov.cn", "foo.com"), d);
        org.junit.jupiter.api.Assertions.assertTrue(c.isAuthoritative("https://csrc.gov.cn/z"));
        c.updateAuthoritativeDomains("example.com");
        org.junit.jupiter.api.Assertions.assertTrue(c.isAuthoritative("https://sub.example.com/x"));
        org.junit.jupiter.api.Assertions.assertFalse(c.isAuthoritative("https://csrc.gov.cn/"));
    }
}
