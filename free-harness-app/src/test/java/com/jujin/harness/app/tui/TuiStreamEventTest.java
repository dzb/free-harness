package com.jujin.harness.app.tui;

import com.jujin.harness.app.tui.TuiMain.StreamEventKind;
import org.junit.jupiter.api.Test;

import static com.jujin.harness.app.tui.TuiMain.classifyStreamEvent;
import static com.jujin.harness.app.tui.TuiMain.formatElapsed;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 对话 SSE 事件语义 — 钉住 2026-11-21 的回归：TUI 只认 delta/tool，把后端的
 * block_delta / block_start 全部落到 default 丢弃，导致"发完消息界面静止、
 * 答案最后整段突然出现"。
 */
class TuiStreamEventTest {

    @Test
    void blockDeltaIsNotDropped() {
        // 本次事故的回归钉：块协议的正文增量必须被识别
        assertEquals(StreamEventKind.TEXT_DELTA, classifyStreamEvent("block_delta", null));
    }

    @Test
    void blockStartMapsByBlockType() {
        assertEquals(StreamEventKind.TOOL_USE, classifyStreamEvent("block_start", "tool_use"));
        assertEquals(StreamEventKind.TOOL_RESULT, classifyStreamEvent("block_start", "tool_result"));
        assertEquals(StreamEventKind.TEXT_BLOCK, classifyStreamEvent("block_start", "text"));
    }

    @Test
    void startAndLegacyEventsStillMap() {
        assertEquals(StreamEventKind.START, classifyStreamEvent("start", null));
        // 旧协议兼容：delta / tool 不能被新协议挤掉
        assertEquals(StreamEventKind.TEXT_DELTA, classifyStreamEvent("delta", null));
        assertEquals(StreamEventKind.TOOL_USE, classifyStreamEvent("tool", null));
        assertEquals(StreamEventKind.USAGE, classifyStreamEvent("usage", null));
        assertEquals(StreamEventKind.RESULT, classifyStreamEvent("result", null));
        assertEquals(StreamEventKind.ERROR, classifyStreamEvent("error", null));
    }

    @Test
    void unknownEventsAreIgnoredNotThrown() {
        assertEquals(StreamEventKind.IGNORED, classifyStreamEvent("mystery", null));
        assertEquals(StreamEventKind.IGNORED, classifyStreamEvent("block_start", "mystery_block"));
        assertEquals(StreamEventKind.IGNORED, classifyStreamEvent(null, null));
        assertEquals(StreamEventKind.IGNORED, classifyStreamEvent("", ""));
        // 空白与大小写不该改变语义（SSE 字段偶有前导空白）
        assertEquals(StreamEventKind.TEXT_DELTA, classifyStreamEvent(" block_delta ", null));
    }

