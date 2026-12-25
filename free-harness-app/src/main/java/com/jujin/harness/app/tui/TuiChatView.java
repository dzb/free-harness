package com.jujin.harness.app.tui;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.List;

import org.jline.terminal.Terminal;
import org.jline.utils.AttributedStringBuilder;

/**
 * 对话/诊断流渲染（B5c-1 从 TuiMain 外移）：SSE 消费、增量 markdown 缓冲、工具摘要、
 * 诊断进度与结果渲染。审批卡渲染仍由 TuiMain 回调（B5c-2 换 TuiApprovalView）。
 */
final class TuiChatView {

    /** run.result 最终 data 的渲染回调（TuiMain 接 renderChat）。 */
    @FunctionalInterface
    interface ResultHandler {
        void handle(Map<String, Object> data, Terminal terminal, boolean streamed) throws Exception;
    }

    /** APPROVAL_REQUEST 渲染回调（TuiMain 接 renderApproval）。 */
    @FunctionalInterface
    interface ApprovalHandler {
        void handle(Map<String, Object> data, Terminal terminal) throws Exception;
    }

    private final TuiApiClient api;
    private final TuiSessionState state;
    private final ResultHandler resultHandler;
    private ApprovalHandler approvalHandler = (data, terminal) -> { };

    private final StringBuilder deltaBuf = new StringBuilder();
    /** 流式表格块缓冲。 */
    private final java.util.List<String> tableBuf = new java.util.ArrayList<>();
    /** 代码块状态：围栏之间不折行、不加 markdown 样式。 */
    private boolean inCodeBlock;
    private String liveLine = "";
    private int liveToolCount = 0;

    TuiChatView(TuiApiClient api, TuiSessionState state, ResultHandler resultHandler) {
        this(api, state, resultHandler, (data, terminal) -> { });
    }

    TuiChatView(TuiApiClient api, TuiSessionState state,
                ResultHandler resultHandler, ApprovalHandler approvalHandler) {
        this.api = api;
        this.state = state;
        this.resultHandler = resultHandler;
        this.approvalHandler = approvalHandler;
    }

    /** 审批视图构造后回接（B5c-2）：APPROVAL_REQUEST 交给 TuiApprovalView 渲染。 */
    void setApprovalHandler(ApprovalHandler handler) {
        this.approvalHandler = handler != null ? handler : (data, terminal) -> { };
    }

    // ── 对话流事件语义（SAEP）──────────────────────────────
    // 后端只发 SAEP envelope；TUI 直接消费 event + payload，不再兼容旧 status 字段。

    enum StreamEventKind { START, TOOL_USE, TOOL_RESULT, TEXT_BLOCK, TEXT_DELTA, USAGE, RESULT, ERROR, IGNORED }

    /** SAEP event → 语义。未知一律 IGNORED（调用方不得因此清掉等待态）。 */
    static StreamEventKind classifyStreamEvent(String event) {
        String e = event == null ? "" : event.strip();
        return switch (e) {
            case "system.start" -> StreamEventKind.START;
            case "message.start" -> StreamEventKind.TEXT_BLOCK;
            case "message.delta" -> StreamEventKind.TEXT_DELTA;
            case "tool.start" -> StreamEventKind.TOOL_USE;
            case "tool.end" -> StreamEventKind.TOOL_RESULT;
            case "usage.update" -> StreamEventKind.USAGE;
            case "run.result" -> StreamEventKind.RESULT;
            case "run.error" -> StreamEventKind.ERROR;
            default -> StreamEventKind.IGNORED;
        };
    }

    /** 记录一轮内的工具轨迹（上限 100 条，防长会话占内存）。 */
    private void rememberTool(String entry) {
        if (state.lastToolTrace().size() >= 100) state.lastToolTrace().remove(0);
        state.lastToolTrace().add(entry);
    }

