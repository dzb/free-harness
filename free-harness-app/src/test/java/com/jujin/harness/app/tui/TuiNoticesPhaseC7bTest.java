package com.jujin.harness.app.tui;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * C7b TUI 补充契约（TuiProgramCommandsTest/TuiStatusLineTest 之外）：
 * Snapshot 9 字段渲染、markChatFinished 保留 unread、status fetch 成败/无会话/离线缓存、
 * /notices 未知子命令与不自动已读、路由/补全/help。
 */
class TuiNoticesPhaseC7bTest {

    private static String strip(String s) {
        return s.replaceAll("\u001b\\[[0-9;]*m", "");
    }

    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final TuiApiClient api;
        final TuiSessionState state = new TuiSessionState();
        final TuiStatusController controller;
        final TuiProgramCommands notices;
        final List<String> requests = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();
        final Map<String, Function<String, Resp>> routes = new LinkedHashMap<>();

        record Resp(int status, String body) { }

        Fixture() throws Exception {
            state.setActiveSessionId("sess-1");
            state.setActiveAccountId("default");
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                String path = ex.getRequestURI().toString();
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                synchronized (requests) {
                    requests.add(ex.getRequestMethod() + " " + path);
                    bodies.add(body);
                }
                Resp resp = new Resp(200, "{}");
                for (var e : routes.entrySet()) {
                    if (path.contains(e.getKey())) {
                        resp = e.getValue().apply(body);
                        break;
                    }
                }
                ex.getResponseHeaders().add("Content-Type", "application/json");
                byte[] bytes = resp.body().getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(resp.status(), bytes.length == 0 ? -1 : bytes.length);
                if (bytes.length > 0) ex.getResponseBody().write(bytes);
                ex.close();
            });
            server.start();
            api = new TuiApiClient("http://127.0.0.1:" + server.getAddress().getPort());
            controller = new TuiStatusController(api, state);
            notices = new TuiProgramCommands(api, state);
            routes.put("chat/status", b -> new Resp(200,
                "{\"busy\":false,\"pendingHitl\":0,\"queuedSteers\":0}"));
            routes.put("chat/queue", b -> new Resp(200, "{\"state\":\"idle\"}"));
        }

        int count(String prefix) {
            synchronized (requests) {
                return (int) requests.stream().filter(r -> r.contains(prefix)).count();
            }
        }

        void run(TuiCommandGroup group, String line) throws Exception {
            var out = new ByteArrayOutputStream();
            try (var term = new org.jline.terminal.impl.DumbTerminal("t", "xterm-256color",
                    new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8)) {
                String[] parts = line.split("\\s+", 4);
                group.handle(parts, term);
                term.flush();
            }
            lastOutput = strip(out.toString(StandardCharsets.UTF_8));
        }

        String lastOutput = "";

        @Override public void close() throws Exception {
            server.stop(0);
        }
    }

    private static TuiStatusLine.Snapshot snap(boolean online, boolean busy, int pending,
                                               int unread) {
        return new TuiStatusLine.Snapshot(online, "local", "sess-1", busy, pending,
            0, 0, "idle", unread);
    }

    @Test
    void snapshotRendersUnreadOnlyWhenOnlineAndPositive() {
        assertFalse(TuiStatusLine.render(snap(true, false, 0, 0)).contains("通知"));
        assertTrue(TuiStatusLine.render(snap(true, false, 0, 2)).contains("· 通知 2"));
        assertFalse(TuiStatusLine.render(snap(true, false, 0, -1)).contains("通知"));
        assertEquals("○ 离线 · /help", TuiStatusLine.render(snap(false, false, 0, 5)),
            "离线不显示通知数");
        assertEquals("○ 离线 · /help", TuiStatusLine.render(null));
    }

    @Test
    void markChatFinishedPreservesUnreadNotices() {
        var stateHolder = new TuiSessionState();
        stateHolder.setStatusSnapshot(snap(true, true, 0, 4));
        stateHolder.setPendingCallId("c1");
        var c = new TuiStatusController(null, stateHolder);

        c.markChatFinished();

        var after = stateHolder.statusSnapshot();
        assertFalse(after.busy());
        assertEquals(1, after.pendingHitl(), "pendingCallId 存在且快照为 0 时补 1");
        assertEquals(4, after.unreadNotices(), "结束对话不得清零通知数");
    }

    @Test
    void fetchReadsUnreadAndKeepsPreviousOnFailure() throws Exception {
        try (var f = new Fixture()) {
            f.routes.put("program/notices", b -> new Fixture.Resp(200,
                "{\"sessionId\":\"sess-1\",\"unread\":2,\"notices\":[]}"));

            var first = f.controller.fetchSnapshot();
            assertEquals(2, first.unreadNotices());
            assertTrue(first.online());
            assertTrue(f.requests.stream().anyMatch(r -> r.contains("/api/program/notices")
                && r.contains("sessionId=sess-1") && r.contains("userId=local")
                && r.contains("accountId=default") && r.contains("unreadOnly=true")),
                f.requests.toString());

            // notices 失败：unread 保留旧值，status 仍在线
            f.routes.put("program/notices", b -> new Fixture.Resp(500, "boom"));
            var second = f.controller.fetchSnapshot();
            assertEquals(2, second.unreadNotices(), "接口失败不得把通知数打成 0");
            assertTrue(second.online());
        }
    }

    @Test
    void malformedNoticesResponseKeepsPreviousUnread() throws Exception {
        try (var f = new Fixture()) {
            f.routes.put("program/notices", b -> new Fixture.Resp(200,
                "{\"sessionId\":\"sess-1\",\"unread\":2,\"notices\":[]}"));
            assertEquals(2, f.controller.fetchSnapshot().unreadNotices());

            f.routes.put("program/notices", b -> new Fixture.Resp(200, "not-json"));
            assertEquals(2, f.controller.fetchSnapshot().unreadNotices(),
                "解析失败必须保留上一快照的通知数");
        }
    }

    @Test
    void fetchWithoutSessionDoesNotQueryNoticesAndKeepsValue() throws Exception {
        try (var f = new Fixture()) {
            f.state.setStatusSnapshot(snap(true, false, 0, 3));
            f.state.setStatusSession("sess-1");
            f.state.setStatusAccount("default");
            f.state.setStatusFetchedAt(System.currentTimeMillis());
            f.state.setActiveSessionId("");

            var s = f.controller.fetchSnapshot();

            assertEquals(0, f.count("/api/program/notices"), "无活动会话不得请求通知接口");
            assertEquals(3, s.unreadNotices(), "无会话时保留上一快照的通知数");
        }
    }

    @Test
    void fiveSecondOfflineCacheSkipsEveryRequest() throws Exception {
        try (var f = new Fixture()) {
            f.routes.put("chat/status", b -> new Fixture.Resp(500, "down"));
            f.routes.put("chat/queue", b -> new Fixture.Resp(500, "down"));
            f.routes.put("program/notices", b -> new Fixture.Resp(500, "down"));

            var first = f.controller.fetchSnapshot();
            assertFalse(first.online());
            int total = f.requests.size();
            assertTrue(total >= 3);

            var second = f.controller.fetchSnapshot();
            assertEquals(total, f.requests.size(), "5s 离线缓存内不得重发 status/queue/notices");
            assertSame(first, second);
        }
    }

    @Test
    void noticesListDoesNotAutoReadAndTruncatesSummary() throws Exception {
        try (var f = new Fixture()) {
            long now = System.currentTimeMillis();
            f.routes.put("program/notices", b -> new Fixture.Resp(200,
                "{\"sessionId\":\"sess-1\",\"unread\":1,\"notices\":["
                    + "{\"id\":\"pn-1\",\"status\":\"success\",\"title\":\"完成\","
                    + "\"summary\":\"" + "长".repeat(200) + "\\n第二行\","
                    + "\"createdAt\":" + (now - 60_000) + ",\"readAt\":0},"
                    + "{\"id\":\"pn-2\",\"status\":\"failed\",\"title\":\"失败\","
                    + "\"summary\":\"错误\",\"createdAt\":" + (now - 7_200_000)
                    + ",\"readAt\":" + now + "}]}"));
            f.run(f.notices, "/notices");
            String out = f.lastOutput;

            assertTrue(out.contains("📥 程序通知"), out);
            assertTrue(out.contains("未读 1 / 共 2"), out);
            assertTrue(out.contains("完成") && out.contains("失败"), out);
            assertTrue(out.contains("1 分钟前") && out.contains("2 小时前"), out);
            assertEquals(0, f.count("POST /api/program/notices/read"),
                "列表不得自动标已读: " + f.requests);
            assertFalse(out.contains("第二行"), "摘要只显示首行");
            assertTrue(out.contains("…"), "超长摘要必须截断");

            // 未知子命令按列表处理（现状钉住）
            f.run(f.notices, "/notices foo");
            assertTrue(f.lastOutput.contains("📥 程序通知"), f.lastOutput);
        }
    }

    @Test
    void readAndClearContract() throws Exception {
        try (var f = new Fixture()) {
            var readBodies = new ArrayList<String>();
            f.routes.put("notices/read", b -> {
                readBodies.add(b);
                return new Fixture.Resp(200, b.contains("\"pn-unknown\"")
                    ? "{\"updated\":0}" : "{\"updated\":1}");
            });
            f.routes.put("program/notices", b -> new Fixture.Resp(200,
                "{\"sessionId\":\"sess-1\",\"cleared\":2}"));

            f.run(f.notices, "/notices read");
            assertTrue(f.lastOutput.contains("已读 1 条"), f.lastOutput);
            assertFalse(readBodies.get(0).contains("noticeId"), readBodies.get(0));

            f.run(f.notices, "/notices read pn-1");
            assertTrue(readBodies.get(1).contains("\"noticeId\":\"pn-1\""), readBodies.get(1));

            f.run(f.notices, "/notices read pn-unknown");
            assertTrue(f.lastOutput.contains("已读 0 条"), f.lastOutput);

            f.run(f.notices, "/notices clear");
            assertTrue(f.lastOutput.contains("cleared=2"), f.lastOutput);
            assertTrue(f.requests.stream().anyMatch(r -> r.startsWith("DELETE /api/program/notices")),
                f.requests.toString());
        }
    }

    @Test
    void httpFailureDoesNotEscapeCommand() throws Exception {
        try (var f = new Fixture()) {
            f.close();
            assertDoesNotThrow(() -> f.run(f.notices, "/notices"));
            assertFalse(f.lastOutput.isBlank());
            assertDoesNotThrow(() -> f.run(f.notices, "/notices read"));
            assertFalse(f.lastOutput.isBlank());
            assertDoesNotThrow(() -> f.run(f.notices, "/notices clear"));
            assertFalse(f.lastOutput.isBlank());
        }
    }

    @Test
    void routerCompletionAndHelpIncludeNotices() throws Exception {
        try (var f = new Fixture()) {
            var tui = new TuiMain("http://127.0.0.1:1");
            var routerField = TuiMain.class.getDeclaredField("router");
            routerField.setAccessible(true);
            var router = (TuiCommandRouter) routerField.get(tui);
            assertEquals(1, router.commands().stream().filter("/notices"::equals).count());
            assertTrue(router.commands().indexOf("/notices") > router.commands().indexOf("/attach"));

            var completerMethod = TuiMain.class.getDeclaredMethod("completer");
            completerMethod.setAccessible(true);
            var completer = (org.jline.reader.Completer) completerMethod.invoke(tui);
            var line = (org.jline.reader.ParsedLine) java.lang.reflect.Proxy.newProxyInstance(
                org.jline.reader.ParsedLine.class.getClassLoader(),
                new Class<?>[]{org.jline.reader.ParsedLine.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("word")) return "/no";
                    if (method.getName().equals("toString")) return "/no";
                    if (method.getName().equals("hashCode")) return 1;
                    if (method.getName().equals("equals")) return proxy == args[0];
                    return null;
                });
            var candidates = new ArrayList<org.jline.reader.Candidate>();
            completer.complete(null, line, candidates);
            assertEquals(List.of("/north", "/notices"),
                candidates.stream().map(org.jline.reader.Candidate::value).toList());

            var chatView = new TuiChatView(f.api, f.state, (d, t, s) -> { });
            var approvals = new TuiApprovalView(f.api, f.state);
            approvals.setChatView(chatView);
            var system = new TuiSystemCommands(f.api, f.state, chatView, approvals);
            f.run(system, "/help");
            assertTrue(f.lastOutput.contains("/notices"), f.lastOutput);
        }
    }
}