    @Test
    void spinWaiterDrawsInPlaceAndClearsOnStop() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        // 直接构造 DumbTerminal：走 TerminalBuilder 时 JLine 可能挑到 PosixPtyTerminal
        // （输出写进 pty 而不是我们给的 ByteArrayOutputStream，用例随机拿到空字符串；
        //   实测捕获到 system-err 的 "Stream Closed at PosixPtyTerminal.pumpOut"）
        var term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new java.io.ByteArrayInputStream(new byte[0]), out,
            java.nio.charset.StandardCharsets.UTF_8);
        var waiter = new TuiMain.SpinWaiter(term);
        try {
            waiter.start("等待模型响应");
            Thread.sleep(260);              // 约 2–3 帧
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

    // ── 假 SSE 流端到端（钉住"正文逐字出现 + 不重复渲染"）───────

    private static String runFakeStream(String... events) throws Exception {
        return runFakeStream(false, events);
    }

    private static String runFakeStream(boolean traceExpanded, String... events) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        // 直接构造 DumbTerminal：走 TerminalBuilder 时 JLine 可能挑到 PosixPtyTerminal
        // （输出写进 pty 而不是我们给的 ByteArrayOutputStream，用例随机拿到空字符串；
        //   实测捕获到 system-err 的 "Stream Closed at PosixPtyTerminal.pumpOut"）
        var term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new java.io.ByteArrayInputStream(new byte[0]), out,
            java.nio.charset.StandardCharsets.UTF_8);
        try {
            var tui = new TuiMain("http://localhost");
            tui.setTraceExpanded(traceExpanded);
            var body = new StringBuilder();
            for (String e : events) body.append("data: ").append(e).append('\n');
            tui.readChatStream(new java.io.BufferedReader(new java.io.StringReader(body.toString())),
                term, new TuiMain.SpinWaiter(term));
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
    void blockDeltaStreamsAnswerAndResultDoesNotDuplicateIt() throws Exception {
        String text = runFakeStream(
            "{\"status\":\"start\"}",
            "{\"status\":\"block_start\",\"index\":0,\"blockType\":\"text\"}",
            "{\"status\":\"block_delta\",\"index\":0,\"text\":\"你好\"}",
            "{\"status\":\"block_delta\",\"index\":0,\"text\":\"，世界\"}",
            "{\"status\":\"result\",\"data\":{\"type\":\"TEXT\",\"text\":\"你好，世界\"}}");

        assertEquals(1, count(text, "你好，世界"), "答案只出现一次（流式渲染过就不再整段重渲）: " + text);
    }

    @Test
    void deferredApprovalResultIsReturnedWithoutRenderingNextCard() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        var term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new java.io.ByteArrayInputStream(new byte[0]), out,
            java.nio.charset.StandardCharsets.UTF_8);
        java.util.Map<String, Object> result;
        try {
            var tui = new TuiMain("http://localhost");
            var body = "data: {\"status\":\"reset\",\"runId\":\"r1\"}\n"
                + "data: {\"status\":\"start\",\"runId\":\"r1\"}\n"
                + "data: {\"status\":\"result\",\"runId\":\"r1\","
                + "\"data\":{\"type\":\"APPROVAL_REQUEST\",\"cards\":[]}}\n"
                + "data: {\"status\":\"done\",\"runId\":\"r1\"}\n";
            result = tui.readChatStream(new java.io.BufferedReader(new java.io.StringReader(body)),
                term, new TuiMain.SpinWaiter(term), true);
        } finally {
            term.close();
        }
        assertNotNull(result);
        assertEquals("APPROVAL_REQUEST", result.get("type"));
        assertFalse(out.toString(java.nio.charset.StandardCharsets.UTF_8).contains("需要批准"),
            "HITL 流遇到下一批卡时应交给 approvalFlow，而不是在流读取器里递归渲染");
    }

    @Test
    void toolBlocksCollapsedByDefaultWithSummary() throws Exception {
        String text = runFakeStream(
            "{\"status\":\"start\"}",
            "{\"status\":\"block_start\",\"index\":0,\"blockType\":\"tool_use\","
                + "\"tool\":\"quote_kline\",\"argsSummary\":\"600519\"}",
            "{\"status\":\"block_start\",\"index\":1,\"blockType\":\"tool_result\","
                + "\"tool\":\"quote_kline\",\"summary\":\"+1.01%\",\"elapsedMs\":42}",
            "{\"status\":\"block_start\",\"index\":2,\"blockType\":\"text\"}",
            "{\"status\":\"block_delta\",\"index\":2,\"text\":\"答\"}",
            "{\"status\":\"result\",\"data\":{\"type\":\"TEXT\",\"text\":\"答\"}}");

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
            "{\"status\":\"start\"}",
            "{\"status\":\"block_start\",\"index\":0,\"blockType\":\"tool_use\","
                + "\"tool\":\"quote_kline\",\"argsSummary\":\"600519\"}",
            "{\"status\":\"block_start\",\"index\":1,\"blockType\":\"tool_result\","
                + "\"tool\":\"quote_kline\",\"summary\":\"+1.01%\",\"elapsedMs\":42}",
            "{\"status\":\"block_start\",\"index\":2,\"blockType\":\"text\"}",
            "{\"status\":\"block_delta\",\"index\":2,\"text\":\"答\"}",
            "{\"status\":\"result\",\"data\":{\"type\":\"TEXT\",\"text\":\"答\"}}");

        assertTrue(text.contains("🔧 quote_kline 600519"), "展开后调用可见: " + text);
        assertTrue(text.contains("↳ +1.01%（42ms）"), "展开后结果与耗时可见: " + text);
        assertTrue(text.indexOf("🔧") < text.indexOf("↳"), "顺序：调用先于结果");
        assertEquals(1, count(text, "答"));
    }

    @Test
    void finalAnswerInResultIsRenderedWhenItWasNotStreamed() throws Exception {
        // 流式过一段前导正文、又调了工具，最终答案只在 result.data.text 里给：
        // 不能因为"流式过"就把 result 的正文吞掉（宁可重复，不可丢失）
        String text = runFakeStream(
            "{\"status\":\"block_delta\",\"index\":0,\"text\":\"先查一下行情\"}",
            "{\"status\":\"block_start\",\"index\":1,\"blockType\":\"tool_use\","
                + "\"tool\":\"quote_kline\",\"argsSummary\":\"600519\"}",
            "{\"status\":\"block_start\",\"index\":2,\"blockType\":\"tool_result\","
                + "\"tool\":\"quote_kline\",\"summary\":\"+1.01%\",\"elapsedMs\":42}",
            "{\"status\":\"result\",\"data\":{\"type\":\"TEXT\",\"text\":\"最终结论：继续持有\"}}");

        assertTrue(text.contains("最终结论：继续持有"), "结果正文不得被吞: " + text);
    }

    @Test
    void legacyDeltaToolEventsStillWork() throws Exception {
        String text = runFakeStream(
            "{\"status\":\"delta\",\"text\":\"旧协议正文\"}",
            "{\"status\":\"tool\",\"tool\":\"search\",\"argsSummary\":\"茅台\",\"elapsedMs\":7}",
            "{\"status\":\"result\",\"data\":{\"type\":\"TEXT\",\"text\":\"旧协议正文\"}}");

        assertEquals(1, count(text, "旧协议正文"), "旧 delta 仍逐字渲染且不重复: " + text);
        assertTrue(text.contains("search ×1"), "旧 tool 事件也进入折叠摘要: " + text);
        assertFalse(text.contains("🔧 search 茅台"), "默认折叠不打印旧协议参数: " + text);
    }

    @Test
    void approvalResumeMergesToolSummaryIntoOneLine() throws Exception {
        // 真机回归（2026-12-09）：审批挂起前后的两段 SSE 各自打摘要，同一条
        // “本轮工具调用 1 次: memory_write x1”在终端出现两遍。续跑流必须接着
        // 挂起前的计数，并在最终 result 只打一次合并摘要。
        var out = new java.io.ByteArrayOutputStream();
        var term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new java.io.ByteArrayInputStream(new byte[0]), out,
            java.nio.charset.StandardCharsets.UTF_8);
        try {
            var tui = new TuiMain("http://localhost");
            String first = "data: {\"status\":\"start\"}\n"
                + "data: {\"status\":\"block_start\",\"index\":0,\"blockType\":\"tool_use\","
                + "\"tool\":\"memory_search\",\"argsSummary\":\"profile\"}\n"
                + "data: {\"status\":\"result\",\"data\":{\"type\":\"APPROVAL_REQUEST\","
                + "\"cards\":[]}}\n";
            tui.readChatStream(new java.io.BufferedReader(new java.io.StringReader(first)),
                term, new TuiMain.SpinWaiter(term));

            String resumed = "data: {\"status\":\"start\"}\n"
                + "data: {\"status\":\"block_start\",\"index\":0,\"blockType\":\"tool_use\","
                + "\"tool\":\"memory_write\",\"argsSummary\":\"profile\"}\n"
                + "data: {\"status\":\"block_start\",\"index\":1,\"blockType\":\"text\"}\n"
                + "data: {\"status\":\"block_delta\",\"index\":1,\"text\":\"已保存\"}\n"
                + "data: {\"status\":\"result\",\"data\":{\"type\":\"TEXT\","
                + "\"text\":\"已保存\"}}\n";
            tui.readChatStream(new java.io.BufferedReader(new java.io.StringReader(resumed)),
                term, new TuiMain.SpinWaiter(term), true);
        } finally {
            term.close();
        }
        String text = out.toString(java.nio.charset.StandardCharsets.UTF_8)
            .replaceAll("\u001b\\[[0-9;]*m", "");
        assertEquals(1, count(text, "本轮工具调用"), "续跑前后只能有一条摘要: " + text);
        assertTrue(text.contains("本轮工具调用 2 次"), "摘要应合并两段调用: " + text);
        assertTrue(text.contains("memory_search ×1") && text.contains("memory_write ×1"),
            "两段工具都应计入: " + text);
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
