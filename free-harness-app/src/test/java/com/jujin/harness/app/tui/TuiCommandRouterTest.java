package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 命令路由（B5d）：命令全覆盖、tokenization、未知命令与 /quit 边界。 */
class TuiCommandRouterTest {

    private static final List<String> ORDER = List.of(
        "/diag", "/val", "/inv", "/bt", "/search", "/alerts", "/pf", "/memory",
        "/roles", "/metrics", "/health", "/tools", "/trace", "/margin", "/north",
        "/setup", "/key", "/web", "/status", "/theme", "/accounts", "/account",
        "/backfill", "/coverage", "/new", "/sessions", "/switch", "/attach", "/stop",
        "/help", "/quit");

    /** 记录收到的 parts，按命令回填。 */
    private static final class Recorder implements TuiCommandGroup {
        private final Set<String> cmds;
        private final Map<String, String[]> calls = new LinkedHashMap<>();

        Recorder(String... cmds) { this.cmds = Set.of(cmds); }

        @Override public Set<String> commands() { return cmds; }

        @Override public void handle(String[] parts, Terminal terminal) {
            calls.put(parts[0], parts);
        }
    }

    private static TuiCommandRouter router(Map<String, Recorder> recorders) {
        return new TuiCommandRouter(new ArrayList<>(recorders.values()), ORDER);
    }

    private static Map<String, Recorder> allGroups() {
        var m = new LinkedHashMap<String, Recorder>();
        m.put("chat", new Recorder("/new", "/sessions", "/switch", "/attach", "/stop"));
        m.put("research", new Recorder("/diag", "/val", "/inv", "/bt", "/search", "/alerts",
            "/pf", "/memory"));
        m.put("account", new Recorder("/accounts", "/account", "/approvals", "/mode"));
        m.put("system", new Recorder("/roles", "/metrics", "/health", "/tools", "/trace",
            "/help", "/h"));
        m.put("settings", new Recorder("/setup", "/key", "/web", "/status", "/theme"));
        m.put("data", new Recorder("/backfill", "/coverage", "/margin", "/north"));
        m.put("program", new Recorder("/notices"));
        return m;
    }

    @Test
    void everyExpectedCommandRoutesAndOrderIsStable() throws Exception {
        // ORDER 里的 /approvals 由 account 组负责；/h 是 /help 别名（不在 ORDER）
        var groups = allGroups();
        groups.get("account").commands().contains("/approvals");
        var router = router(groups);

        assertEquals(ORDER, router.commands(), "补全清单保持原 COMMANDS 顺序");

        for (String cmd : ORDER) {
            if ("/quit".equals(cmd)) continue;
            router.route(cmd, new String[]{cmd}, null);
        }
        int routed = groups.values().stream().mapToInt(r -> r.calls.size()).sum();
        assertEquals(ORDER.size() - 1, routed, "除 /quit 外全部命令都必须命中分组");
    }

    @Test
    void aliasRoutesToSameGroup() throws Exception {
        var groups = allGroups();
        var router = router(groups);
        router.route("/h", new String[]{"/h"}, null);
        assertTrue(groups.get("system").calls.containsKey("/h"));
    }

    @Test
    void tokenizationMatchesOriginalSplit() throws Exception {
        var groups = allGroups();
        var router = router(groups);
        String line = "  /diag   600519   value   quick  extra words ";
        String[] parts = line.split("\\s+", 4);
        // 原实现先 strip() 再 split；这里按主循环的实际入参（已 strip）验证
        parts = line.strip().split("\\s+", 4);
        router.route(parts[0], parts, null);
        assertArrayEquals(new String[]{"/diag", "600519", "value", "quick  extra words"},
            groups.get("research").calls.get("/diag"), "最多 4 段，尾部保留剩余参数");
    }

    @Test
    void unknownCommandHintsAndDoesNotThrow() throws Exception {
        var groups = allGroups();
        var router = router(groups);
        var out = new ByteArrayOutputStream();
        try (Terminal term = new DumbTerminal("t", "dumb",
                new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8)) {
            router.route("/nope", new String[]{"/nope"}, term);
        }
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("未知命令 /nope — /help 查看"), text);
        assertTrue(groups.values().stream().allMatch(r -> r.calls.isEmpty()));
    }

    @Test
    void quitIsNotRoutedToAnyGroup() throws Exception {
        var groups = allGroups();
        var router = router(groups);
        assertTrue(router.commands().contains("/quit"), "补全清单仍含 /quit");
        var out = new ByteArrayOutputStream();
        try (Terminal term = new DumbTerminal("t", "dumb",
                new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8)) {
            router.route("/quit", new String[]{"/quit"}, term);
        }
        // /quit 由主循环先行拦截；即便误入 router 也不得命中任何命令组
        assertTrue(groups.values().stream().allMatch(r -> r.calls.isEmpty()));
        assertFalse(out.toString(StandardCharsets.UTF_8).isEmpty(),
            "误入时按未知命令提示（/quit 无分组）");
    }
}
