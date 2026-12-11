package com.jujin.harness.app.tui;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.jline.reader.LineReader;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B5c-2 补充契约（TuiApprovalTest 之外的边界）：
 * 动作/卡片兼容边界、alwaysAsk 硬闸（applyToAll/perCard）、partial/complete/quit/edit、
 * submitDecision 的 SSE/旧 JSON/错误分支、decisionStreamRendered 防重复渲染、嵌套保护、TuiMain 委托。
 */
class TuiApprovalPhaseB5Test {

    private static String strip(String s) {
        return s.replaceAll("\u001b\\[[0-9;]*m", "");
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) n++;
        return n;
    }

    private record Resp(int status, String contentType, String body) { }

    private static final Resp JSON_TEXT = new Resp(200, "application/json",
        "{\"type\":\"TEXT\",\"text\":\"已恢复\"}");
    private static final Resp JSON_APPROVAL = new Resp(200, "application/json",
        "{\"type\":\"APPROVAL_REQUEST\",\"sessionId\":\"s1\",\"cards\":["
            + "{\"callId\":\"c2\",\"toolName\":\"w2\",\"title\":\"写二\",\"argsJson\":\"{}\"}]}");

    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final TuiApiClient api;
        final TuiSessionState state = new TuiSessionState();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final org.jline.terminal.Terminal term;
        final List<String> requestBodies = new ArrayList<>();
        final Deque<Resp> responses = new ArrayDeque<>();
        final AtomicInteger renderChatCalls = new AtomicInteger();
        final TuiChatView chatView;
        final TuiApprovalView approvals;
        final AtomicReference<TuiChatView> chatRef = new AtomicReference<>();

        Fixture() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/chat/hitl/respond", ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                synchronized (requestBodies) {
                    requestBodies.add(body);
                }
                Resp resp = responses.isEmpty() ? JSON_TEXT : responses.poll();
                if (resp.contentType() != null) {
                    ex.getResponseHeaders().add("Content-Type", resp.contentType());
                }
                byte[] bytes = resp.body().getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(resp.status(), bytes.length == 0 ? -1 : bytes.length);
                if (bytes.length > 0) ex.getResponseBody().write(bytes);
                ex.close();
            });
            server.start();
            api = new TuiApiClient("http://127.0.0.1:" + server.getAddress().getPort());
            term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
                new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8);
            chatView = new TuiChatView(api, state, (data, t, streamed) -> {
                renderChatCalls.incrementAndGet();
                chatRef.get().renderChat(data, t, streamed);
            });
            chatRef.set(chatView);
            approvals = new TuiApprovalView(api, state);
            approvals.setChatView(chatView);
            chatView.setApprovalHandler(approvals::renderApproval);
        }

        void reader(String... lines) {
            approvals.setReader(scriptedReader(lines));
        }

        String output() {
            return strip(out.toString(StandardCharsets.UTF_8));
        }

        @Override public void close() throws Exception {
            term.close();
            server.stop(0);
        }
    }

    private static LineReader scriptedReader(String... lines) {
        Deque<String> queue = new ArrayDeque<>(List.of(lines));
        return (LineReader) Proxy.newProxyInstance(
            LineReader.class.getClassLoader(), new Class<?>[]{LineReader.class},
            (proxy, method, args) -> {
                if (method.getName().equals("readLine")) {
                    return queue.isEmpty() ? null : queue.poll();
                }
                if (method.getName().equals("toString")) return "scripted-reader";
                if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                if (method.getName().equals("equals")) return proxy == args[0];
                return defaultValue(method.getReturnType());
            });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == char.class) return '\0';
        return 0;
    }

    private static Map<String, Object> card(String callId, String tool, boolean alwaysAsk) {
        return Map.of("callId", callId, "toolName", tool, "title", tool,
            "summary", "k=v", "argsJson", "{\"k\":\"v\"}", "reason", "r",
            "alwaysAsk", alwaysAsk);
    }

    // ── 纯逻辑边界 ────────────────────────────────────────────────

    @Test
    void actionAndCardCompatibilityGaps() {
        assertEquals("approve", TuiApprovalView.approvalActionOf("approve!"));
        assertEquals("reject", TuiApprovalView.approvalActionOf("  X "));
        assertEquals("quit", TuiApprovalView.approvalActionOf("Later"));
        assertNull(TuiApprovalView.approvalActionOf(null));

        var onlyToolCallId = Map.<String, Object>of("toolCallId", "c9",
            "toolName", "w", "toolArgsJson", "{}");
        assertEquals("c9", TuiApprovalView.callOf(onlyToolCallId), "callId 缺失回退 toolCallId");

        var both = Map.<String, Object>of("callId", "new", "toolCallId", "old");
        assertEquals("new", TuiApprovalView.callOf(both), "callId 优先");

        assertTrue(TuiApprovalView.alwaysAsk(Map.of("alwaysAsk", "TRUE")));
        assertTrue(TuiApprovalView.alwaysAsk(Map.of("alwaysAsk", true)));
        assertFalse(TuiApprovalView.alwaysAsk(Map.of("alwaysAsk", "false")));
        assertFalse(TuiApprovalView.alwaysAsk(Map.of("alwaysAsk", 1)));

        var legacy = Map.<String, Object>of("type", "APPROVAL_REQUEST",
            "sessionId", "s1", "toolCallId", "c1", "toolName", "memory_write",
            "toolArgsJson", "{\"k\":\"v\"}");
        var fallback = TuiApprovalView.approvalCards(legacy);
        assertEquals(1, fallback.size());
        assertEquals("memory_write", TuiApprovalView.toolOf(fallback.get(0)));
        assertEquals("{\"k\":\"v\"}", fallback.get(0).get("summary"));

        var badCards = Map.<String, Object>of("type", "APPROVAL_REQUEST",
            "cards", List.of("x", 1), "toolCallId", "c2", "toolName", "w2");
        assertEquals(1, TuiApprovalView.approvalCards(badCards).size(),
            "cards 全是非 Map 时回退 legacy");
        assertTrue(TuiApprovalView.approvalCards(Map.of("type", "APPROVAL_REQUEST",
            "cards", List.of())).isEmpty());
    }

    // ── applyToAll / alwaysAsk 硬闸 ───────────────────────────────

    @Test
    void applyToAllRememberIsDowngradedForAlwaysAsk() throws Exception {
        try (var f = new Fixture()) {
            f.reader("a");
            f.responses.add(JSON_APPROVAL);
            f.responses.add(JSON_TEXT);
            f.approvals.renderApproval(Map.of("type", "APPROVAL_REQUEST", "sessionId", "s1",
                "cards", List.of(card("c1", "backfill_data", true), card("c2", "memory_write", false))),
                f.term);

            assertEquals(2, f.requestBodies.size());
            var first = Json(f.requestBodies.get(0));
            assertEquals("approve", first.get("decision"));
            assertNull(first.get("remember"), "alwaysAsk 卡不得带 remember");
            assertEquals("c1", first.get("toolCallId"));
            var second = Json(f.requestBodies.get(1));
            assertEquals(Boolean.TRUE, second.get("remember"), "普通卡 remember=true");
            assertEquals("c2", second.get("toolCallId"));
            assertTrue(f.output().contains("不支持总是允许"), f.output());
        }
    }

    @Test
    void perCardEditAppliesOnlyToItsCardAndQuitMarksPending() throws Exception {
        try (var f = new Fixture()) {
            f.reader("i", "e", "{\"k\":\"v2\"}", "y", "q");
            f.responses.add(JSON_APPROVAL);
            f.approvals.renderApproval(Map.of("type", "APPROVAL_REQUEST", "sessionId", "s1",
                "cards", List.of(card("c1", "memory_write", false), card("c2", "memory_write", false))),
                f.term);

            assertEquals(1, f.requestBodies.size(), "第二卡 quit 后不得再提交");
            var body = Json(f.requestBodies.get(0));
            assertEquals("c1", body.get("toolCallId"));
            assertEquals("approve", body.get("decision"));
            assertEquals(Map.of("k", "v2"), body.get("modifiedArgs"));
            // 现状：markPending 用本批 cards 的首张（可能是已决策卡）；仅钉住不为空与会话，
            // “quick reply 是否指向下一张未决卡”作为观察上报，不把现状写成正确契约。
            assertNotNull(f.state.pendingCallId());
            assertEquals("s1", f.state.pendingSessionId());
            assertTrue(f.output().contains("参数已修改"), f.output());
            assertTrue(f.output().contains("审批已挂起"), f.output());
        }
    }

    @Test
    void invalidEditJsonDoesNotChangeArgs() throws Exception {
        try (var f = new Fixture()) {
            f.reader("i", "e", "not-json", "y");
            f.responses.add(JSON_TEXT);
            f.approvals.renderApproval(Map.of("type", "APPROVAL_REQUEST", "sessionId", "s1",
                "cards", List.of(card("c1", "memory_write", false))), f.term);

            var body = Json(f.requestBodies.get(0));
            assertNull(body.get("modifiedArgs"), "非法 JSON 不得进入 modifiedArgs");
            assertTrue(f.output().contains("解析失败")
                || f.output().contains("参数必须是 JSON 对象"), f.output());
        }
    }

    // ── submitDecision：SSE / 旧 JSON / 错误 / 防重复渲染 ──────────

    @Test
    void sseResumeRendersOnceAndSetsDecisionStreamRendered() throws Exception {
        try (var f = new Fixture()) {
            f.reader("y");
            f.responses.add(new Resp(200, "text/event-stream",
                "data: {\"event\":\"run.result\",\"payload\":{\"data\":{\"type\":\"TEXT\",\"text\":\"恢复答案\"}}}\n"));
            f.approvals.renderApproval(Map.of("type", "APPROVAL_REQUEST", "sessionId", "s1",
                "cards", List.of(card("c1", "memory_write", false))), f.term);

            assertEquals(1, f.renderChatCalls.get(), "SSE 已渲染，finish 不得重复 renderChat");
            assertTrue(f.state.decisionStreamRendered());
            assertEquals(1, count(f.output(), "恢复答案"));
            assertNull(f.state.pendingCallId());
            assertEquals(1, count(f.output(), "需要批准"), "审批卡只渲染一次");
        }
    }

    @Test
    void legacyJsonResumeLetsCallerRenderOnce() throws Exception {
        try (var f = new Fixture()) {
            f.reader("y");
            f.responses.add(new Resp(200, "application/json",
                "{\"type\":\"TEXT\",\"text\":\"旧后端答案\"}"));
            f.approvals.renderApproval(Map.of("type", "APPROVAL_REQUEST", "sessionId", "s1",
                "cards", List.of(card("c1", "memory_write", false))), f.term);

            assertFalse(f.state.decisionStreamRendered(), "旧 JSON 路径不置 rendered");
            assertEquals(0, f.renderChatCalls.get(), "旧 JSON 由 finishApproval 直接 renderChat");
            assertEquals(1, count(f.output(), "旧后端答案"));
        }
    }

    @Test
    void submitDecisionErrorBranches() throws Exception {
        record Case(Resp resp, String expected) { }
        List<Case> cases = List.of(
            new Case(new Resp(500, "application/json", "boom"), "HTTP 500"),
            new Case(new Resp(200, "application/json", ""), "没有返回内容"),
            new Case(new Resp(200, "application/json", "not-json"), "无法解析"));
        for (Case c : cases) {
            try (var f = new Fixture()) {
                f.reader("y");
                f.responses.add(c.resp());
                f.approvals.renderApproval(Map.of("type", "APPROVAL_REQUEST", "sessionId", "s1",
                    "cards", List.of(card("c1", "memory_write", false))), f.term);
                assertTrue(f.output().contains(c.expected()),
                    c.expected() + " not in " + f.output());
            }
        }
    }

    @Test
    void nestedApprovalDepthIsGuarded() throws Exception {
        try (var f = new Fixture()) {
            f.reader("y", "y", "y", "y", "y", "y", "y");
            for (int i = 0; i < 8; i++) f.responses.add(JSON_APPROVAL);
            f.approvals.renderApproval(Map.of("type", "APPROVAL_REQUEST", "sessionId", "s1",
                "cards", List.of(card("c1", "memory_write", false))), f.term);

            assertTrue(f.output().contains("审批嵌套过深"), f.output());
            assertTrue(f.state.pendingCallId() != null, "超深后必须挂起等待 /approvals");
            assertTrue(f.requestBodies.size() <= 6, "不得无限递归提交: " + f.requestBodies.size());
        }
    }

    @Test
    void respondPendingQuickPathAndQuit() throws Exception {
        try (var f = new Fixture()) {
            f.state.setPendingCallId("c1");
            f.state.setPendingSessionId("s1");
            f.responses.add(new Resp(200, "application/json",
                "{\"type\":\"TEXT\",\"text\":\"快速恢复\"}"));
            f.approvals.respondPending("s", f.term);

            var body = Json(f.requestBodies.get(0));
            assertEquals("skip", body.get("decision"));
            assertEquals("用户选择跳过", body.get("comment"));
            assertNull(f.state.pendingCallId(), "完成后清 pending");
            assertEquals(1, count(f.output(), "快速恢复"));

            int before = f.requestBodies.size();
            f.state.setPendingCallId("c1");
            f.approvals.respondPending("q", f.term);
            assertEquals(before, f.requestBodies.size(), "quit 不得提交");
            assertEquals("c1", f.state.pendingCallId());
        }
    }

    // ── TuiMain 委托 ──────────────────────────────────────────────

    @Test
    void tuiMainDelegatesApprovalToView() throws Exception {
        var fields = java.util.Arrays.stream(TuiMain.class.getDeclaredFields()).toList();
        assertTrue(fields.stream().anyMatch(f -> f.getType() == TuiApprovalView.class),
            "TuiMain 必须持有 TuiApprovalView");
        for (String method : List.of("approvalFlow", "applyToAll", "applyPerCard",
            "submitDecision", "renderApproval")) {
            assertFalse(java.util.Arrays.stream(TuiMain.class.getDeclaredMethods())
                    .anyMatch(m -> m.getName().equals(method)),
                "审批方法必须已移出 TuiMain: " + method);
        }

        try (var f = new Fixture()) {
            var tui = new TuiMain("http://127.0.0.1:1");
            var approvalsField = TuiMain.class.getDeclaredField("approvals");
            approvalsField.setAccessible(true);
            assertEquals(TuiApprovalView.class, approvalsField.get(tui).getClass());
            var chatField = TuiMain.class.getDeclaredField("chatView");
            chatField.setAccessible(true);
            assertEquals(TuiChatView.class, chatField.get(tui).getClass());
        }
    }

    private static Map<String, Object> Json(String raw) {
        return TuiMain.Json.parse(raw);
    }
}
