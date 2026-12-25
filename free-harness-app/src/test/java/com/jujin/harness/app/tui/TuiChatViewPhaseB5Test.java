package com.jujin.harness.app.tui;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B5c-1 补充契约（TuiStreamEventTest 之外的边界）：
 * 事件分类大小写/非法 payload、delta/result 去重三态、折叠/展开/失败、审批回调次数与时序、
 * ERROR/USAGE 边界、TuiTerminal 输出与锁、SpinWaiter 停写、诊断 SSE 进度/结果。
 */
class TuiChatViewPhaseB5Test {

    private static String strip(String s) {
        return s.replaceAll("\u001b\\[[0-9;]*m", "");
    }

    private static String ev(String event, String payloadJson) {
        return "data: {\"event\":\"" + event + "\",\"payload\":" + payloadJson + "}\n";
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) n++;
        return n;
    }

    private static org.jline.terminal.Terminal dumb(ByteArrayOutputStream out)
        throws java.io.IOException {
        return new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8);
    }

    private static final class Counters {
        final AtomicInteger results = new AtomicInteger();
        final AtomicInteger approvals = new AtomicInteger();
        final List<String> types = new ArrayList<>();
        final List<Boolean> streamedFlags = new ArrayList<>();
    }

    /** 与 TuiMain 同形状接线：resultHandler → view.renderChat → approvalHandler。 */
    private static TuiChatView view(Counters c) {
        var state = new TuiSessionState();
        var ref = new AtomicReference<TuiChatView>();
        var view = new TuiChatView(new TuiApiClient("http://127.0.0.1:1"), state,
            (data, terminal, streamed) -> {
                c.results.incrementAndGet();
                c.types.add(String.valueOf(data.get("type")));
                c.streamedFlags.add(streamed);
                ref.get().renderChat(data, terminal, streamed);
            },
            (data, terminal) -> c.approvals.incrementAndGet());
        ref.set(view);
        return view;
    }

    @Test
    void eventClassificationHandlesTrimCaseAndUnknown() {
        assertEquals(TuiChatView.StreamEventKind.TEXT_DELTA,
            TuiChatView.classifyStreamEvent("  message.delta  "));
        assertEquals(TuiChatView.StreamEventKind.IGNORED,
            TuiChatView.classifyStreamEvent("MESSAGE.DELTA"), "大小写敏感（现状）");
        assertEquals(TuiChatView.StreamEventKind.IGNORED,
            TuiChatView.classifyStreamEvent(null));
        assertEquals(TuiChatView.StreamEventKind.IGNORED,
            TuiChatView.classifyStreamEvent("system.reset"));
        assertEquals(TuiChatView.StreamEventKind.IGNORED,
            TuiChatView.classifyStreamEvent("system.done"));
    }

    @Test
    void malformedAndEmptyPayloadsAreIgnored() throws Exception {
        var out = new ByteArrayOutputStream();
        var term = dumb(out);
        try {
            var counters = new Counters();
            var view = view(counters);
            String body = "not-data line\n"
                + "data:\n"
                + "data: {not-json\n"
                + ev("mystery", "{}");
            Map<String, Object> result = view.readChatStream(
                new BufferedReader(new StringReader(body)), term,
                new TuiChatView.SpinWaiter(term), false);
            assertNull(result);
            assertEquals(0, counters.results.get());
            assertEquals(0, counters.approvals.get());
        } finally {
            term.close();
        }
    }

    @Test
    void deltaAndResultDedupThreeStates() throws Exception {
        // 1) 完全一致 → 只渲染一次
        assertEquals(1, renderCount(
            ev("message.delta", "{\"index\":0,\"delta\":\"答\\n\"}")
                + ev("run.result", "{\"data\":{\"type\":\"TEXT\",\"text\":\"答\"}}"), "答"));

        // 2) 只有 result → 渲染一次
        assertEquals(1, renderCount(
            ev("run.result", "{\"data\":{\"type\":\"TEXT\",\"text\":\"只有结果\"}}"), "只有结果"));

        // 3) 部分 delta + 不同 result → 两者都出现（宁可重复不吞答）
        String mixed = render(
            ev("message.delta", "{\"index\":0,\"delta\":\"先查一下\"}")
                + ev("run.result", "{\"data\":{\"type\":\"TEXT\",\"text\":\"最终结论：持有\"}}"));
        assertTrue(mixed.contains("先查一下"), mixed);
        assertTrue(mixed.contains("最终结论：持有"), mixed);
    }

    @Test
    void toolFoldExpandAndFailure() throws Exception {
        String collapsed = render(
            ev("tool.start", "{\"index\":0,\"callId\":\"c0\",\"name\":\"get_quote\",\"args\":\"600519\"}")
                + ev("tool.end", "{\"index\":1,\"callId\":\"c0\",\"name\":\"get_quote\",\"result\":\"+1%\",\"elapsedMs\":10}")
                + ev("tool.start", "{\"index\":2,\"callId\":\"c1\",\"name\":\"web_search\",\"args\":\"减持\"}")
                + ev("tool.end", "{\"index\":3,\"callId\":\"c1\",\"name\":\"web_search\",\"result\":\"timeout\",\"elapsedMs\":20,\"isError\":true}")
                + ev("run.result", "{\"data\":{\"type\":\"TEXT\",\"text\":\"答\"}}"));
        assertTrue(collapsed.contains("本轮工具调用 2 次"), collapsed);
        assertTrue(collapsed.contains("get_quote ×1"), collapsed);
        assertTrue(collapsed.contains("web_search ×1"), collapsed);
        assertFalse(collapsed.contains("600519"), "折叠态不打印参数: " + collapsed);

        String expanded = renderWithTrace(true,
            ev("tool.start", "{\"index\":0,\"callId\":\"c0\",\"name\":\"web_search\",\"args\":\"x\"}")
                + ev("tool.end", "{\"index\":1,\"callId\":\"c0\",\"name\":\"web_search\",\"result\":\"timeout\",\"elapsedMs\":10,\"isError\":true}")
                + ev("run.result", "{\"data\":{\"type\":\"TEXT\",\"text\":\"答\"}}"));
        assertTrue(expanded.contains("🔧 web_search x"), expanded);
        assertTrue(expanded.contains("❌ timeout"), expanded);
        assertTrue(expanded.indexOf("🔧") < expanded.indexOf("↳"), "调用先于结果");
    }

    @Test
    void approvalCallbackFiresOnceAndNormalResultNeverApproval() throws Exception {
        var out = new ByteArrayOutputStream();
        var term = dumb(out);
        try {
            var counters = new Counters();
            var view = view(counters);
            String approval = ev("tool.start",
                    "{\"index\":0,\"callId\":\"c0\",\"name\":\"memory_write\",\"args\":\"x\"}")
                + ev("run.result",
                    "{\"data\":{\"type\":\"APPROVAL_REQUEST\",\"cards\":[]}}");
            view.readChatStream(new BufferedReader(new StringReader(approval)),
                term, new TuiChatView.SpinWaiter(term));
            assertEquals(1, counters.results.get());
            assertEquals(1, counters.approvals.get(), "APPROVAL_REQUEST 只回调一次");
            assertEquals(List.of("APPROVAL_REQUEST"), counters.types);

            String text = ev("run.result", "{\"data\":{\"type\":\"TEXT\",\"text\":\"普通回答\"}}");
            view.readChatStream(new BufferedReader(new StringReader(text)),
                term, new TuiChatView.SpinWaiter(term));
            assertEquals(2, counters.results.get());
            assertEquals(1, counters.approvals.get(), "普通 result 不得触发 approval 回调");
            assertEquals("TEXT", counters.types.get(1));
        } finally {
            term.close();
        }
    }

    @Test
    void approvalResumeMergesSummaryAndRendersBodyOnce() throws Exception {
        var out = new ByteArrayOutputStream();
        var term = dumb(out);
        try {
            var counters = new Counters();
            var view = view(counters);
            String first = ev("tool.start",
                    "{\"index\":0,\"callId\":\"c0\",\"name\":\"memory_search\",\"args\":\"p\"}")
                + ev("run.result", "{\"data\":{\"type\":\"APPROVAL_REQUEST\",\"cards\":[]}}");
            view.readChatStream(new BufferedReader(new StringReader(first)),
                term, new TuiChatView.SpinWaiter(term));

            String resumed = ev("tool.start",
                    "{\"index\":0,\"callId\":\"c0\",\"name\":\"memory_write\",\"args\":\"p\"}")
                + ev("message.delta", "{\"index\":1,\"delta\":\"已保存\"}")
                + ev("run.result", "{\"data\":{\"type\":\"TEXT\",\"text\":\"已保存\"}}");
            view.readChatStream(new BufferedReader(new StringReader(resumed)),
                term, new TuiChatView.SpinWaiter(term), true);
        } finally {
            term.close();
        }
        String text = strip(out.toString(StandardCharsets.UTF_8));
        assertEquals(1, count(text, "本轮工具调用"), "续跑前后只能有一条摘要: " + text);
        assertTrue(text.contains("本轮工具调用 2 次"), text);
        assertTrue(text.contains("memory_search ×1") && text.contains("memory_write ×1"), text);
        assertEquals(1, count(text, "已保存"));
    }

    @Test
    void errorConditionMappingAndMessageIndent() throws Exception {
        Map<String, String> expected = Map.of(
            "unauthorized", "鉴权失败（API Key 无效或过期）",
            "insufficient-balance", "余额不足，请充值后重试",
            "too-large", "请求体积超限",
            "rate-limited", "触发限流，请稍后重试",
            "server-busy", "服务繁忙，请稍后重试",
            "busy", "上一条消息还在处理中，请稍候或先停止",
            "network", "网络异常，请检查连接",
            "other", "请求失败",
            "mystery", "请求失败");
        for (var e : expected.entrySet()) {
            String text = render(ev("run.error",
                "{\"condition\":\"" + e.getKey() + "\",\"message\":\"详情\"}"));
            assertTrue(text.contains(e.getValue()), e.getKey() + " → " + text);
            assertTrue(text.contains("详情"), text);
        }
    }

    @Test
    void usageFormattingBoundaries() throws Exception {
        String withCache = render(ev("usage.update",
            "{\"prompt\":100,\"cacheHit\":50,\"completion\":20}"));
        assertTrue(withCache.contains("cache 50%"), withCache);
        assertTrue(withCache.contains("120 tok"), withCache);

        String noCache = render(ev("usage.update",
            "{\"prompt\":0,\"cacheHit\":0,\"completion\":5}"));
        assertFalse(noCache.contains("cache "), noCache);
        assertTrue(noCache.contains("5 tok"), noCache);

        String missing = render(ev("usage.update", "{}"));
        assertTrue(missing.contains("tok"), missing);
    }

    // ── TuiTerminal ────────────────────────────────────────────────

    @Test
    void terminalPrimitivesHeaderDividerAndLock() throws Exception {
        var out = new ByteArrayOutputStream();
        var term = dumb(out);
        try {
            TuiTerminal.println(term, "hello");
            TuiTerminal.print(term, "no-newline");
            TuiTerminal.dim(term, "dimmed");
            TuiTerminal.header(term, "标题");
            TuiTerminal.divider(term);

            var inner = new CountDownLatch(1);
            Runnable a = () -> {
                try {
                    inner.await();
                } catch (InterruptedException ignored) {
                }
                for (int i = 0; i < 30; i++) TuiTerminal.println(term, "A".repeat(200));
            };
            Runnable b = () -> {
                try {
                    inner.await();
                } catch (InterruptedException ignored) {
                }
                for (int i = 0; i < 30; i++) TuiTerminal.println(term, "B".repeat(200));
            };
            var t1 = Thread.ofVirtual().start(a);
            var t2 = Thread.ofVirtual().start(b);
            inner.countDown();
            t1.join(5_000);
            t2.join(5_000);
        } finally {
            term.close();
        }
        String raw = strip(out.toString(StandardCharsets.UTF_8));
        assertTrue(raw.contains("hello"), raw);
        assertTrue(raw.contains("no-newline"), raw);
        assertTrue(raw.contains("dimmed"), raw);
        assertTrue(raw.contains("  标题"), raw);
        assertTrue(raw.contains("─"), raw);

        long as = raw.lines().filter(l -> l.stripTrailing().equals("A".repeat(200))).count();
        long bs = raw.lines().filter(l -> l.stripTrailing().equals("B".repeat(200))).count();
        assertEquals(30, as, "并发写不得把 A 行劈开: " + as);
        assertEquals(30, bs, "并发写不得把 B 行劈开: " + bs);
        assertFalse(raw.lines().anyMatch(l -> l.contains("A") && l.contains("B")),
            "不同线程的行不得交叠");
    }

    @Test
    void spinWaiterStopClearsAndStopsWriting() throws Exception {
        var out = new ByteArrayOutputStream();
        var term = dumb(out);
        var waiter = new TuiChatView.SpinWaiter(term);
        try {
            waiter.start("等待模型响应");
            Thread.sleep(150);
            waiter.stop();
            assertFalse(waiter.isRunning());

            String afterStop = out.toString(StandardCharsets.UTF_8);
            assertTrue(afterStop.endsWith("\r\u001b[2K"), "stop 必须清掉原地行: " + afterStop);
            int size = out.size();
            Thread.sleep(150);
            assertEquals(size, out.size(), "stop 后不得再有 spinner 写入");
        } finally {
            term.close();
        }
    }

    // ── 诊断 SSE ──────────────────────────────────────────────────

    @Test
    void diagnosisProgressToolDoneErrorAndResult() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String body = "data: {\"node\":\"manager\",\"status\":\"running\",\"progress\":\"10\",\"label\":\"研究总监\"}\n"
            + "data: {\"node\":\"tool\",\"status\":\"running\",\"tool\":\"get_quote\",\"argsSummary\":\"600519\"}\n"
            + "data: {\"node\":\"ask_news\",\"status\":\"done\",\"progress\":\"100\",\"label\":\"新闻\",\"extra\":{\"summary\":\"事件已核验\"}}\n"
            + "data: {\"node\":\"pm\",\"status\":\"error\",\"label\":\"终审\",\"message\":\"boom\"}\n"
            + "data: {\"status\":\"result\",\"extra\":{\"tickerName\":\"贵州茅台\",\"decision\":\"买入\",\"confidence\":75,\"position\":20,\"keyFactor\":\"批价回升\",\"investmentPlan\":\"分批建仓，165 元以下止损\",\"degraded\":false}}\n";
        server.createContext("/diag", ex -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        var out = new ByteArrayOutputStream();
        var term = dumb(out);
        try {
            var view = new TuiChatView(
                new TuiApiClient("http://127.0.0.1:" + server.getAddress().getPort()),
                new TuiSessionState(), (d, t, s) -> { }, (d, t) -> { });
            view.streamSSE("/diag", term);
            term.writer().flush();   // renderResult 走裸 writer：测试侧显式冲刷
        } finally {
            term.close();
            server.stop(0);
        }
        String text = strip(out.toString(StandardCharsets.UTF_8)).replace("\r", "\n");
        assertTrue(text.contains("研究总监"), text);
        assertTrue(text.contains("工具调用 1"), "tool running 计数: " + text);
        assertTrue(text.contains("✓ 新闻"), text);
        assertTrue(text.contains("✗ 终审 — boom"), text);
        assertTrue(text.contains("诊断结论"), text);
        assertTrue(text.contains("贵州茅台"), text);
        assertTrue(text.contains("买入"), text);
        assertTrue(text.contains("75%") && text.contains("20%"), text);
        assertTrue(text.contains("批价回升"), text);
        assertTrue(text.contains("投资计划") && text.contains("分批建仓，165 元以下止损"),
            "完整诊断实时结果必须保留投资计划（旧版 renderResult 会显示）: " + text);
        assertFalse(text.contains("事件已核验"), "节点完成只更新 live 行，不能永久刷历史摘要: " + text);
    }

    // ── helpers ───────────────────────────────────────────────────

    private static String render(String body) throws Exception {
        var out = new ByteArrayOutputStream();
        var term = dumb(out);
        try {
            var counters = new Counters();
            var view = view(counters);
            view.readChatStream(new BufferedReader(new StringReader(body)), term,
                new TuiChatView.SpinWaiter(term));
        } finally {
            term.close();
        }
        return strip(out.toString(StandardCharsets.UTF_8));
    }

    /** render 需要 trace 开关时单独构造 view，避免动全局 state。 */
    private static String renderWithTrace(boolean traceExpanded, String body) throws Exception {
        var out = new ByteArrayOutputStream();
        var term = dumb(out);
        try {
            var state = new TuiSessionState();
            state.setTraceExpanded(traceExpanded);
            var view = new TuiChatView(new TuiApiClient("http://127.0.0.1:1"), state,
                (data, t, streamed) -> { }, (data, t) -> { });
            view.readChatStream(new BufferedReader(new StringReader(body)), term,
                new TuiChatView.SpinWaiter(term));
        } finally {
            term.close();
        }
        return strip(out.toString(StandardCharsets.UTF_8));
    }

    private static int renderCount(String body, String needle) throws Exception {
        return count(render(body), needle);
    }
}
