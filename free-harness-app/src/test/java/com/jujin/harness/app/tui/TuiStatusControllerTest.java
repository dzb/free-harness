package com.jujin.harness.app.tui;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 状态栏控制器（B5e）：快照、离线缓存、poller 启停、收尾清 busy、诊断事件游标。 */
class TuiStatusControllerTest {

    private HttpServer server;
    private String baseUrl;
    private TuiSessionState state;
    private TuiStatusController status;
    private final java.util.concurrent.atomic.AtomicInteger noticesUnread =
        new java.util.concurrent.atomic.AtomicInteger();
    private volatile boolean noticesFail;

    @BeforeEach
    void start() throws Exception {
        state = new TuiSessionState();
        state.setActiveAccountId("default");
        state.setActiveSessionId("sess-1");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/chat/status", ex -> respond(ex,
            "{\"busy\":true,\"pendingHitl\":2,\"queuedSteers\":1}"));
        server.createContext("/api/chat/queue", ex -> respond(ex, "{\"state\":\"queued\"}"));
        server.createContext("/api/program/notices", ex -> {
            if (noticesFail) {
                byte[] body = "boom".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(500, body.length);
                ex.getResponseBody().write(body);
                ex.close();
                return;
            }
            respond(ex, "{\"unread\":" + noticesUnread.get() + "}");
        });
        server.createContext("/api/tools", ex -> respond(ex,
            "{\"abilities\":[{\"tools\":[1,2,3]},{\"tools\":[4]}]}"));
        server.createContext("/api/diagnosis/events", ex -> respond(ex,
            "{\"events\":[{\"code\":\"600519\",\"name\":\"贵州茅台\",\"decision\":\"BUY\",\"confidence\":0.82},"
                + "{\"code\":\"000001\",\"name\":\"平安银行\",\"type\":\"diagnosis.failed\",\"error\":\"boom\"}],"
                + "\"cursor\":7}"));
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        status = new TuiStatusController(new TuiApiClient(baseUrl), state);
    }

    @AfterEach
    void stop() {
        status.stopPoller();
        if (server != null) server.stop(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, String json)
            throws java.io.IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }

    private Terminal term() throws Exception {
        return new DumbTerminal("t", "xterm-256color",
            new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(),
            StandardCharsets.UTF_8);
    }

    @Test
    void fetchSnapshotReadsStatusAndQueue() {
        var snap = status.fetchSnapshot();

        assertTrue(snap.online());
        assertTrue(snap.busy());
        assertEquals(2, snap.pendingHitl());
        assertEquals(1, snap.queuedSteers());
        assertEquals(1, snap.queuedChat());
        assertEquals("queued", snap.queueState());
        assertEquals("sess-1", state.statusSession());
        assertEquals("default", state.statusAccount());
        assertTrue(state.statusFetchedAt() > 0);
    }

    @Test
    void offlineSnapshotIsCachedForFiveSeconds() {
        server.stop(0);
        server = null;
        state.setStatusSnapshot(null);

        var first = status.fetchSnapshot();
        assertFalse(first.online(), "后端不可达 → 离线快照");
        var second = status.fetchSnapshot();
        assertSame(first, second, "同目标 5s 内复用离线缓存，不重复打后端");
    }

    @Test
    void markChatFinishedClearsBusyLocally() {
        status.fetchSnapshot();
        state.setPendingCallId(null);

        status.markChatFinished();

        var snap = state.statusSnapshot();
        assertFalse(snap.busy(), "本地先清 busy，避免 poller 刷新前误报运行中");
        assertEquals(0, snap.pendingHitl());
    }

    @Test
    void markChatFinishedInfersPendingWhenCallIdPresent() {
        status.fetchSnapshot();
        state.setPendingCallId("call-1");

        status.markChatFinished();

        assertTrue(state.statusSnapshot().pendingHitl() >= 1, "有待批卡 id 时至少 1");
    }

    @Test
    void pollerStartsAndStops() {
        assertFalse(state.statusPollerRunning());
        status.startPoller();
        assertTrue(state.statusPollerRunning());
        assertNotNull(state.statusPoller());

        status.stopPoller();
        assertFalse(state.statusPollerRunning());
        assertNull(state.statusPoller());
    }

    @Test
    void pollDiagnosisEventsPrintsAndAdvancesCursor() throws Exception {
        var out = new ByteArrayOutputStream();
        try (Terminal term = new DumbTerminal("t", "xterm-256color",
                new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8)) {
            status.pollDiagnosisEvents(term);
            term.flush();
        }
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("贵州茅台（600519） 诊断完成"), text);
        assertTrue(text.contains("BUY"), text);
        assertTrue(text.contains("82%"), text);
        assertTrue(text.contains("平安银行（000001） 诊断失败") && text.contains("boom"), text);
        assertEquals(7L, state.diagnosisEventCursor());
        String plain = text.replaceAll("\u001B\\[[0-9;]*m", "");
        assertTrue(plain.strip().endsWith("─"), "异步诊断通知后要有分割线: " + plain);
    }

    @Test
    void loadStatusPrintsToolCount() throws Exception {
        var out = new ByteArrayOutputStream();
        try (Terminal term = new DumbTerminal("t", "xterm-256color",
                new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8)) {
            status.loadStatus(term);
        }
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("connected · 2 abilities · 4 tools"), text);
        assertEquals(4, state.toolCount());
    }

    @Test
    void snapshotIncludesUnreadNotices() {
        noticesUnread.set(3);

        var snap = status.fetchSnapshot();

        assertEquals(3, snap.unreadNotices());
    }

    @Test
    void noticesFailureKeepsPreviousUnread() {
        noticesUnread.set(2);
        status.fetchSnapshot();
        assertEquals(2, state.statusSnapshot().unreadNotices());

        noticesFail = true;
        var snap = status.fetchSnapshot();

        assertEquals(2, snap.unreadNotices(), "通知接口失败保留上一快照值");
    }

    @Test
    void noSessionKeepsPreviousUnread() {
        noticesUnread.set(4);
        status.fetchSnapshot();
        state.setActiveSessionId("");
        var snap = status.fetchSnapshot();
        assertEquals(4, snap.unreadNotices(), "无会话不发请求，保留上一值");
    }
}