    /** 折叠态的结尾摘要：次数 + 工具分布 + /trace 入口。 */
    private void printToolSummary(Terminal terminal) {
        TuiTerminal.divider(terminal);
        var b = new AttributedStringBuilder();
        b.append("  🔧 本轮工具调用 " + state.turnToolCount() + " 次",
            TuiTheme.fg(TuiTheme.Role.MUTED));
        var names = new StringBuilder();
        int shown = 0;
        for (var e : state.turnToolCounts().entrySet()) {
            if (shown++ == 6) { names.append(" …"); break; }
            if (names.length() > 0) names.append("、");
            names.append(e.getKey()).append(" ×").append(e.getValue());
        }
        if (names.length() > 0) b.append("：" + names, TuiTheme.fg(TuiTheme.Role.TEXT));
        b.append("  · /trace 查看详情", TuiTheme.fg(TuiTheme.Role.MUTED));
        TuiTerminal.println(terminal, b.toAnsi());
    }

    /** 已等待时长：{@code 3.2s} / {@code 59.9s} / {@code 1m12s} / {@code 2m05s}（分钟不补零，秒补两位）。 */
    static String formatElapsed(long ms) {
        long tenths = Math.max(0, Math.round(ms / 100.0));
        if (tenths < 600) return String.format("%.1fs", tenths / 10.0);
        long sec = tenths / 10;
        return (sec / 60) + "m" + String.format("%02d", sec % 60) + "s";
    }

    /**
     * 等待指示器：原地刷新 {@code \r\033[2K  ⠋ 等待模型响应… 3.2s}，10fps，跑在虚拟线程里。
     *
     * <p>安全停止：{@link #stop()} 置位后 interrupt + {@code join} 一小会儿，再在同一把
     * {@link #TuiTerminal.OUT_LOCK} 下清行 —— 否则 ticker 会在后续输出里插字、或留下空行残影。
     */
    static final class SpinWaiter {
        private static final String[] FRAMES = {"⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"};
        private static final long FRAME_INTERVAL_MS = 100L;   // 10fps

        private final Terminal t;
        private Thread thread;
        private volatile boolean running;
        private volatile String phase = "";
        private volatile long startedAtNanos;

        SpinWaiter(Terminal t) { this.t = t; }

        /** 开始（已在跑则只换阶段，计时继续）。 */
        synchronized void start(String newPhase) {
            phase = newPhase;
            if (running) return;
            running = true;
            startedAtNanos = System.nanoTime();
            thread = Thread.ofVirtual().name("tui-spinner").start(this::tick);
        }

        boolean isRunning() { return running; }

