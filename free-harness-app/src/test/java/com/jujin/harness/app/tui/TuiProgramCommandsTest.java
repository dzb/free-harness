package com.jujin.harness.app.tui;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** /notices：列表不自动已读、read/clear、空箱与 HTTP 失败不打断 REPL。 */
class TuiProgramCommandsTest {

    private HttpServer server;
    private TuiSessionState state;
    private TuiProgramCommands commands;
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> listBody = new AtomicReference<>();

    @BeforeEach
    void start() throws Exception {
        state = new TuiSessionState();
        state.setActiveSessionId("sess-1");
        state.setActiveAccountId("default");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        long now = System.currentTimeMillis();
        listBody.set("{\"sessionId\":\"sess-1\",\"unread\":1,\"notices\":["
            + "{\"id\":\"pn-1\",\"sessionId\":\"sess-1\",\"source\":\"subagent\","
            + "\"taskId\":\"t1\",\"status\":\"success\",\"title\":\"子代理任务完成\","
            + "\"summary\":\"结论第一行\\n第二行\",\"createdAt\":" + (now - 60_000) + ","
            + "\"readAt\":0}]}");
        server.createContext("/api/program/notices", ex -> {
            if ("DELETE".equals(ex.getRequestMethod())) {
                respond(ex, "{\"sessionId\":\"sess-1\",\"cleared\":1}");
                return;
            }
            respond(ex, listBody.get());
        });
        server.createContext("/api/program/notices/read", ex -> {
            lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(ex, "{\"sessionId\":\"sess-1\",\"updated\":1}");
        });
        server.start();
        commands = new TuiProgramCommands(
            new TuiApiClient("http://127.0.0.1:" + server.getAddress().getPort()), state);
    }

    @AfterEach
    void stop() {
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

    private String run(String... args) throws Exception {
        var out = new ByteArrayOutputStream();
        try (Terminal term = new DumbTerminal("t", "xterm-256color",
                new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8)) {
            String[] parts = String.join(" ", args).split("\\s+", 4);
            commands.handle(parts, term);
            term.flush();
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void listShowsUnreadCountStatusAndSummaryFirstLine() throws Exception {
        String text = run("/notices");

        assertTrue(text.contains("📥 程序通知"), text);
        assertTrue(text.contains("未读 1 / 共 1"), text);
        assertTrue(text.contains("子代理任务完成"), text);
        assertTrue(text.contains("1 分钟前"), text);
        assertTrue(text.contains("结论第一行"), text);
        assertFalse(text.contains("第二行"), "摘要只显示首行");
        assertTrue(text.contains("#pn-1"), text);
    }

    @Test
    void readAllSendsNoNoticeId() throws Exception {
        String text = run("/notices", "read");

        assertTrue(text.contains("已读 1 条"), text);
        assertFalse(lastBody.get().contains("noticeId"), lastBody.get());
        assertTrue(lastBody.get().contains("\"sessionId\""), lastBody.get());
    }

    @Test
    void readSingleSendsNoticeId() throws Exception {
        String text = run("/notices", "read", "pn-1");

        assertTrue(text.contains("已读 1 条"), text);
        assertTrue(lastBody.get().contains("\"noticeId\":\"pn-1\""), lastBody.get());
    }

    @Test
    void clearReportsCleared() throws Exception {
        String text = run("/notices", "clear");

        assertTrue(text.contains("已清除"), text);
        assertTrue(text.contains("cleared=1"), text);
    }

    @Test
    void emptyInboxAndNoSessionAreFriendly() throws Exception {
        listBody.set("{\"sessionId\":\"sess-1\",\"unread\":0,\"notices\":[]}");
        assertTrue(run("/notices").contains("没有程序通知"));

        state.setActiveSessionId("");
        assertTrue(run("/notices").contains("尚未建立会话"));
        assertTrue(run("/notices", "read").contains("尚未建立会话"));
        assertTrue(run("/notices", "clear").contains("尚未建立会话"));
    }

    @Test
    void httpFailureDoesNotThrow() throws Exception {
        server.stop(0);
        server = null;

        String list = run("/notices");
        String read = run("/notices", "read");
        String clear = run("/notices", "clear");

        assertTrue(list.contains("HTTP") || list.contains("failed") || list.contains("refused")
            || !list.isBlank(), list);
        assertTrue(read.contains("HTTP") || read.contains("failed") || read.contains("refused")
            || !read.isBlank(), read);
        assertTrue(clear.contains("HTTP") || clear.contains("failed") || clear.contains("refused")
            || !clear.isBlank(), clear);
    }
}
