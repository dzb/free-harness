package com.jujin.harness.app.tui;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.lang.reflect.Modifier;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B5a 补充契约（开发者 TuiApiClientTest/TuiSessionStateTest 之外的边界）：
 * 200 非法 JSON 回落空 Map、admin token 优先级/全请求头、baseUrl 单尾斜杠语义、
 * GET 超时、volatile 字段、附件清空、turn/deferred 计数隔离、TuiMain 不再直持 HTTP。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class TuiApiStatePhaseB5Test {

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> authHeader = new AtomicReference<>();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", ex -> {
            authHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            respond(ex, 200, "hello");
        });
        server.createContext("/echo", ex -> {
            authHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            respond(ex, 200, raw);
        });
        server.createContext("/healthz", ex -> {
            authHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            respond(ex, 200, "");
        });
        server.createContext("/health500", ex -> respond(ex, 500, "nope"));
        server.createContext("/not-json", ex -> respond(ex, 200, "this is not json"));
        server.createContext("/slow", ex -> {
            try {
                Thread.sleep(1_500);
            } catch (InterruptedException ignored) {
            }
            respond(ex, 200, "late");
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        System.clearProperty("HARNESS_ADMIN_TOKEN");
        if (server != null) server.stop(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body)
        throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) ex.getResponseBody().write(bytes);
        ex.close();
    }

    // ── TuiApiClient ───────────────────────────────────────────────

    @Test
    void invalidJsonOn200ReturnsEmptyMap() throws Exception {
        var client = new TuiApiClient(baseUrl);
        var result = client.postJson("/not-json", Map.of("a", 1));
        assertNotNull(result);
        assertTrue(result.isEmpty(), "200 但非法 JSON 必须回落空 Map，而不是抛异常");
    }

    @Test
    void adminTokenFromSyspropIsStrippedAndSentEverywhere() throws Exception {
        System.setProperty("HARNESS_ADMIN_TOKEN", "  tok-1  ");
        var client = new TuiApiClient(baseUrl);

        assertEquals("hello", client.getRaw("/ok"));
        assertEquals("Bearer tok-1", authHeader.get(), "GET 必须带 token（strip 后）");

        assertTrue(client.healthCheck());
        assertEquals("Bearer tok-1", authHeader.get(), "healthz 也必须带 token");

        client.postJson("/echo", Map.of("a", 1));
        assertEquals("Bearer tok-1", authHeader.get(), "POST 也必须带 token");

        System.clearProperty("HARNESS_ADMIN_TOKEN");
        var anonymous = new TuiApiClient(baseUrl);
        assertTrue(anonymous.healthCheck());
        assertNull(authHeader.get(), "无 token 时不带 Authorization");
    }

    @Test
    void baseUrlRemovesExactlyOneTrailingSlash() {
        assertEquals("http://h:p", new TuiApiClient("http://h:p/").baseUrl());
        assertEquals("http://h:p/", new TuiApiClient("http://h:p//").baseUrl(),
            "现状只去一个尾斜杠——钉住，避免静默变更");
        assertEquals("http://h:p", new TuiApiClient("http://h:p").baseUrl());
    }

    @Test
    void getTimeoutFailsFastInsteadOfWaiting() {
        var client = new TuiApiClient(baseUrl);
        long start = System.nanoTime();
        assertThrows(Exception.class, () -> client.getRaw("/slow", 1),
            "1s 超时必须抛错，不能等到 60s");
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMs < 5_000, "超时应快速返回，实际 " + elapsedMs + "ms");
    }

    @Test
    void healthCheckFalseOnNon200() throws Exception {
        var bad = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bad.createContext("/healthz", ex -> respond(ex, 500, "nope"));
        bad.start();
        try {
            var client = new TuiApiClient(
                "http://127.0.0.1:" + bad.getAddress().getPort());
            assertFalse(client.healthCheck(), "非 200 必须视为未就绪");
        } finally {
            bad.stop(0);
        }
    }

    // ── TuiSessionState ────────────────────────────────────────────

    @Test
    void statusFieldsAreVolatile() throws Exception {
        for (String name : List.of("statusSnapshot", "statusFetchedAt", "statusSession",
            "statusAccount", "statusPollerRunning", "statusPoller")) {
            var field = TuiSessionState.class.getDeclaredField(name);
            assertTrue(Modifier.isVolatile(field.getModifiers()),
                name + " 必须 volatile（后台 poller 写、命令线程读）");
        }
    }

    @Test
    void pendingAttachmentsClearAndReuseLiveList() {
        var s = new TuiSessionState();
        var live = s.pendingAttachments();
        live.add(Map.of("id", "a-1", "name", "a.txt"));
        live.add(Map.of("id", "a-2", "name", "b.pdf"));
        assertEquals(2, live.size());

        s.pendingAttachments().clear();
        assertTrue(s.pendingAttachments().isEmpty());
        s.pendingAttachments().clear();   // 幂等
        s.pendingAttachments().add(Map.of("id", "a-3", "name", "c.png"));
        assertEquals(1, s.pendingAttachments().size());
        assertSame(live, s.pendingAttachments(), "getter 保持活引用语义");
    }

    @Test
    void turnAndDeferredCountersAreIndependent() {
        var s = new TuiSessionState();
        s.addToolCount(10);
        s.addTurnToolCount(3);
        s.turnToolCounts().merge("get_quote", 2, Integer::sum);
        s.setDeferredToolCount(4);
        s.deferredToolCounts().put("get_kline", 1);

        assertEquals(10, s.toolCount(), "全局计数不受 turn 影响");
        assertEquals(3, s.turnToolCount());
        assertEquals(4, s.deferredToolCount());

        s.turnToolCounts().clear();
        s.setTurnToolCount(0);
        assertTrue(s.turnToolCounts().isEmpty());
        assertEquals(4, s.deferredToolCount(), "清 turn 不影响 deferred");
        assertEquals(1, s.deferredToolCounts().get("get_kline"));

        s.deferredToolCounts().putAll(Map.of("get_quote", 5));
        assertEquals(5, s.deferredToolCounts().get("get_quote"));
        assertEquals(1, s.deferredToolCounts().get("get_kline"), "putAll 是追加/覆盖而非清空");
    }

    @Test
    void statusPollerAndSnapshotLifecycle() {
        var s = new TuiSessionState();
        assertFalse(s.statusPollerRunning());
        assertNull(s.statusPoller());

        var poller = Thread.ofVirtual().unstarted(() -> { });
        s.setStatusPoller(poller);
        s.setStatusPollerRunning(true);
        s.setStatusSession("sess-1");
        s.setStatusAccount("acc-1");
        s.setStatusFetchedAt(123L);
        var first = new TuiStatusLine.Snapshot(true, "default", "sess-1", false,
            0, 0, 0, "idle", 0);
        s.setStatusSnapshot(first);
        assertSame(first, s.statusSnapshot());
        assertTrue(s.statusPollerRunning());

        var second = new TuiStatusLine.Snapshot(false, "default", "sess-1", true,
            1, 1, 1, "running", 0);
        s.setStatusSnapshot(second);
        assertSame(second, s.statusSnapshot(), "快照整体覆盖，不合并");
        s.setStatusPollerRunning(false);
        s.setStatusPoller(null);
        assertFalse(s.statusPollerRunning());
        assertNull(s.statusPoller());
    }

    @Test
    void approvalAndDiagnosisStateDoNotLeak() {
        var s = new TuiSessionState();
        s.setPendingCallId("call-1");
        s.setPendingSessionId("sess-1");
        s.setDecisionStreamRendered(true);
        s.setDiagnosisEventCursor(42L);

        assertEquals("call-1", s.pendingCallId());
        assertEquals("sess-1", s.pendingSessionId());
        assertTrue(s.decisionStreamRendered());
        assertEquals(42L, s.diagnosisEventCursor());

        s.setPendingCallId(null);
        s.setPendingSessionId(null);
        s.setDecisionStreamRendered(false);
        assertNull(s.pendingCallId());
        assertNull(s.pendingSessionId());
        assertFalse(s.decisionStreamRendered());
        assertEquals(42L, s.diagnosisEventCursor(), "清审批态不影响诊断游标");
    }

    // ── TuiMain 不再直持 HTTP ─────────────────────────────────────

    @Test
    void tuiMainDelegatesHttpToApiClientAndState() throws Exception {
        var fields = Arrays.stream(TuiMain.class.getDeclaredFields()).toList();
        assertTrue(fields.stream().anyMatch(f -> f.getType() == TuiApiClient.class),
            "TuiMain 必须持有 TuiApiClient");
        assertTrue(fields.stream().anyMatch(f -> f.getType() == TuiSessionState.class),
            "TuiMain 必须持有 TuiSessionState");
        assertFalse(fields.stream().anyMatch(f -> HttpClient.class.isAssignableFrom(f.getType())),
            "TuiMain 不得再直接持有 HttpClient");
        for (String banned : List.of("http", "baseUrl", "adminToken")) {
            assertFalse(fields.stream().anyMatch(f -> f.getName().equals(banned)),
                "TuiMain 不得保留字段 " + banned);
        }
        for (String method : List.of("getRaw", "postJson", "postJsonRaw", "healthCheck")) {
            assertFalse(Arrays.stream(TuiMain.class.getDeclaredMethods())
                    .anyMatch(m -> m.getName().equals(method)),
                "HTTP 方法必须已移出 TuiMain: " + method);
        }

        var tui = new TuiMain(baseUrl + "/");   // 构造不触网
        var apiField = TuiMain.class.getDeclaredField("api");
        apiField.setAccessible(true);
        assertEquals(baseUrl, ((TuiApiClient) apiField.get(tui)).baseUrl(),
            "TuiMain 构造必须把 baseUrl 交给 client 归一");

        tui.setTraceExpanded(true);
        var stateField = TuiMain.class.getDeclaredField("state");
        stateField.setAccessible(true);
        assertTrue(((TuiSessionState) stateField.get(tui)).traceExpanded(),
            "TuiMain.setTraceExpanded 必须委托 state");
    }
}
