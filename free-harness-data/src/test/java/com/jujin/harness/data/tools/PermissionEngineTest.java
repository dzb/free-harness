package com.jujin.harness.data.tools;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


/** PermissionEngine 规则评估单测 — 优先级收敛、内置段、参数匹配器、通配。 */
class PermissionEngineTest {

    private static Map<String, Object> args(String... kv) {
        var m = new java.util.LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    @Test
    void noRulesFallsToDefault() {
        var e = new PermissionEngine(List.of(), PermissionEngine.Decision.ASK);
        assertEquals(PermissionEngine.Decision.ASK,
            e.evaluate("any_tool", Map.of(), null).decision());
        var e2 = new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW);
        assertEquals(PermissionEngine.Decision.ALLOW,
            e2.evaluate("any_tool", Map.of(), null).decision());
    }

    @Test
    void exactToolMatch() {
        var e = new PermissionEngine(List.of(
            PermissionEngine.Rule.of("r1", "web_fetch", PermissionEngine.Decision.ASK, 10, "需审批")),
            PermissionEngine.Decision.ALLOW);
        assertEquals(PermissionEngine.Decision.ASK,
            e.evaluate("web_fetch", Map.of("url", "https://x"), null).decision());
        assertEquals(PermissionEngine.Decision.ALLOW,
            e.evaluate("web_search", Map.of(), null).decision());
    }

    @Test
    void prefixWildcardMatch() {
        var e = new PermissionEngine(List.of(
            PermissionEngine.Rule.of("r1", "mcp_*", PermissionEngine.Decision.ASK, 10, "MCP 需审批")),
            PermissionEngine.Decision.ALLOW);
        assertEquals(PermissionEngine.Decision.ASK,
            e.evaluate("mcp_fs_read", Map.of(), null).decision());
        assertEquals(PermissionEngine.Decision.ALLOW,
            e.evaluate("data_query", Map.of(), null).decision());
    }

    @Test
    void builtinDenyBeatsUserAllow() {
        // 内置 DENY(priority>=100) 压过用户 ALLOW
        var e = new PermissionEngine(List.of(
            PermissionEngine.Rule.of("user-allow", "web_fetch", PermissionEngine.Decision.ALLOW, 10, "放行"),
            PermissionEngine.Rule.of("builtin-deny", "web_fetch", PermissionEngine.Decision.DENY, 100,
                (args, cat) -> {
                    if (args != null && String.valueOf(args.get("url")).contains("169.254."))
                        if (cat != null) cat.append("云元数据地址");
                    return String.valueOf(args != null ? args.get("url") : "").contains("169.254.");
                }, "SSRF 防御")),
            PermissionEngine.Decision.ALLOW);
        var d = e.evaluate("web_fetch", args("url", "http://169.254.169.254/latest/meta-data/"),
            new StringBuilder());
        assertEquals(PermissionEngine.Decision.DENY, d.decision());
        assertTrue(d.reason().contains("SSRF"));
    }

    @Test
    void builtinAskBeatsDefaultAllow() {
        var e = new PermissionEngine(List.of(
            PermissionEngine.Rule.of("builtin-ask", "web_fetch", PermissionEngine.Decision.ASK, 100,
                (args, cat) -> {
                    String u = String.valueOf(args != null ? args.get("url") : "");
                    return u.contains("login") || u.contains("paywall");
                }, "页面含登录墙/付费墙")),
            PermissionEngine.Decision.ALLOW);
        assertEquals(PermissionEngine.Decision.ASK,
            e.evaluate("web_fetch", args("url", "https://x.com/login"), null).decision());
        assertEquals(PermissionEngine.Decision.ALLOW,
            e.evaluate("web_fetch", args("url", "https://x.com/open"), null).decision());
    }

    @Test
    void higherPriorityUserRuleWins() {
        var e = new PermissionEngine(List.of(
            PermissionEngine.Rule.of("r-allow", "data_query", PermissionEngine.Decision.ALLOW, 20, "高分放行"),
            PermissionEngine.Rule.of("r-deny", "data_query", PermissionEngine.Decision.DENY, 10, "低分拒绝")),
            PermissionEngine.Decision.ASK);
        assertEquals(PermissionEngine.Decision.ALLOW,
            e.evaluate("data_query", Map.of(), null).decision());
    }

    @Test
    void categoryWrittenByMatcher() {
        var cat = new StringBuilder();
        var e = new PermissionEngine(List.of(
            PermissionEngine.Rule.of("builtin-deny", "web_fetch", PermissionEngine.Decision.DENY, 100,
                (args, cat2) -> {
                    if (cat2 != null) cat2.append("命中内网段");
                    return true;
                }, "SSRF")),
            PermissionEngine.Decision.ALLOW);
        e.evaluate("web_fetch", args("url", "http://127.0.0.1/x"), cat);
        assertTrue(cat.toString().contains("命中内网段"), "匹配器应能写类别输出");
    }
}