        /** 停止并清掉原地行；返回前确保 ticker 不再写终端。 */
        synchronized void stop() {
            if (!running) return;
            running = false;
            Thread th = thread;
            thread = null;
            if (th != null) {
                th.interrupt();
                try {
                    th.join(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            synchronized (TuiTerminal.OUT_LOCK) {
                t.writer().print("\r\u001b[2K");
                t.writer().flush();
            }
        }

        private void tick() {
            int frame = 0;
            while (running) {
                long ms = (System.nanoTime() - startedAtNanos) / 1_000_000L;
                String line = "\r\u001b[2K  " + FRAMES[frame % FRAMES.length] + " "
                    + phase + "… " + formatElapsed(ms);
                synchronized (TuiTerminal.OUT_LOCK) {
                    t.writer().print(line);
                    t.writer().flush();
                }
                frame++;
                try {
                    Thread.sleep(FRAME_INTERVAL_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    /** 对话 SSE 流读取（块协议 + 旧 delta/tool 协议）。 */
    void streamChat(String url, Terminal terminal) throws Exception {
        var resp = api.openStream(url, Duration.ofMinutes(30));
        if (resp.statusCode() != 200) {
            TuiTerminal.println(terminal, TuiMain.RED + "  HTTP " + resp.statusCode() + TuiMain.R);
            return;
        }
        var waiter = new SpinWaiter(terminal);
        try {
            waiter.start("等待模型响应");   // 连 start 事件都还没到时就先给用户反馈
            readChatStream(resp, terminal, waiter);
        } finally {
            waiter.stop();   // 流结束/异常/取消：都别把 spinner 留在线程里
        }
    }

    /** 读取并渲染对话 SSE 事件（块协议 + 旧 delta/tool 协议）。 */
    void readChatStream(HttpResponse<java.io.InputStream> resp, Terminal terminal,
                                SpinWaiter waiter) throws Exception {
        readChatStream(resp, terminal, waiter, false);
    }

    Map<String, Object> readChatStream(HttpResponse<java.io.InputStream> resp,
                                               Terminal terminal, SpinWaiter waiter,
                                               boolean deferApprovalResult) throws Exception {
        try (var rdr = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            return readChatStream(rdr, terminal, waiter, deferApprovalResult);
        }
    }

    /**
     * 同上，按 data: 行逐条分发（包可见：测试用假 SSE 流钉住协议映射）。
     *
     * <p><b>退出前必定停掉等待指示器</b>：工具事件会 {@code waiter.start(...)}，若不在这里
     * 收尾，spinner 线程会一直往终端写（测试里就是一个永不退出的虚拟线程，跨用例乱写、
     * 让整个 TUI 测试套件变成薛定谔的失败）。
     */
    void readChatStream(BufferedReader rdr, Terminal terminal, SpinWaiter waiter) throws Exception {
        readChatStream(rdr, terminal, waiter, false);
    }

    Map<String, Object> readChatStream(BufferedReader rdr, Terminal terminal, SpinWaiter waiter,
                                       boolean deferApprovalResult) throws Exception {
        try {
            return readChatStreamEvents(rdr, terminal, waiter, deferApprovalResult);
        } finally {
            waiter.stop();
        }
    }

    private Map<String, Object> readChatStreamEvents(BufferedReader rdr, Terminal terminal,
                                                     SpinWaiter waiter,
                                                     boolean deferApprovalResult) throws Exception {
        if (deferApprovalResult) {
            // 续跑流延续挂起前的本轮计数，最终只打一次合并摘要。
            state.setTurnToolCount(state.deferredToolCount());
            state.turnToolCounts().clear();
            state.turnToolCounts().putAll(state.deferredToolCounts());
        } else {
            state.lastToolTrace().clear();
            state.setTurnToolCount(0);
            state.turnToolCounts().clear();
        }
        tableBuf.clear();
        inCodeBlock = false;
        boolean deltaPrinted = false;
        // 本回答是否流式输出过正文（粘性）+ 已流出的全文：result 时只有当它和
        // result.data.text 完全一致才跳过重渲——不一致时宁可重复也不能把答案吞掉。
        // 与 deltaPrinted 分开——工具调用会结束当前段落，但"已流式过"仍然为真。
        boolean textStreamed = false;
        var streamedAll = new StringBuilder();
        Map<String, Object> finalData = null;
        String line;
        while ((line = rdr.readLine()) != null) {
            if (!line.startsWith("data:")) continue;
            String payload = line.substring(5).strip();
            if (payload.isEmpty()) continue;
            var ev = TuiJson.Json.parse(payload);
            @SuppressWarnings("unchecked")
            var payloadObj = ev.get("payload") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.<String, Object>of();
            switch (classifyStreamEvent(TuiJson.str(ev, "event"))) {
                case START -> waiter.start("等待模型响应");
                case TOOL_USE -> {
                    // 默认折叠：细节进 /trace 缓冲，spinner 只显示"第几次 + 工具名"；
                    // /trace on 后恢复实时逐条展开。
                    String tool = TuiJson.str(payloadObj, "name");
                    String args = TuiJson.str(payloadObj, "args");
                    String ms = "";
                    state.addTurnToolCount(1);
                    if (state.traceExpanded() && state.turnToolCount() == 1) TuiTerminal.divider(terminal);
                    state.turnToolCounts().merge(tool, 1, Integer::sum);
                    rememberTool("→ " + tool + (args.isBlank() ? "" : " " + args)
                        + (ms.isBlank() ? "" : "  " + ms + "ms"));
                    waiter.stop();
                    if (deltaPrinted) { TuiTerminal.println(terminal, TuiMain.R); deltaPrinted = false; }
                    if (state.traceExpanded()) {
                        var b = new AttributedStringBuilder();
                        b.append("  🔧 ").append(tool, TuiTheme.fg(TuiTheme.Role.ACCENT));
                        if (!args.isBlank()) b.append(" " + args, TuiTheme.fg(TuiTheme.Role.MUTED));
                        if (!ms.isBlank()) b.append("  " + ms + "ms", TuiTheme.fg(TuiTheme.Role.MUTED));
                        TuiTerminal.println(terminal, b.toAnsi());
                    }
                    waiter.start("工具执行中：" + tool + "（第 " + state.turnToolCount() + " 次）");
                }
                case TOOL_RESULT -> {
                    waiter.stop();
                    String summary = TuiJson.str(payloadObj, "result");
                    String ms = TuiJson.str(payloadObj, "elapsedMs");
                    String failed = "true".equalsIgnoreCase(TuiJson.str(payloadObj, "isError")) ? "❌ " : "";
                    String tail = "    ↳ " + failed + summary
                        + (ms.isBlank() ? "" : "（" + ms + "ms）");
                    if (!state.lastToolTrace().isEmpty()) {
                        int i = state.lastToolTrace().size() - 1;
                        state.lastToolTrace().set(i, state.lastToolTrace().get(i) + "\n" + tail);
                    }
                    if (state.traceExpanded()) {
                        // 展开态：结果摘要用亮灰（此前 238 在深色背景上几乎看不清）
                        var b = new AttributedStringBuilder();
                        b.append("  ↳ ", TuiTheme.fg(TuiTheme.Role.MUTED));
                        if (!failed.isBlank()) b.append(failed, TuiTheme.fg(TuiTheme.Role.ERROR));
                        if (!summary.isBlank()) b.append(summary, TuiTheme.fg(TuiTheme.Role.TEXT));
                        if (!ms.isBlank()) b.append("（" + ms + "ms）", TuiTheme.fg(TuiTheme.Role.MUTED));
                        TuiTerminal.println(terminal, b.toAnsi());
                    }
                    waiter.start("等待模型响应");
                }
                case TEXT_BLOCK -> waiter.stop();   // 正文要开始了，等待行让位
                case TEXT_DELTA -> {
                    waiter.stop();
                    String delta = TuiJson.str(payloadObj, "delta");
                    deltaBuf.append(delta);
                    streamedAll.append(delta);   // 记住已流出的全文，result 时比对
                    flushDeltaLines(terminal);
                    deltaPrinted = true;
                    textStreamed = true;
                }
                case USAGE -> {
                    waiter.stop();   // 打印前必须先清掉原地行，否则会拼在同行
                    long prompt = Long.parseLong(TuiJson.str(payloadObj, "prompt").isEmpty()
                        ? "-1" : TuiJson.str(payloadObj, "prompt"));
                    long hit = Long.parseLong(TuiJson.str(payloadObj, "cacheHit").isEmpty()
                        ? "-1" : TuiJson.str(payloadObj, "cacheHit"));
                    long comp = Long.parseLong(TuiJson.str(payloadObj, "completion").isEmpty()
                        ? "-1" : TuiJson.str(payloadObj, "completion"));
                    var b = new AttributedStringBuilder();
                    b.append("  ⚡ ", TuiTheme.fg(TuiTheme.Role.SUBTLE));
                    if (hit >= 0 && prompt > 0)
                        b.append("cache " + Math.round(hit * 100f / prompt) + "%  ",
                            TuiTheme.fg(TuiTheme.Role.SUCCESS));
                    b.append(TuiJson.fmtTokens(prompt + comp) + " tok", TuiTheme.fg(TuiTheme.Role.SUBTLE));
                    TuiTerminal.println(terminal, b.toAnsi());
                }
                case RESULT -> {
                    waiter.stop();
                    flushDeltaTail(terminal);
                    if (deltaPrinted) { TuiTerminal.println(terminal, TuiMain.R); deltaPrinted = false; }
                    boolean hasTools = state.turnToolCount() > 0;
                    @SuppressWarnings("unchecked")
                    var data = (Map<String, Object>) payloadObj.get("data");
                    finalData = data;
                    boolean approvalRequest = data != null
                        && "APPROVAL_REQUEST".equals(TuiJson.str(data, "type"));
                    if (approvalRequest) {
                        // 在 renderApproval 触发续跑前保存计数：续跑流会从这里继续累加。
                        state.setDeferredToolCount(state.turnToolCount());
                        state.deferredToolCounts().clear();
                        state.deferredToolCounts().putAll(state.turnToolCounts());
                    } else {
                        state.setDeferredToolCount(0);
                        state.deferredToolCounts().clear();
                    }
                    if (data != null) {
                        boolean deferred = deferApprovalResult && approvalRequest;
                        if (!deferred) {
                            // 只有 result 正文与已流式输出完全一致才跳过重渲：
                            // 不一致（例如正文只在 result 里给）宁可重复一次，也不能把答案吞掉
                            String finalText = TuiJson.str(data, "text").strip();
                            boolean alreadyShown = textStreamed
                                && alreadyStreamed(finalText, streamedAll.toString());
                            resultHandler.handle(data, terminal, alreadyShown);
                            if (deferApprovalResult) state.setDecisionStreamRendered(true);
                        }
                    }
                    // APPROVAL_REQUEST 不是本轮终点：摘要等续跑流结束后合并打印，
                    // 否则会在嵌套的续跑流之后再打一次（真机表现为同一条摘要重复两遍）。
                    if (hasTools && !approvalRequest && !state.traceExpanded()) {
                        // 折叠态摘要自带前导 divider；展开态由外层 chat() 的统一收尾 divider 封口。
                        printToolSummary(terminal);
                    }
                }
                case ERROR -> {
                    waiter.stop();
                    flushDeltaTail(terminal);
                    if (deltaPrinted) { TuiTerminal.println(terminal, TuiMain.R); deltaPrinted = false; }
                    String hint = TuiMain.ERROR_CONDITION_TEXT.getOrDefault(
                        TuiJson.str(payloadObj, "condition"), "请求失败");
                    TuiTerminal.println(terminal, TuiMain.RED + "  ❌ " + hint
                        + (TuiJson.str(payloadObj, "message").isEmpty()
                            ? "" : "\n  " + TuiJson.str(payloadObj, "message")) + TuiMain.R);
                }
                // 未知事件（含未知 blockType）忽略，但不清等待态——否则界面又静止了
                case IGNORED -> { }
            }
        }
        if (deltaPrinted) TuiTerminal.println(terminal, TuiMain.R);   // 流未以 result 结束也要收口
        return finalData;
    }

    /**
     * 最终正文是否已经完全由 TEXT_DELTA 渲过。
     *
     * <p>HITL 审批续跑的最终 response 会在模型原文前加
     * {@code 📝 已按你的批准执行。} / {@code ⏭ 已按你的决定跳过本次工具调用。} 状态前缀，
     * 而续流 delta 只有模型原文——不能直接 equals，否则会把整段回答再渲染一遍。
     */
    static boolean alreadyStreamed(String finalText, String streamedText) {
        String f = finalText == null ? "" : finalText.strip();
        String s = streamedText == null ? "" : streamedText.strip();
        if (f.isEmpty() || s.isEmpty()) return false;
        if (f.equals(s)) return true;
        for (String prefix : List.of(
                "📝 已按你的批准执行。\n\n", "⏭ 已按你的决定跳过本次工具调用。\n\n")) {
            if (f.equals((prefix + s).strip())) return true;
        }
        return false;
    }



    /** 缓冲的 delta 按 \n 切行渲染（保留缩进与空行语义）。 */
    private void flushDeltaLines(Terminal t) {
        int nl;
        while ((nl = deltaBuf.indexOf("\n")) >= 0) {
            String line = deltaBuf.substring(0, nl);
            deltaBuf.delete(0, nl + 1);
            emitMarkdownLine(t, line);
        }
    }

    /** 冲刷剩余缓冲（result/流结束时调用）。 */
    private void flushDeltaTail(Terminal t) {
        if (deltaBuf.length() > 0) {
            emitMarkdownLine(t, deltaBuf.toString());
            deltaBuf.setLength(0);
        }
        flushTableBlock(t);   // 表格收尾：流结束时最后一整块也要出来
    }

    /** 单行输出：表格行先入块缓冲；非表格行到来前先把表格整块 flush，再打印本行。
     *  包可见：流式分组的跨行状态由测试直接驱动（见 TuiTableTest）。 */
    void emitMarkdownLine(Terminal t, String line) {
        String trimmed = line.strip();
        // 代码块：围栏不输出，块内不折行（保持可复制），整体缩进 4 格
        if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
            inCodeBlock = !inCodeBlock;
            return;
        }
        if (inCodeBlock) { TuiTerminal.println(t, "    " + line); return; }
        if (TuiMarkdownRenderer.isTableRow(line)) {
            tableBuf.add(line);
            return;
        }
        flushTableBlock(t);
        int width = Math.max(20, TuiMarkdownRenderer.terminalWidth(t) - 2);
        // 无行内标记的普通行沿用旧路径（少 ANSI、文本可 grep）；有 **/` 才走样式感知换行
        if (!line.contains("**") && line.indexOf('`') < 0) {
            for (String part : TuiMarkdownRenderer.wrapProse(line, width)) TuiTerminal.println(t, "  " + TuiMarkdownRenderer.md(part));
            return;
        }
        boolean heading = line.strip().matches("^#{1,4}\\s+.*");
        for (String part : TuiMarkdownRenderer.wrapStyledMarkdown(line, width, heading)) {
            TuiTerminal.println(t, "  " + part);
        }
    }

    /** 表格块整块渲染（列宽按显示宽度对齐；分隔行只用于定对齐，不输出）。 */
    void flushTableBlock(Terminal t) {
        if (tableBuf.isEmpty()) return;
        var rendered = TuiMarkdownRenderer.renderTable(tableBuf, Math.max(24, TuiMarkdownRenderer.terminalWidth(t) - 2));
        if (rendered.isEmpty()) {
            // 退化块（只有分隔行/没有表头）：原样输出，别把用户看得见的内容静默吞掉
            for (String raw : tableBuf) TuiTerminal.println(t, "  " + TuiMarkdownRenderer.md(raw));
        } else {
            for (String line : rendered) TuiTerminal.println(t, line);
        }
        tableBuf.clear();
    }

    void renderChat(Map<String, Object> resp, Terminal terminal) throws Exception {
        renderChat(resp, terminal, false);
    }

    /** streamed=true：正文已由 delta 逐字渲染——TEXT/TOOL_TRACE 不重复打印（审批/诊断升级仍处理）。 */
    void renderChat(Map<String, Object> resp, Terminal terminal, boolean streamed) throws Exception {
        String type = TuiJson.str(resp, "type");
        String text = TuiJson.str(resp, "text");
        switch (type) {
            case "APPROVAL_REQUEST" -> approvalHandler.handle(resp, terminal);
            case "DIAGNOSIS_STREAMING" -> {
                TuiTerminal.println(terminal, TuiMain.CYAN + "  " + text + TuiMain.R);
                String streamUrl = TuiJson.str(resp, "streamUrl");
                if (!streamUrl.isEmpty()) streamSSE(streamUrl, terminal);
            }
            case "TEXT", "TOOL_TRACE" -> {
                if (streamed) break;   // delta 已按行渲染过
                for (var l : text.split("\n", -1)) emitMarkdownLine(terminal, l);
                flushTableBlock(terminal);
            }
            case "ERROR" -> TuiTerminal.println(terminal,
                TuiMain.RED + "  ❌ " + text + TuiMain.R);
        }
    }

    /** 原地刷新单行（\r + ANSI 清行，不换行）——进度条/工具活动。 */
    private void live(Terminal t, String content) {
        liveLine = content;
        TuiTerminal.print(t, "\r\033[2K" + content);
    }

    /** 结束当前 live 行（换行落定），后续输出从新行开始。 */
    private void sealLive(Terminal t) {
        if (!liveLine.isEmpty()) { TuiTerminal.println(t, TuiMain.R); liveLine = ""; }
    }

    /** 进度条：▓▓▓░░░ 8 格。 */
    private static String bar(int pct) {
        int w = 8, fill = Math.max(0, Math.min(8, Math.round(pct / 12.5f)));
        return "▓".repeat(fill) + "░".repeat(w - fill);
    }

    void streamSSE(String pathAndQuery, Terminal terminal) throws Exception {
        var resp = api.openStream(api.baseUrl() + pathAndQuery, Duration.ofMinutes(40));
        if (resp.statusCode() != 200) {
            TuiTerminal.println(terminal, TuiMain.RED + "  HTTP " + resp.statusCode() + TuiMain.R);
            return;
        }
        try (var rdr = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = rdr.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String payload = line.substring(5).strip();
                if (payload.isEmpty()) continue;
                var ev = TuiJson.Json.parse(payload);
                String node = TuiJson.str(ev, "node");
                String status = TuiJson.str(ev, "status");
                if ("result".equals(status)) { sealLive(terminal); renderResult(ev, terminal); continue; }

                boolean ask = node.startsWith("ask_");
                boolean isError = "error".equals(status);
                String progress = TuiJson.str(ev, "progress");
                String label = TuiJson.str(ev, "label");
                int pct = progress.isEmpty() ? -1 : parseIntOr(progress, -1);

                // ── 分类渲染 ──
                // quick PM loop 的工具事件：node=tool（无 progress 语义）→ 单行活动指示
                if ("tool".equals(node)) {
                    if ("running".equals(status)) {
                        liveToolCount++;
                        live(terminal, TuiMain.CYAN + "  ⏳ 工具调用 " + liveToolCount + TuiMain.DIM
                            + " · " + TuiJson.str(ev, "tool") + " " + TuiJson.str(ev, "argsSummary") + TuiMain.R);
                    }
                    continue;
                }
                // 空 label + 无 progress 的路由节点（fork/join/mode_gate）→ 跳过
                if (label.isBlank() && progress.isBlank()) continue;

                // DAG 节点事件：有 progress → 进度条单行刷新；done → 落定
                if ("done".equals(status)) {
                    sealLive(terminal);
                    var b = new AttributedStringBuilder();
                    b.append("  ").append(bar(pct < 0 ? 100 : pct), TuiTheme.fg(TuiTheme.Role.SUCCESS));
                    b.append(" ").append(String.valueOf(pct < 0 ? 100 : pct) + "%", TuiTheme.fg(TuiTheme.Role.SUBTLE));
                    b.append(" ✓ ").append(label, TuiTheme.fg(TuiTheme.Role.TEXT));
                    terminal.writer().println(b.toAnsi());
                    // manager/ask 完成时保留摘要
                    if ("manager".equals(node) || ask) {
                        @SuppressWarnings("unchecked")
                        var extra = ev.get("extra") != null ? (Map<String, Object>) ev.get("extra") : Map.<String, Object>of();
                        Object summary = extra.get("summary");
                        if (summary != null && !String.valueOf(summary).isBlank())
                            TuiTerminal.println(terminal, TuiMain.DIM + "    " + String.valueOf(summary).replace("\n", "\n    ") + TuiMain.R);
                    }
                } else if (isError) {
                    sealLive(terminal);
                    TuiTerminal.println(terminal, TuiMain.RED + "  ✗ " + label + " — " + TuiJson.str(ev, "message") + TuiMain.R);
                } else {
                    // start/running → 进度条单行
                    int shown = pct < 0 ? 0 : pct;
                    live(terminal, TuiMain.CYAN + "  " + bar(shown) + " " + shown + "% " + label + TuiMain.R);
                }
            }
        }
        sealLive(terminal);
    }

    private static int parseIntOr(String s, int def) {
        try { return Integer.parseInt(s.strip()); } catch (Exception e) { return def; }
    }

    void renderResult(Map<String, Object> ev, Terminal terminal) {
        @SuppressWarnings("unchecked")
        var extra = ev.get("extra") != null ? (Map<String, Object>) ev.get("extra") : Map.<String, Object>of();
        TuiTerminal.println(terminal, "");
        var b = new AttributedStringBuilder();
        b.append("  ══ 诊断完成 ══", TuiTheme.bold(TuiTheme.Role.SUCCESS));
        boolean degraded = "true".equalsIgnoreCase(TuiJson.str(extra, "degraded"));
        if (degraded) b.append("  ⚠ 降级", TuiTheme.bold(TuiTheme.Role.ERROR));
        terminal.writer().println(b.toAnsi());
        b = new AttributedStringBuilder();
        String diagName = TuiJson.str(extra, "tickerName");
        if (!diagName.isBlank())
            b.append("  ").append(diagName, TuiTheme.fg(TuiTheme.Role.TEXT));
        b.append("  决策=", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(TuiJson.str(extra, "decision"), TuiTheme.bold(TuiTheme.Role.SUCCESS));
        b.append("  置信=", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(TuiJson.str(extra, "confidence") + "%", TuiTheme.fg(TuiTheme.Role.TEXT));
        b.append("  仓位=", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(TuiJson.str(extra, "position") + "%", TuiTheme.fg(TuiTheme.Role.TEXT));
        terminal.writer().println(b.toAnsi());

        String keyFactor = TuiJson.str(extra, "keyFactor");
        if (!keyFactor.isBlank()) {
            var kb = new AttributedStringBuilder();
            kb.append("  ★ ", TuiTheme.fg(TuiTheme.Role.WARNING));
            kb.append(keyFactor, TuiTheme.fg(TuiTheme.Role.TEXT));
            terminal.writer().println(kb.toAnsi());
        }
        Object reasoning = extra.get("reasoning");
        if (reasoning != null && !String.valueOf(reasoning).isBlank())
            TuiTerminal.println(terminal, "\u001b[38;5;250m  "
                + String.valueOf(reasoning).replace("\n", "\n  ") + TuiMain.R);
        String plan = TuiJson.str(extra, "investmentPlan");
        if (!plan.isBlank()) {
            TuiTerminal.header(terminal, "执行计划");
            TuiTerminal.println(terminal, TuiMain.DIM + "  " + plan.replace("\n", "\n  ") + TuiMain.R);
        }
        String inv = TuiJson.str(extra, "invalidation");
        if (!inv.isBlank()) {
            TuiTerminal.header(terminal, "失效条件（可证伪）");
            TuiTerminal.println(terminal, TuiMain.DIM + "  " + inv.replace("\n", "\n  ") + TuiMain.R);
        }
        String basis = TuiJson.str(extra, "confidenceBasis");
        if (!basis.isBlank()) {
            TuiTerminal.header(terminal, "置信度依据");
            TuiTerminal.println(terminal, TuiMain.DIM + "  " + basis.replace("\n", "\n  ") + TuiMain.R);
        }
    }

}
