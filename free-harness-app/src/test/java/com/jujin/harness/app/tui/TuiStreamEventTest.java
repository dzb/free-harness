package com.jujin.harness.app.tui;

import com.jujin.harness.app.tui.TuiChatView.StreamEventKind;
import org.junit.jupiter.api.Test;

import static com.jujin.harness.app.tui.TuiChatView.classifyStreamEvent;
import static com.jujin.harness.app.tui.TuiChatView.formatElapsed;
import static org.junit.jupiter.api.Assertions.*;

/** TUI 直接消费 SAEP 事件；旧 status 协议已移除。 */
class TuiStreamEventTest {

    private static String ev(String event, String payloadJson) {
        return "{\"event\":\"" + event + "\",\"payload\":" + payloadJson + "}";
    }

    /** 测试视图：结果走 ChatView.renderChat（同 TuiMain 回调），审批卡回调空实现。 */
    private static TuiChatView view(boolean traceExpanded) {
        var state = new TuiSessionState();
        state.setTraceExpanded(traceExpanded);
        var holder = new TuiChatView[1];
        var chatView = new TuiChatView(new TuiApiClient("http://localhost"), state,
            (data, terminal, streamed) -> holder[0].renderChat(data, terminal, streamed),
            (data, terminal) -> { });
        holder[0] = chatView;
        return chatView;
    }

    @Test
    void saepEventsMapToSemantics() {
        assertEquals(StreamEventKind.START, classifyStreamEvent("system.start"));
        assertEquals(StreamEventKind.TEXT_BLOCK, classifyStreamEvent("message.start"));
        assertEquals(StreamEventKind.TEXT_DELTA, classifyStreamEvent("message.delta"));
        assertEquals(StreamEventKind.TOOL_USE, classifyStreamEvent("tool.start"));
        assertEquals(StreamEventKind.TOOL_RESULT, classifyStreamEvent("tool.end"));
        assertEquals(StreamEventKind.USAGE, classifyStreamEvent("usage.update"));
        assertEquals(StreamEventKind.RESULT, classifyStreamEvent("run.result"));
        assertEquals(StreamEventKind.ERROR, classifyStreamEvent("run.error"));
    }

    @Test
    void unknownEventsAreIgnoredNotThrown() {
        assertEquals(StreamEventKind.IGNORED, classifyStreamEvent("mystery"));
        assertEquals(StreamEventKind.IGNORED, classifyStreamEvent("system.reset"));
        assertEquals(StreamEventKind.IGNORED, classifyStreamEvent("system.done"));
        assertEquals(StreamEventKind.IGNORED, classifyStreamEvent(null));
        assertEquals(StreamEventKind.IGNORED, classifyStreamEvent(""));
        assertEquals(StreamEventKind.TEXT_DELTA, classifyStreamEvent(" message.delta "));
    }

    @Test
    void spinWaiterDrawsInPlaceAndClearsOnStop() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        var term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new java.io.ByteArrayInputStream(new byte[0]), out,
            java.nio.charset.StandardCharsets.UTF_8);
        var waiter = new TuiChatView.SpinWaiter(term);
        try {
            waiter.start("等待模型响应");
            Thread.sleep(260);
            waiter.stop();
            assertFalse(waiter.isRunning());
        } finally {
            term.close();
        }
        String text = out.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(text.contains("等待模型响应"), "显示阶段文案: " + text);
        assertTrue(text.contains("\r\u001b[2K"), "原地刷新用 \\r + 清行");
        assertTrue(text.endsWith("\r\u001b[2K"), "stop 后必须清干净、不留残影");
    }

    private static String runFakeStream(String... events) throws Exception {
        return runFakeStream(false, events);
    }

    private static String runFakeStream(boolean traceExpanded, String... events) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        var term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new java.io.ByteArrayInputStream(new byte[0]), out,
            java.nio.charset.StandardCharsets.UTF_8);
        try {
            var tui = view(traceExpanded);
            var body = new StringBuilder();
            for (String e : events) body.append("data: ").append(e).append('\n');
            tui.readChatStream(new java.io.BufferedReader(new java.io.StringReader(body.toString())),
                term, new TuiChatView.SpinWaiter(term));
        } finally {
            term.close();
        }
        return out.toString(java.nio.charset.StandardCharsets.UTF_8)
            .replaceAll("\u001b\\[[0-9;]*m", "");
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) n++;
        return n;
    }

    @Test
    void messageDeltaStreamsAnswerAndResultDoesNotDuplicateIt() throws Exception {
        String text = runFakeStream(
            ev("system.start", "{}"),
            ev("message.start", "{\"index\":0}"),
            ev("message.delta", "{\"index\":0,\"delta\":\"你好\"}"),
            ev("message.delta", "{\"index\":0,\"delta\":\"，世界\"}"),
            ev("run.result", "{\"data\":{\"type\":\"TEXT\",\"text\":\"你好，世界\"}}"));

        assertEquals(1, count(text, "你好，世界"), "答案只出现一次: " + text);
    }

    @Test
    void deferredApprovalResultIsReturnedWithoutRenderingNextCard() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        var term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new java.io.ByteArrayInputStream(new byte[0]), out,
            java.nio.charset.StandardCharsets.UTF_8);
        java.util.Map<String, Object> result;
        try {
            var tui = view(false);
            var body = "data: " + ev("system.reset", "{}") + "\n"
                + "data: " + ev("system.start", "{}") + "\n"
                + "data: " + ev("run.result",
                    "{\"data\":{\"type\":\"APPROVAL_REQUEST\",\"cards\":[]}}") + "\n"
                + "data: " + ev("system.done", "{}") + "\n";
            result = tui.readChatStream(new java.io.BufferedReader(new java.io.StringReader(body)),
                term, new TuiChatView.SpinWaiter(term), true);
        } finally {
            term.close();
        }
        assertNotNull(result);
        assertEquals("APPROVAL_REQUEST", result.get("type"));
        assertFalse(out.toString(java.nio.charset.StandardCharsets.UTF_8).contains("需要批准"));
    }

    @Test
    void toolBlocksCollapsedByDefaultWithSummary() throws Exception {
        String text = runFakeStream(
            ev("system.start", "{}"),
            ev("tool.start",
                "{\"index\":0,\"callId\":\"c0\",\"name\":\"quote_kline\",\"args\":\"600519\"}"),
            ev("tool.end",
                "{\"index\":1,\"callId\":\"c0\",\"name\":\"quote_kline\",\"result\":\"+1.01%\",\"elapsedMs\":42,\"isError\":false,\"toolStatus\":\"OK\"}"),
            ev("message.start", "{\"index\":2}"),
            ev("message.delta", "{\"index\":2,\"delta\":\"答\"}"),
            ev("run.result", "{\"data\":{\"type\":\"TEXT\",\"text\":\"答\"}}"));

        assertTrue(text.contains("本轮工具调用 1 次"), "折叠后仍有摘要: " + text);
        assertTrue(text.contains("quote_kline ×1"), "摘要含工具分布: " + text);
        assertTrue(text.contains("/trace 查看详情"), "给出展开入口: " + text);
        assertFalse(text.contains("600519"), "默认不打印工具参数: " + text);
        assertFalse(text.contains("↳ +1.01%"), "默认不打印工具结果: " + text);
        assertEquals(1, count(text, "答"));
    }

    @Test
    void toolBlocksExpandWhenTraceOn() throws Exception {
        String text = runFakeStream(true,
            ev("system.start", "{}"),
            ev("tool.start",
                "{\"index\":0,\"callId\":\"c0\",\"name\":\"quote_kline\",\"args\":\"600519\"}"),
            ev("tool.end",
                "{\"index\":1,\"callId\":\"c0\",\"name\":\"quote_kline\",\"result\":\"+1.01%\",\"elapsedMs\":42,\"isError\":false,\"toolStatus\":\"OK\"}"),
            ev("message.start", "{\"index\":2}"),
            ev("message.delta", "{\"index\":2,\"delta\":\"答\"}"),
            ev("run.result", "{\"data\":{\"type\":\"TEXT\",\"text\":\"答\"}}"));

        assertTrue(text.contains("🔧 quote_kline 600519"), "展开后调用可见: " + text);
        assertTrue(text.contains("↳ +1.01%（42ms）"), "展开后结果与耗时可见: " + text);
        assertTrue(text.indexOf("🔧") < text.indexOf("↳"), "顺序：调用先于结果");
        assertEquals(1, count(text, "答"));
    }

    @Test
    void failedToolIsMarkedInTrace() throws Exception {
        String text = runFakeStream(true,
            ev("tool.start",
                "{\"index\":0,\"callId\":\"c0\",\"name\":\"web_search\",\"args\":\"x\"}"),
            ev("tool.end",
                "{\"index\":1,\"callId\":\"c0\",\"name\":\"web_search\",\"result\":\"timeout\",\"elapsedMs\":10,\"isError\":true,\"toolStatus\":\"TIMEOUT\"}"));

        assertTrue(text.contains("❌ timeout"), text);
    }

    @Test
    void finalAnswerInResultIsRenderedWhenItWasNotStreamed() throws Exception {
        String text = runFakeStream(
            ev("message.delta", "{\"index\":0,\"delta\":\"先查一下行情\"}"),
            ev("tool.start",
                "{\"index\":1,\"callId\":\"c1\",\"name\":\"quote_kline\",\"args\":\"600519\"}"),
            ev("tool.end",
                "{\"index\":2,\"callId\":\"c1\",\"name\":\"quote_kline\",\"result\":\"+1.01%\",\"elapsedMs\":42}"),
            ev("run.result", "{\"data\":{\"type\":\"TEXT\",\"text\":\"最终结论：继续持有\"}}"));

        assertTrue(text.contains("最终结论：继续持有"), "结果正文不得被吞: " + text);
    }

    @Test
    void approvalResumeMergesToolSummaryIntoOneLine() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        var term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new java.io.ByteArrayInputStream(new byte[0]), out,
            java.nio.charset.StandardCharsets.UTF_8);
        try {
            var tui = view(false);
            String first = "data: " + ev("system.start", "{}") + "\n"
                + "data: " + ev("tool.start",
                    "{\"index\":0,\"callId\":\"c0\",\"name\":\"memory_search\",\"args\":\"profile\"}") + "\n"
                + "data: " + ev("run.result",
                    "{\"data\":{\"type\":\"APPROVAL_REQUEST\",\"cards\":[]}}") + "\n";
            tui.readChatStream(new java.io.BufferedReader(new java.io.StringReader(first)),
                term, new TuiChatView.SpinWaiter(term));

            String resumed = "data: " + ev("system.start", "{}") + "\n"
                + "data: " + ev("tool.start",
                    "{\"index\":0,\"callId\":\"c0\",\"name\":\"memory_write\",\"args\":\"profile\"}") + "\n"
                + "data: " + ev("message.start", "{\"index\":1}") + "\n"
                + "data: " + ev("message.delta", "{\"index\":1,\"delta\":\"已保存\"}") + "\n"
                + "data: " + ev("run.result", "{\"data\":{\"type\":\"TEXT\",\"text\":\"已保存\"}}") + "\n";
            tui.readChatStream(new java.io.BufferedReader(new java.io.StringReader(resumed)),
                term, new TuiChatView.SpinWaiter(term), true);
        } finally {
            term.close();
        }
        String text = out.toString(java.nio.charset.StandardCharsets.UTF_8)
            .replaceAll("\u001b\\[[0-9;]*m", "");
        assertEquals(1, count(text, "本轮工具调用"), "续跑前后只能有一条摘要: " + text);
        assertTrue(text.contains("本轮工具调用 2 次"), "摘要应合并两段调用: " + text);
        assertTrue(text.contains("memory_search ×1") && text.contains("memory_write ×1"));
        assertEquals(1, count(text, "已保存"));
    }

    @Test
    void elapsedFormatting() {
        assertEquals("0.0s", formatElapsed(0));
        assertEquals("1.5s", formatElapsed(1_500));
        assertEquals("59.9s", formatElapsed(59_900));
        assertEquals("1m12s", formatElapsed(72_000), "分钟不补零、秒补两位");
        assertEquals("2m05s", formatElapsed(125_000));
        assertEquals("0.0s", formatElapsed(-5), "负值不出现负号");
    }
}
