package com.jujin.harness.app.tui;
import com.jujin.harness.diagnosis.role.RoleCatalog;

import com.jujin.freeway.commons.json.JsonUtils;
import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.kernel.DataLayout;

/**
 * free-harness TUI — JLine 3 终端客户端（agent 全流程交互面）。
 *
 * <p>布局：彩色状态栏 + 命令补全 + 历史记录 + 行编辑。
 * 纯 HTTP 客户端零业务逻辑——后端是唯一真源。
 * 端口发现/历史文件走 {@link DataLayout}（尊重 HARNESS_DATA_DIR，2026-11-07 前
 * 硬编码 ~/.free-harness 与后端写入路径不同源）。
 */
public final class TuiMain {

    // ── 颜色体系 ──
    static final String R = TuiTheme.RESET;
    static final String DIM = TuiTheme.DIM;
    private static final String BOLD = TuiTheme.BOLD;
    static String GREEN = TuiTheme.GREEN;
    static String CYAN = TuiTheme.CYAN;
    static String YELLOW = TuiTheme.YELLOW;
    static String RED = TuiTheme.RED;
    /** 主色（提示符/标题）。 */
    private static String ACCENT = TuiTheme.ACCENT;

    private static final String[] COMMANDS = {
        "/diag", "/val", "/inv", "/bt", "/search", "/alerts", "/pf", "/memory",
        "/roles", "/metrics", "/health", "/tools", "/trace", "/margin", "/north",
        "/setup", "/key", "/web", "/status", "/theme",
        "/accounts", "/account", "/backfill", "/coverage",
        "/new", "/sessions", "/switch", "/attach", "/stop", "/help", "/quit"
    };

    /** LLM 错误条件 → 终端文案（与前端 ERROR_CONDITION_TEXT 同口径）。 */
    static final Map<String, String> ERROR_CONDITION_TEXT = Map.of(
        "unauthorized", "鉴权失败（API Key 无效或过期）",
        "insufficient-balance", "余额不足，请充值后重试",
        "too-large", "请求体积超限",
        "rate-limited", "触发限流，请稍后重试",
        "server-busy", "服务繁忙，请稍后重试",
        "busy", "上一条消息还在处理中，请稍候或先停止",
        "network", "网络异常，请检查连接",
        "other", "请求失败");

    /** 后端 HTTP 客户端（B5a 外移；URL/鉴权/超时语义不变）。 */
    private final TuiApiClient api;
    /** /setup 需要掩码输入 API Key（main 建好 reader 后赋值）。 */
    private LineReader reader;
    /** TUI 会话/运行/状态栏状态（B5a 外移；线程可见性保持原语义）。 */
    private final TuiSessionState state = new TuiSessionState();
    /** 对话/诊断流渲染（B5c-1 外移）。 */
    private final TuiChatView chatView;

    public TuiMain(String baseUrl) {
        this.api = new TuiApiClient(baseUrl);
        this.chatView = new TuiChatView(api, state, this::renderChat, this::renderApproval);
    }

    /** 渲染结果 data（ChatView 回调）：类型分发与审批卡都走 ChatView。 */
    private void renderChat(Map<String, Object> resp, Terminal terminal, boolean streamed)
            throws Exception {
        chatView.renderChat(resp, terminal, streamed);
    }

    /** 测试/同包：流式 markdown 行输出（B5c-1 渲染状态在 ChatView）。 */
    void emitMarkdownLine(Terminal t, String line) {
        chatView.emitMarkdownLine(t, line);
    }

    /** 测试/同包：表格块收尾（渲染状态在 ChatView）。 */
    void flushTableBlock(Terminal t) {
        chatView.flushTableBlock(t);
    }

    /** 测试/嵌入：切换工具轨迹实时展开（默认折叠）。 */
    void setTraceExpanded(boolean expanded) { state.setTraceExpanded(expanded); }

    /** TuiTheme 的静态字符串需要随主题切换刷新。 */
    private static void refreshThemeConstants() {
        GREEN = TuiTheme.GREEN;
        CYAN = TuiTheme.CYAN;
        YELLOW = TuiTheme.YELLOW;
        RED = TuiTheme.RED;
        ACCENT = TuiTheme.ACCENT;
    }

    /** 启动时读取后端持久化的 TUI 偏好（失败保持默认折叠）。 */
    private void loadPrefs() {
        try {
            var r = Json.parse(api.getRaw("/api/settings/tui"));
            if (r.get("traceExpanded") instanceof Boolean b) state.setTraceExpanded(b);
            if (r.get("activeAccount") instanceof String a && !a.isBlank()) state.setActiveAccountId(a.strip());
            if (r.get("theme") instanceof String th && TuiTheme.setTheme(th)) {
                refreshThemeConstants();
            }
        } catch (Exception ignored) {
            // 偏好读不到不影响使用
        }
    }

    /**
     * 入口 — <b>任何未捕获异常都不许让终端静默闪退</b>：打印一行可读诊断（TERM /
     * {@code System.console()} / 终端宽高），完整栈写 {@code logs/tui-error.log}。
     * 退出码：正常 0；终端不可用 2；其他致命错误 1。
     */
    public static void main(String[] args) {
        try {
            run(args);
        } catch (Throwable t) {
            int code = reportFatal(t);
            System.exit(code);
        }
    }

    private static void run(String[] args) throws Exception {
        String url = null;
        for (int i = 0; i < args.length; i++)
            if ("--url".equals(args[i]) && i + 1 < args.length) url = args[++i];
        if (url == null) url = discoverBaseUrl();

        var tui = new TuiMain(url);
        Terminal terminal = buildTerminal();
        var reader0 = LineReaderBuilder.builder()
            .terminal(terminal)
            .completer(tui.completer())
            .variable(LineReader.HISTORY_FILE,
                DataLayout.dataRoot().resolve("tui_history"))
            .build();
        tui.reader = reader0;
        // 多行输入：软换行续行提示 + Ctrl-J 插入换行；输入随内容增高，超出终端高度由 JLine 滚动
        reader0.setVariable(LineReader.SECONDARY_PROMPT_PATTERN,
            TuiTheme.MUTED + "  … " + TuiTheme.RESET);
        reader0.option(LineReader.Option.BRACKETED_PASTE, true);
        try {
            if (reader0 instanceof org.jline.reader.impl.LineReaderImpl impl) {
                impl.getWidgets().put("fh-insert-newline", () -> {
                    impl.getBuffer().write("\n");
                    impl.redisplay();
                    return true;
                });
                var mainKeys = impl.getKeyMaps().get(LineReader.MAIN);
                if (mainKeys != null) {
                    mainKeys.bind(new org.jline.reader.Reference("fh-insert-newline"),
                        org.jline.keymap.KeyMap.ctrl('J'));
                }
            }
        } catch (Exception ignored) {
            // 自定义键位失败不影响输入（仍可 Ctrl-V Ctrl-J 插入换行）
        }

        tui.loadPrefs();   // 后端已运行时先把主题偏好应用到 banner
        banner(terminal);
        if (isDumb(terminal)) {
            TuiTerminal.hint(terminal, "dumb 终端：无行编辑/补全；如需完整交互请用 TERM=xterm-256color");
        }
        // 后端不可达不再直接 return：等它（进度条 + 按秒重试），到点照样进交互循环
        try {
        // 上限可用 -Dharness.tui.waitBackendMs 覆盖（排障/自动化测试用）
        long waitMs = Long.getLong("harness.tui.waitBackendMs", WAIT_BACKEND_MS);
        if (!tui.waitForBackend(terminal, waitMs)) {
            TuiTerminal.hint(terminal, "后端仍未就绪 — 照常进入命令行（命令会报连接错误）；日志: "
                + DataLayout.logsDir().resolve("backend.log"));
        } else {
            tui.showStartupStatus(terminal);
        }
        var reader = reader0;
        tui.loadStatus(terminal);
        tui.loadPrefs();
        tui.restoreSession(terminal);
        tui.startStatusPoller();
        tui.printStatusBar(terminal);

        while (true) {
            tui.pollDiagnosisEvents(terminal);   // 异步诊断完成通知（有则打印一行）
            try {
                String line = reader.readLine(
                    new AttributedStringBuilder()
                        .append(CYAN + tui.promptLabel() + R + ACCENT + " ❯ " + R).toAnsi());
                if (line == null || line.strip().isEmpty()) continue;
                line = line.strip();
                if (line.startsWith("/")) {
                    if (line.equals("/quit") || line.equals("/q") || line.equals("/exit")) break;
                    tui.command(line, terminal);
                } else if (tui.state.pendingCallId() != null
                        && approvalActionOf(line) != null) {
                    tui.respondPending(line, terminal);
                    tui.markChatFinished();
                } else {
                    tui.chat(line, terminal);
                    tui.markChatFinished();
                }
                tui.printStatusBar(terminal);   // 每条命令/每轮对话后刷新状态行
            } catch (UserInterruptException ignored) {
            } catch (EndOfFileException e) { break;
            } catch (Exception e) {
                TuiTerminal.err(terminal, e.getMessage());
                tui.printStatusBar(terminal);
            }
        }
        TuiTerminal.println(terminal, DIM + "  再见" + R);
        } finally {
            tui.stopStatusPoller();
            // JLine 自己管 raw mode；提前 enterRawMode 会让后续输入失灵（pty 实测）
        }
    }

    // ── 终端构建 / 致命错误 ─────────────────────────────────

    /** 等待后端的上限（按秒重试；到点照样进 prompt，把退出权交给用户）。 */
    static final long WAIT_BACKEND_MS = 180_000L;

    /**
     * 终端构建：system(true) 失败 → 回退 dumb（{@code system(false)}）；
     * 都失败 → 抛出让 main 打印可操作提示（exit 2），绝不把裸栈糊到用户脸上。
     */
    static Terminal buildTerminal() {
        try {
            return TerminalBuilder.builder().system(true).build();
        } catch (Throwable first) {
            try {
                return TerminalBuilder.builder().system(false).build();
            } catch (Throwable second) {
                throw new TerminalUnavailable(
                    "无法创建终端（" + first.getMessage() + " / " + second.getMessage() + "）"
                        + "——请设置 TERM=xterm-256color 后重试，或改用 WebUI: bin/free.sh web",
                    second);
            }
        }
    }

    /** 终端不可用（exit 2）；其余致命错误 exit 1。 */
    static final class TerminalUnavailable extends RuntimeException {
        TerminalUnavailable(String message, Throwable cause) { super(message, cause); }
    }

    /** 打印一行可读诊断 + 完整栈落盘；返回建议退出码。 */
    static int reportFatal(Throwable t) {
        String term = String.valueOf(System.getenv("TERM"));
        boolean hasConsole = System.console() != null;
        String size = "-";
        try {
            var tt = TerminalBuilder.builder().system(true).build();
            size = tt.getWidth() + "x" + tt.getHeight();
        } catch (Throwable ignored) {
            // 终端都建不出来时不追加上下文
        }
        String head = t instanceof TerminalUnavailable
            ? "✗ " + t.getMessage()
            : "✗ TUI 异常退出：" + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        System.err.println(head);
        System.err.println("  诊断: TERM=" + term + " · console=" + (hasConsole ? "有" : "null")
            + " · 终端=" + size);
        Path log = DataLayout.logsDir().resolve("tui-error.log");
        try {
            Files.createDirectories(log.getParent());
            var sw = new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(sw));
            Files.writeString(log, java.time.Instant.now() + " TERM=" + term
                + " console=" + hasConsole + " size=" + size + "\n" + sw,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
            System.err.println("  完整栈: " + log);
        } catch (Throwable writeFail) {
            System.err.println("  （栈写入失败: " + writeFail.getMessage() + "）");
        }
        return t instanceof TerminalUnavailable ? 2 : 1;
    }

    static String discoverBaseUrl() {
        try {
            Path f = DataLayout.ephemeralDir().resolve("http.port");
            if (Files.exists(f)) return "http://127.0.0.1:" + Files.readString(f).strip();
        } catch (Exception ignored) { }
        return "http://127.0.0.1:8080";
    }

    /**
     * 等后端就绪：横向进度条原地刷新 + 按秒重试，最多 {@link #WAIT_BACKEND_MS}。
     * 到点返回 false（调用方打印警告后照样进交互循环）——不再让 TUI 直接退出。
     */
    boolean waitForBackend(Terminal terminal, long timeoutMs) {
        long start = System.currentTimeMillis();
        if (api.healthCheck()) return true;
        TuiTerminal.println(terminal, DIM + "  ● 等待后端就绪: " + api.baseUrl() + R);
        while (true) {
            long elapsed = System.currentTimeMillis() - start;
            if (elapsed >= timeoutMs) {
                clearLine(terminal);
                return false;
            }
            int pct = (int) Math.min(99, elapsed * 100 / Math.max(1, timeoutMs));
            long left = Math.max(0, (timeoutMs - elapsed) / 1000);
            drawLine(terminal, "  等待后端就绪 " + hbar(pct, barWidth(terminal, 16))
                + " · 剩 " + left + "s（到点仍可进命令行）");
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                clearLine(terminal);
                return false;
            }
            if (api.healthCheck()) {
                clearLine(terminal);
                TuiTerminal.println(terminal, GREEN + "  ✓ 后端就绪: " + api.baseUrl() + R);
                return true;
            }
        }
    }

    private void loadStatus(Terminal terminal) {
        try {
            var tools = Json.parse(api.getRaw("/api/tools", 5));
            @SuppressWarnings("unchecked")
            var abilities = (List<Map<String, Object>>) tools.get("abilities");
            state.setToolCount(0);
            if (abilities != null)
                for (var a : abilities)
                    if (a.get("tools") instanceof List<?> tl) state.addToolCount(tl.size());
            var b = new AttributedStringBuilder();
            b.append("  ✓ ", TuiTheme.fg(TuiTheme.Role.SUCCESS));
            b.append("connected · " + abilities.size() + " abilities · " + state.toolCount() + " tools",
                TuiTheme.fg(TuiTheme.Role.MUTED));
            b.append("  ·  ", TuiTheme.fg(TuiTheme.Role.SUBTLE));
            b.append("/help", TuiTheme.fg(TuiTheme.Role.PRIMARY));
            terminal.writer().println(b.toAnsi());
        } catch (Exception ignored) { state.setToolCount(0); }
    }

    /**
     * 命令后的状态行：● 在线 · 账号 · 会话 · 运行中 · 待审批/排队/插话 · /help。
     *
     * <p>只读后台 poller 的快照，绝不在这里发 HTTP——否则每轮对话结束都要多等
     * 两次状态请求，正好破坏状态栏“锦上添花”的定位。启动时先同步取一次。
     */
    void printStatusBar(Terminal terminal) {
        var snap = state.statusSnapshot();
        if (snap == null) snap = fetchStatusSnapshot();   // 仅启动/未 startPoller 的兜底
        if (snap == null) return;
        TuiTerminal.println(terminal, DIM + "  " + TuiStatusLine.render(snap) + R);
    }

    /** 启动后台状态刷新；初始同步取一次，进入 prompt 后每 1.5s 异步更新。 */
    void startStatusPoller() {
        if (state.statusPollerRunning()) return;
        fetchStatusSnapshot();   // 启动首屏需要确定在线/审批，不放在每条命令路径
        state.setStatusPollerRunning(true);
        Thread poller = Thread.ofVirtual().name("tui-status-poller").start(() -> {
            while (state.statusPollerRunning()) {
                try {
                    Thread.sleep(1_500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (!state.statusPollerRunning()) break;
                fetchStatusSnapshot();
            }
        });
        state.setStatusPoller(poller);
    }

    void stopStatusPoller() {
        state.setStatusPollerRunning(false);
        var t = state.statusPoller();
        if (t != null) t.interrupt();
        state.setStatusPoller(null);
    }

    /** 对话刚结束：先本地清掉 busy，避免状态行在 poller 下一次刷新前误报“运行中”。 */
    void markChatFinished() {
        var s = state.statusSnapshot();
        if (s == null) return;
        int pending = s.pendingHitl();
        if (state.pendingCallId() != null && pending == 0) pending = 1;
        if (state.pendingCallId() == null) pending = 0;
        state.setStatusSnapshot(new TuiStatusLine.Snapshot(s.online(), s.account(),
            state.activeSessionId(), false, pending, s.queuedChat(), s.queuedSteers(),
            s.queueState()));
    }

    private TuiStatusLine.Snapshot fetchStatusSnapshot() {
        long now = System.currentTimeMillis();
        boolean sameTarget = state.statusSnapshot() != null
            && java.util.Objects.equals(state.statusSession(), state.activeSessionId())
            && java.util.Objects.equals(state.statusAccount(), state.activeAccountId());
        if (sameTarget && state.statusSnapshot() != null && !state.statusSnapshot().online()
                && now - state.statusFetchedAt() < 5_000L) {
            return state.statusSnapshot();
        }

        boolean online = false;
        boolean busy = false;
        int pending = 0;
        int steers = 0;
        int queued = 0;
        String queueState = "";
        try {
            String path = "/api/chat/status?userId=" + ChatAgent.DEFAULT_USER_ID
                + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8);
            if (state.activeSessionId() != null && !state.activeSessionId().isBlank()) {
                path += "&sessionId=" + java.net.URLEncoder.encode(state.activeSessionId(), StandardCharsets.UTF_8);
            }
            var st = Json.parse(api.getRaw(path, 2));
            online = true;
            busy = Boolean.TRUE.equals(st.get("busy"));
            pending = intOf(st.get("pendingHitl"));
            steers = intOf(st.get("queuedSteers"));
        } catch (Exception ignored) {
            // 状态接口不可达：保留离线降级，不打印错误（下一行命令会重试）
        }
        try {
            String path = "/api/chat/queue?userId=" + ChatAgent.DEFAULT_USER_ID
                + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8);
            if (state.activeSessionId() != null && !state.activeSessionId().isBlank()) {
                path += "&sessionId=" + java.net.URLEncoder.encode(state.activeSessionId(), StandardCharsets.UTF_8);
            }
            var q = Json.parse(api.getRaw(path, 2));
            queueState = str(q, "state");
            queued = ("queued".equals(queueState) || "running".equals(queueState)) ? 1 : 0;
        } catch (Exception ignored) {
            // 队列接口失败不影响状态行主体
        }

        state.setStatusSnapshot(new TuiStatusLine.Snapshot(online,
            "default".equals(state.activeAccountId()) ? "local" : state.activeAccountId(),
            state.activeSessionId(), busy, pending, queued, steers, queueState));
        state.setStatusFetchedAt(now);
        state.setStatusSession(state.activeSessionId());
        state.setStatusAccount(state.activeAccountId());
        return state.statusSnapshot();
    }

    private static int intOf(Object v) {
        if (v instanceof Number n) return Math.max(0, n.intValue());
        try { return v == null ? 0 : Math.max(0, Integer.parseInt(String.valueOf(v))); }
        catch (RuntimeException e) { return 0; }
    }

    // ── Tab 补全 ──

    private Completer completer() {
        return (rdr, line, candidates) -> {
            String word = line.word().strip();
            if (word.startsWith("/"))
                for (String cmd : COMMANDS)
                    if (cmd.startsWith(word)) candidates.add(new Candidate(cmd));
        };
    }

    // ── 命令分发 ──

    private void command(String line, Terminal terminal) throws Exception {
        String[] parts = line.split("\\s+", 4);
        switch (parts[0]) {
            case "/help", "/h" -> help(terminal);
            case "/tools" -> toolsFace(terminal);
            case "/trace" -> traceCommand(parts, terminal);
            case "/margin" -> marginCommand(parts, terminal);
            case "/north" -> northCommand(parts, terminal);
            case "/alerts" -> TuiTerminal.section(terminal, "预警", api.getRaw("/api/alerts"));
            case "/search" -> {
                if (parts.length < 2) { TuiTerminal.hint(terminal, "/search <关键词>"); break; }
                var hits = Json.parse(api.getRaw("/api/diagnosis/search?q="
                    + java.net.URLEncoder.encode(parts[1], StandardCharsets.UTF_8) + "&limit=8"));
                @SuppressWarnings("unchecked")
                var results = (List<Map<String, Object>>) hits.get("results");
                if (results == null || results.isEmpty()) { TuiTerminal.dim(terminal, "  无匹配诊断记录"); break; }
                TuiTerminal.header(terminal, "诊断历史: " + parts[1]);
                for (var r : results) {
                    var b = new AttributedStringBuilder();
                    b.append("  ").append(str(r, "date"), TuiTheme.fg(TuiTheme.Role.MUTED));
                    b.append("  ").append(str(r, "code"), TuiTheme.fg(TuiTheme.Role.INFO));
                    b.append(" ").append(str(r, "name"), TuiTheme.fg(TuiTheme.Role.TEXT));
                    b.append("  [").append(str(r, "decision"), TuiTheme.fg(TuiTheme.Role.WARNING)).append("]");
                    terminal.writer().println(b.toAnsi());
                }
            }
            case "/inv" -> {
                String path = parts.length >= 2 ? "/api/invalidations?code=" + parts[1] : "/api/invalidations";
                var data = Json.parse(api.getRaw(path));
                @SuppressWarnings("unchecked")
                var tickets = (List<Map<String, Object>>) data.get("tickets");
                if (tickets == null || tickets.isEmpty()) { TuiTerminal.dim(terminal, "  暂无验证单"); break; }
                TuiTerminal.header(terminal, "判断验证账本 (" + data.get("count") + " 条)");
                for (var t : tickets) {
                    var b = new AttributedStringBuilder();
                    b.append("  #").append(str(t, "id"), TuiTheme.fg(TuiTheme.Role.INFO));
                    b.append(" ").append(str(t, "code")).append(" ").append(str(t, "name"));
                    b.append(" [").append(str(t, "decision")).append("]");
                    b.append("  ").append(str(t, "verdict"),
                        "pending".equals(str(t, "verdict"))
                            ? TuiTheme.fg(TuiTheme.Role.WARNING)
                            : TuiTheme.fg(TuiTheme.Role.MUTED));
                    terminal.writer().println(b.toAnsi());
                    TuiTerminal.dim(terminal, "    " + str(t, "invalidation"));
                }
            }
            case "/bt" -> {
                if (parts.length < 4) { TuiTerminal.hint(terminal, "/bt <策略> <起YYYY-MM-DD> <止YYYY-MM-DD>"); break; }
                backtest(parts[1], parts[2], parts[3], terminal);
            }
            case "/new" -> {
                var resp = api.postJson("/api/chat/session/new?userId=" + ChatAgent.DEFAULT_USER_ID
                    + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8), Map.of());
                state.setActiveSessionId(str(resp, "sessionId"));
                TuiTerminal.println(terminal, GREEN + "  ✓ 新会话 " + state.activeSessionId() + R);
            }
            case "/sessions" -> listSessions(terminal);
            case "/stop" -> {
                var body = new LinkedHashMap<String, Object>();
                body.put("userId", ChatAgent.DEFAULT_USER_ID);
                body.put("accountId", state.activeAccountId());
                if (state.activeSessionId() != null && !state.activeSessionId().isBlank())
                    body.put("sessionId", state.activeSessionId());
                var resp = api.postJson("/api/chat/stop", body);
                boolean stopped = Boolean.TRUE.equals(resp.get("stopped"));
                @SuppressWarnings("unchecked")
                var st = resp.get("status") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m : Map.<String, Object>of();
                TuiTerminal.println(terminal, (stopped ? GREEN + "  ✓ 已请求停止当前运行" : DIM + "  · 当前没有运行中的对话")
                    + R + DIM + "  pendingHitl=" + str(st, "pendingHitl") + R);
            }
            case "/switch" -> {
                if (parts.length < 2) { TuiTerminal.hint(terminal, "/switch <序号|会话id前缀> — 先 /sessions 查看"); break; }
                switchSession(parts[1], terminal);
            }
            case "/attach" -> {
                if (parts.length < 2) { TuiTerminal.hint(terminal, "/attach <文件路径>（报告/截图 ≤4.5MB）"); break; }
                attachFile(parts[1], terminal);
            }
            case "/val" -> {
                if (parts.length < 2) { TuiTerminal.hint(terminal, "/val <代码|名称|简称> — 估值分位/股息率（get_valuation_history）"); break; }
                String[] stock = resolveStock(parts[1], terminal);
                if (stock == null) break;
                var resp = api.postJson("/api/tools/invoke",
                    Map.of("tool", "get_valuation_history", "args", Map.of("code", stock[0])));
                TuiTerminal.header(terminal, "估值证据 " + stock[1] + "(" + stock[0] + ")");
                TuiTerminal.println(terminal, "  " + str(resp, "result").replace("\n", "\n  "));
            }
            case "/memory" -> {
                var path = parts.length >= 2 ? "/api/memory?code=" + java.net.URLEncoder.encode(parts[1], StandardCharsets.UTF_8)
                                             : "/api/memory/stats";
                var data = Json.parse(api.getRaw(path));
                if (parts.length >= 2) {
                    @SuppressWarnings("unchecked")
                    var entries = (List<Map<String, Object>>) data.get("entries");
                    if (entries == null || entries.isEmpty()) { TuiTerminal.dim(terminal, "  该股无复盘记忆"); break; }
                    TuiTerminal.header(terminal, "复盘记忆 " + parts[1] + " (" + entries.size() + " 条)");
                    for (var e : entries) {
                        var b = new AttributedStringBuilder();
                        b.append("  ").append(str(e, "date"), TuiTheme.fg(TuiTheme.Role.MUTED));
                        b.append(" [").append(str(e, "decision"), TuiTheme.fg(TuiTheme.Role.WARNING)).append("]");
                        b.append(" conf=").append(str(e, "confidence"));
                        b.append(DIM + "  收益 " + str(e, "rawReturn") + " · 持仓 " + str(e, "holdingDays") + R);
                        terminal.writer().println(b.toAnsi());
                        TuiTerminal.dim(terminal, "    " + str(e, "reflection").replace("\n", "\n    "));
                    }
                } else {
                    TuiTerminal.header(terminal, "长期记忆统计");
                    TuiTerminal.metric(terminal, "总条数", str(data, "total"));
                    @SuppressWarnings("unchecked")
                    var byType = (Map<String, Object>) data.get("byType");
                    if (byType != null) for (var e : byType.entrySet()) TuiTerminal.metric(terminal, "  " + e.getKey(), String.valueOf(e.getValue()));
                }
            }
            case "/roles" -> roles(terminal);
            case "/metrics" -> metrics(terminal);
            case "/health" -> {
                var data = Json.parse(api.getRaw("/api/data/readiness"));
                @SuppressWarnings("unchecked")
                var summary = (Map<String, Object>) data.get("summary");
                if (summary == null) { TuiTerminal.dim(terminal, "  readiness 无 summary"); break; }
                int total = Integer.parseInt(str(summary, "totalStocks").isEmpty() ? "0" : str(summary, "totalStocks"));
                TuiTerminal.header(terminal, "数据就绪（universe " + total + " 只）");
                TuiTerminal.row(terminal, "K线有数据", str(summary, "klineHasData"), total);
                TuiTerminal.row(terminal, "K线≥120根", str(summary, "klineEnough120"), total);
                TuiTerminal.row(terminal, "K线新鲜", str(summary, "klineFresh"), total);
                TuiTerminal.row(terminal, "财务有数据", str(summary, "fundHasData"), total);
                TuiTerminal.row(terminal, "新闻有数据", str(summary, "newsHasData"), total);
                TuiTerminal.row(terminal, "新闻新鲜", str(summary, "newsFresh"), total);
                TuiTerminal.row(terminal, "资金流有数据", str(summary, "flowHasData"), total);
                TuiTerminal.row(terminal, "板块热度就绪", str(summary, "sectorHeatReady"), total);
                TuiTerminal.row(terminal, "五维全就绪", str(summary, "allFiveReady"), total);
            }
            case "/theme" -> {
                if (parts.length < 2) {
                    TuiTerminal.header(terminal, "主题");
                    for (var th : TuiTheme.themes()) {
                        TuiTerminal.println(terminal, "  " + th.id + "	" + th.label
                            + (th.id.equals(TuiTheme.themeId()) ? "  * 当前" : ""));
                    }
                    TuiTerminal.dim(terminal, "  切换：/theme "
                        + String.join(" | ", TuiTheme.themes().stream().map(t -> t.id).toList()));
                    break;
                }
                applyTheme(parts[1], terminal);
            }
            case "/accounts" -> accountsCommand(terminal);
            case "/approvals" -> approvalsCommand(terminal);
            case "/mode" -> approvalModeCommand(parts, terminal);
            case "/account" -> {
                if (parts.length < 2) { accountsCommand(terminal); break; }
                switchAccount(parts[1], terminal);
            }
            case "/pf" -> {
                var data = Json.parse(api.getRaw("/api/portfolio?account="
                    + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)));
                TuiTerminal.header(terminal, "持仓（" + str(data, "account") + "）");
                TuiTerminal.metric(terminal, "现金", str(data, "cash"));
                TuiTerminal.metric(terminal, "盈亏", str(data, "pnl") + " (" + str(data, "pnlPct") + ")");
                @SuppressWarnings("unchecked")
                var holdings = (List<Map<String, Object>>) data.get("holdings");
                if (holdings == null || holdings.isEmpty()) TuiTerminal.dim(terminal, "  （空仓）");
                else for (var h : holdings) {
                    var b = new AttributedStringBuilder();
                    b.append("  ").append(str(h, "code"), TuiTheme.fg(TuiTheme.Role.INFO));
                    b.append(" ").append(str(h, "name")).append("  ")
                      .append(str(h, "quantity")).append(" 股 @ ").append(str(h, "cost"));
                    terminal.writer().println(b.toAnsi());
                }
            }
            case "/diag" -> {
                if (parts.length < 2) { TuiTerminal.hint(terminal, "/diag <代码|名称|简称> [风格] [quick|light|full] [账户]"); break; }
                String style = parts.length > 2 ? parts[2] : "value";
                // 日常诊断默认 quick（与前端一致——token 1/5、时长 1/3）；回测/正式记录用 light/full
                String mode = parts.length > 3 ? parts[3] : "quick";
                // 账户上下文（第 4 参缺省 local——与 web/chat 同源；长期记忆按账户召回）
                String account = parts.length > 4 ? parts[4] : state.activeAccountId();
                String[] stock = resolveStock(parts[1], terminal);
                if (stock == null) break;
                String code = stock[0], name = stock[1];
                TuiTerminal.dim(terminal, "  诊股 " + name + "(" + code + ") (" + style + "/" + mode
                    + " · 账户 " + account + ") …");
                chatView.streamSSE("/api/analysis/" + code + "/stream?investStyle=" + style
                    + "&mode=" + mode + "&account=" + java.net.URLEncoder.encode(account, StandardCharsets.UTF_8),
                    terminal);
            }
            case "/setup" -> setup(terminal);
            case "/key" -> keyCommand(parts.length > 1 ? parts[1] : "", terminal);
            case "/web" -> webCommand(parts.length > 1 ? parts[1] : "", terminal);
            case "/status" -> statusCommand(terminal);
            case "/backfill" -> backfillCommand(parts, terminal);
            case "/coverage" -> coverageCommand(parts, terminal);
            default -> TuiTerminal.hint(terminal, "未知命令 " + parts[0] + " — /help 查看");
        }
    }


    // ── 股票解析（代码/名称/简称 → code+name）──

    /**
     * 6 位代码直用（名称经 /api/search 反查）；名称/简称走 /api/search 解析——
     * 唯一命中自动选中，多命中列出供按代码重试。
     *
     * @return {code, name}；解析失败返回 null（错误已打印）
     */
    private String[] resolveStock(String input, Terminal terminal) throws Exception {
        String s = input.strip();
        if (s.matches("\\d{6}")) return new String[]{s, lookupName(s)};
        var hits = Json.parse(api.getRaw("/api/search?q="
            + java.net.URLEncoder.encode(s, StandardCharsets.UTF_8) + "&limit=8"));
        @SuppressWarnings("unchecked")
        var results = (List<Map<String, Object>>) hits.get("results");
        if (results == null || results.isEmpty()) { TuiTerminal.err(terminal, "未找到股票: " + s); return null; }
        var first = results.get(0);
        String code = str(first, "code"), name = str(first, "name");
        if (results.size() > 1) {
            TuiTerminal.dim(terminal, "  多个匹配 — 已选第一个（/search " + s + " 查看全部）：");
            for (var r : results)
                TuiTerminal.dim(terminal, "    " + str(r, "code") + " " + str(r, "name"));
        }
        return new String[]{code, name};
    }

    /** 代码 → 中文名（经 /api/search 反查；失败返回空——不阻塞诊断）。 */
    private String lookupName(String code) {
        try {
            var hits = Json.parse(api.getRaw("/api/search?q="
                + java.net.URLEncoder.encode(code, StandardCharsets.UTF_8) + "&limit=1"));
            @SuppressWarnings("unchecked")
            var results = (List<Map<String, Object>>) hits.get("results");
            if (results != null && !results.isEmpty()) return str(results.get(0), "name");
        } catch (Exception ignored) { }
        return "";
    }

    /** 提示符显示当前账号：local / local[A]。 */
    String promptLabel() {
        return "default".equals(state.activeAccountId()) ? "local" : "local[" + state.activeAccountId() + "]";
    }

    private void applyTheme(String id, Terminal terminal) throws Exception {
        if (!TuiTheme.setTheme(id)) {
            TuiTerminal.err(terminal, "未知主题: " + id + "；可用: "
                + String.join(", ", TuiTheme.themes().stream().map(t -> t.id).toList()));
            return;
        }
        refreshThemeConstants();
        try {
            api.postJson("/api/settings/tui", Map.of("theme", TuiTheme.themeId()));
        } catch (Exception ignored) {
            TuiTerminal.dim(terminal, "  （当前会话已切换，主题偏好保存失败）");
        }
        TuiTerminal.println(terminal, GREEN + "  ✓ 主题: " + TuiTheme.themeLabel()
            + " (" + TuiTheme.themeId() + ")" + R);
    }

    private void accountsCommand(Terminal terminal) throws Exception {
        var data = Json.parse(api.getRaw("/api/accounts"));
        @SuppressWarnings("unchecked")
        var list = (List<Map<String, Object>>) data.get("accounts");
        TuiTerminal.header(terminal, "账号（当前 " + state.activeAccountId() + "）");
        if (list == null || list.isEmpty()) {
            TuiTerminal.dim(terminal, "  暂无账号");
            return;
        }
        for (var a : list) {
            String id = str(a, "id");
            var b = new AttributedStringBuilder();
            b.append(id.equals(state.activeAccountId()) ? "  * " : "    ", TuiTheme.fg(TuiTheme.Role.PRIMARY));
            b.append(str(a, "id"), TuiTheme.fg(TuiTheme.Role.INFO));
            b.append("  ").append(str(a, "name"), TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append("  风格=").append(str(a, "investStyle"));
            b.append("  现金=").append(str(a, "cash"));
            b.append("  初始=").append(str(a, "initialCash"));
            terminal.writer().println(b.toAnsi());
        }
        TuiTerminal.dim(terminal, "  切换：/account <id>");
    }

    /** /approvals — 重新打开当前会话的挂起审批（刷新/重启/弹窗取消后）。 */
    private void approvalsCommand(Terminal terminal) throws Exception {
        if (state.activeSessionId() == null || state.activeSessionId().isEmpty()) {
            TuiTerminal.dim(terminal, "  当前没有活动会话");
            return;
        }
        var data = Json.parse(api.getRaw("/api/chat/hitl/pending?sessionId="
            + java.net.URLEncoder.encode(state.activeSessionId(), StandardCharsets.UTF_8)
            + "&userId=" + java.net.URLEncoder.encode(ChatAgent.DEFAULT_USER_ID, StandardCharsets.UTF_8)
            + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)));
        @SuppressWarnings("unchecked")
        var pending = (List<Map<String, Object>>) data.get("pending");
        if (pending == null || pending.isEmpty()) {
            TuiTerminal.dim(terminal, "  当前会话没有待审批的工具调用");
            return;
        }
        var batch = pending.get(0);
        if (Boolean.TRUE.equals(batch.get("degraded"))) {
            TuiTerminal.dim(terminal, "  ⚠ 这是服务重启前遗留的审批单（执行上下文已丢失，只能查看/拒绝）");
        }
        @SuppressWarnings("unchecked")
        var calls = (List<Map<String, Object>>) batch.get("calls");
        var cards = new ArrayList<Map<String, Object>>();
        if (calls != null) {
            for (var c : calls) {
                if (Boolean.TRUE.equals(c.get("decided"))) continue;
                var card = new LinkedHashMap<String, Object>();
                String tool = str(c, "toolName");
                card.put("callId", str(c, "toolCallId"));
                card.put("toolCallId", str(c, "toolCallId"));
                card.put("toolName", tool);
                card.put("title", ChatAgent.approvalTitle(tool));
                card.put("summary", ChatAgent.approvalSummary(str(c, "toolArgsJson")));
                card.put("argsJson", str(c, "toolArgsJson"));
                card.put("reason", str(c, "reason"));
                card.put("alwaysAsk", Boolean.TRUE.equals(c.get("alwaysAsk")));
                cards.add(card);
            }
        }
        if (cards.isEmpty()) {
            TuiTerminal.dim(terminal, "  本批已全部决策，等待恢复…");
            return;
        }
        // 这条路径没有挂起前的 SSE 上下文：不要继承上一轮/另一批的工具计数。
        state.setTurnToolCount(0);
        state.turnToolCounts().clear();
        state.setDeferredToolCount(0);
        state.deferredToolCounts().clear();
        state.lastToolTrace().clear();
        renderApproval(Map.of("type", "APPROVAL_REQUEST", "sessionId", state.activeSessionId(),
            "cards", cards), terminal);
    }

    /** /mode — 会话审批模式（ask/auto/readonly）与「总是允许」记忆条数。 */
    private void approvalModeCommand(String[] parts, Terminal terminal) throws Exception {
        if (state.activeSessionId() == null || state.activeSessionId().isEmpty()) {
            TuiTerminal.dim(terminal, "  当前没有活动会话");
            return;
        }
        if (parts.length < 2) {
            var data = Json.parse(api.getRaw("/api/chat/approval/mode?sessionId="
                + java.net.URLEncoder.encode(state.activeSessionId(), StandardCharsets.UTF_8)
                + "&userId=" + java.net.URLEncoder.encode(ChatAgent.DEFAULT_USER_ID, StandardCharsets.UTF_8)
                + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)));
            TuiTerminal.header(terminal, "会话审批");
            TuiTerminal.metric(terminal, "模式", str(data, "mode"));
            TuiTerminal.metric(terminal, "已记住的批准", str(data, "remembered"));
            TuiTerminal.dim(terminal, "  切换：/mode ask|auto|readonly");
            TuiTerminal.dim(terminal, "  ask=写操作询问 · auto=自动放行可逆写 · readonly=拒绝一切写");
            return;
        }
        var data = api.postJson("/api/chat/approval/mode",
            Map.of("sessionId", state.activeSessionId(), "mode", parts[1],
                "userId", ChatAgent.DEFAULT_USER_ID, "accountId", state.activeAccountId()));
        TuiTerminal.println(terminal, GREEN + "  ✓ 会话审批模式: " + str(data, "mode")
            + "（已记住 " + str(data, "remembered") + " 条）" + R);
    }

    private void switchAccount(String id, Terminal terminal) throws Exception {
        try {
            Json.parse(api.getRaw("/api/accounts/"
                + java.net.URLEncoder.encode(id, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            TuiTerminal.err(terminal, "账号不存在或不可用: " + id);
            return;
        }
        boolean changed = !id.equals(state.activeAccountId());
        state.setActiveAccountId(id);
        state.setActiveSessionId("");
        try {
            api.postJson("/api/settings/tui", Map.of("activeAccount", id));
        } catch (Exception ignored) {
            TuiTerminal.dim(terminal, "  （当前会话已切换，偏好保存失败）");
        }
        TuiTerminal.println(terminal, GREEN + "  ✓ 当前账号: " + id + R);
        if (changed) restoreSession(terminal);
    }

    // ── chat（含 HITL）──

    private void chat(String message, Terminal terminal) throws Exception {
        // userId 与 web chat 同源（ChatAgent.DEFAULT_USER_ID）——用户画像不因客户端分叉。
        // 流式端点：delta 逐字渲染 + tool 轨迹实时 + result 复用 POST 同形状。
        var ids = new StringBuilder();
        for (var a : state.pendingAttachments()) {
            if (ids.length() > 0) ids.append(',');
            ids.append(a.get("id"));
        }
        var url = new StringBuilder(api.baseUrl()).append("/api/chat/stream?userId=")
            .append(ChatAgent.DEFAULT_USER_ID)
            .append("&message=").append(java.net.URLEncoder.encode(message, StandardCharsets.UTF_8))
            .append("&accountId=").append(java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8));
        if (!state.activeSessionId().isEmpty())
            url.append("&sessionId=").append(java.net.URLEncoder.encode(state.activeSessionId()));
        if (ids.length() > 0)
            url.append("&attachmentIds=").append(java.net.URLEncoder.encode(ids.toString()));
        state.pendingAttachments().clear();
        // 用户输入与 agent 回复之间用长分割线做明确视觉边界。
        TuiTerminal.divider(terminal);
        try {
            chatView.streamChat(url.toString(), terminal);
        } finally {
            TuiTerminal.println(terminal, "");
        }
    }

    // ── 轻量 markdown 渲染（TUI ANSI 子集）──────────────────
    // chat 正文是 markdown（**粗体**/标题/`code`）——原样裸露难看。
    // 渲染策略：delta 行缓冲（遇 \n 渲染该行，保留流式渐进感），
    // 非流式 TEXT 整段渲染。只覆盖子集：标题/粗体/行内 code/列表。

    // ── markdown 表格（块级）─────────────────────────────────
    // 纯逐行渲染必然把表格打散（表头/分隔行/数据行各自成行），所以连续表格行攒成一块
    // 再整块对齐输出。边框只用 ASCII "|" "-"：East Asian Ambiguous 的制表符（│─┌）
    // 在不同终端占 1 或 2 列，会把对齐打歪。列宽按显示宽度算（CJK/全角 2 列，ANSI 0 列）。


    static String fmtTokens(long n) {
        return n >= 1000 ? (n / 1000.0) >= 10 ? String.valueOf(n / 1000) + "k"
            : String.format("%.1fk", n / 1000.0) : String.valueOf(n);
    }

    // ── 多会话与附件 ──

    private void listSessions(Terminal terminal) throws Exception {
        var data = Json.parse(api.getRaw("/api/chat/history?userId=" + ChatAgent.DEFAULT_USER_ID
            + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)));
        @SuppressWarnings("unchecked")
        var sessions = (List<Map<String, Object>>) data.get("sessions");
        if (sessions == null || sessions.isEmpty()) { TuiTerminal.dim(terminal, "  （无会话——直接输入文字开始）"); return; }
        TuiTerminal.header(terminal, "会话 (" + sessions.size() + ")");
        int i = 1;
        for (var ssn : sessions) {
            String sid = str(ssn, "sessionId");
            boolean current = sid.equals(str(data, "current"));
            var b = new AttributedStringBuilder();
            b.append("  ").append(String.valueOf(i), TuiTheme.fg(TuiTheme.Role.SUBTLE));
            b.append(current ? " ● " : "   ", TuiTheme.fg(TuiTheme.Role.SUCCESS));
            b.append(str(ssn, "preview").isEmpty() ? "（新会话）" : str(ssn, "preview"),
                TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append(DIM + "  " + str(ssn, "messageCount") + "条 · " + sid.substring(0, Math.min(13, sid.length())) + R);
            terminal.writer().println(b.toAnsi());
            i++;
        }
        TuiTerminal.dim(terminal, "  /switch <序号> 切换 · /new 新建");
    }

    private void switchSession(String ref, Terminal terminal) throws Exception {
        var data = Json.parse(api.getRaw("/api/chat/history?userId=" + ChatAgent.DEFAULT_USER_ID
            + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)));
        @SuppressWarnings("unchecked")
        var sessions = (List<Map<String, Object>>) data.get("sessions");
        String target = null;
        if (sessions != null) {
            if (ref.matches("\\d+")) {
                int idx = Integer.parseInt(ref);
                if (idx >= 1 && idx <= sessions.size()) target = str(sessions.get(idx - 1), "sessionId");
            } else {
                for (var ssn : sessions)
                    if (str(ssn, "sessionId").startsWith(ref)) { target = str(ssn, "sessionId"); break; }
            }
        }
        if (target == null) { TuiTerminal.err(terminal, "会话不存在: " + ref); return; }
        var resp = api.postJson("/api/chat/session/switch?userId=" + ChatAgent.DEFAULT_USER_ID
            + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)
            + "&sessionId=" + java.net.URLEncoder.encode(target), Map.of());
        state.setActiveSessionId(str(resp, "sessionId"));
        @SuppressWarnings("unchecked")
        var messages = (List<Map<String, Object>>) resp.get("messages");
        TuiTerminal.println(terminal, GREEN + "  ✓ 已切换 " + state.activeSessionId() + "（"
            + (messages != null ? messages.size() : 0) + " 条历史）" + R);
    }

    private void attachFile(String path, Terminal terminal) throws Exception {
        var file = java.nio.file.Path.of(path.strip().replaceAll("^[\"]|[\"]$", ""));
        if (!java.nio.file.Files.isRegularFile(file)) { TuiTerminal.err(terminal, "文件不存在: " + path); return; }
        long size = java.nio.file.Files.size(file);
        if (size > 4_500_000) { TuiTerminal.err(terminal, "文件过大 " + size + "B（上限 4.5MB）"); return; }
        String name = file.getFileName().toString();
        String mime = guessMime(name);
        String b64 = Base64.getEncoder().encodeToString(java.nio.file.Files.readAllBytes(file));
        var resp = api.postJson("/api/chat/attachment",
            Map.of("userId", ChatAgent.DEFAULT_USER_ID, "name", name, "mime", mime, "base64", b64));
        state.pendingAttachments().add(Map.of("id", str(resp, "attachmentId"), "name", str(resp, "name")));
        var b = new AttributedStringBuilder();
        b.append("  📎 ", TuiTheme.fg(TuiTheme.Role.WARNING));
        b.append(str(resp, "name"), TuiTheme.fg(TuiTheme.Role.TEXT));
        b.append(DIM + "（" + str(resp, "kind") + "，待发 " + state.pendingAttachments().size() + " 个）" + R);
        terminal.writer().println(b.toAnsi());
    }

    private static String guessMime(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".md")) return "text/markdown";
        return "application/octet-stream";
    }

    /** 启动时恢复当前会话 id（不打印历史——REPL 不刷屏）。 */
    private void restoreSession(Terminal terminal) {
        try {
            var data = Json.parse(api.getRaw("/api/chat/history?userId=" + ChatAgent.DEFAULT_USER_ID
                + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)));
            String current = str(data, "current");
            state.setActiveSessionId(current);
            if (!current.isEmpty()) {
                TuiTerminal.dim(terminal, "  会话 " + current.substring(0, Math.min(13, current.length()))
                    + " · /sessions 查看 · /new 新建");
            }
        } catch (Exception ignored) { }
    }

    /** 快速回复（弹窗挂起后的回退通道）：y/a/s/n 处理第一张卡，q 取消。 */
    private void respondPending(String input, Terminal terminal) throws Exception {
        String action = approvalActionOf(input);
        if (action == null || "quit".equals(action)) return;
        if ("view".equals(action)) {
            TuiTerminal.dim(terminal, "  输入 /approvals 查看审批卡与完整参数");
            return;
        }
        String callId = state.pendingCallId();
        String sessionId = state.pendingSessionId() == null ? "" : state.pendingSessionId();
        boolean remember = "approve-remember".equals(action);
        String wire = "approve".equals(action) || remember ? "approve" : action;
        var resp = submitDecision(sessionId, callId, wire, remember, commentOf(action), null,
            terminal);
        if ("APPROVAL_REQUEST".equals(str(resp, "type"))) {
            renderApproval(resp, terminal);
        } else {
            state.setPendingCallId(null);
            state.setPendingSessionId(null);
            if (!state.decisionStreamRendered()) chatView.renderChat(resp, terminal, false);
        }
    }

    // ── 审批交互（JLine 阻塞式；批卡片逐张/批量决策）──────────────

    /**
     * 单字符/单词审批输入 → 动作。
     *
     * @return approve | approve-remember | reject | skip | view | quit | null
     */
    static String approvalActionOf(String input) {
        if (input == null) return null;
        String s = input.strip().toLowerCase();
        if (s.isEmpty()) return null;
        return switch (s) {
            case "y", "yes", "approve", "allow", "approve!" -> "approve";
            case "a", "always" -> "approve-remember";
            case "n", "no", "reject", "deny", "x" -> "reject";
            case "s", "skip" -> "skip";
            case "e", "edit" -> "edit";
            case "v", "view" -> "view";
            case "q", "quit", "later" -> "quit";
            default -> null;
        };
    }

    /** 响应里的卡片列表（新协议 cards；旧协议单卡字段回退）。 */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> approvalCards(Map<String, Object> resp) {
        Object raw = resp.get("cards");
        if (raw instanceof List<?> list && !list.isEmpty()) {
            var out = new ArrayList<Map<String, Object>>();
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
            }
            if (!out.isEmpty()) return out;
        }
        String callId = str(resp, "toolCallId");
        if (callId.isBlank()) return List.of();
        var one = new LinkedHashMap<String, Object>();
        one.put("callId", callId);
        one.put("toolCallId", callId);
        one.put("toolName", str(resp, "toolName"));
        one.put("title", str(resp, "toolName"));
        one.put("summary", str(resp, "toolArgsJson"));
        one.put("argsJson", str(resp, "toolArgsJson"));
        one.put("reason", "");
        one.put("alwaysAsk", false);
        return List.of(one);
    }

    private void renderApproval(Map<String, Object> resp, Terminal terminal) throws Exception {
        var cards = approvalCards(resp);
        if (cards.isEmpty()) {
            TuiTerminal.dim(terminal, "  审批单为空（可能已被处理）");
            return;
        }
        approvalFlow(str(resp, "sessionId"), cards, terminal, 0);
    }

    private void approvalFlow(String sessionId, List<Map<String, Object>> cards,
                              Terminal terminal, int depth) throws Exception {
        if (depth > 4) {
            TuiTerminal.dim(terminal, "  审批嵌套过深，已停止自动处理；输入 /approvals 继续");
            markPending(sessionId, cards, terminal);
            return;
        }
        if (cards.size() > 1) {
            printApprovalCards(cards, terminal);
            while (true) {
                String line = askApproval("  共 " + cards.size()
                    + " 张 · [Y]全部批准 [A]全部记住 [i]逐项 [S]全部跳过 [N]全部拒绝 [q]稍后 > ",
                    terminal);
                if (line.strip().equalsIgnoreCase("i")) {
                    var last = applyPerCard(sessionId, cards, terminal);
                    finishApproval(sessionId, last, terminal, depth);
                    return;
                }
                String act = approvalActionOf(line);
                if (act == null) { TuiTerminal.dim(terminal, "  请输入 Y/A/i/S/N/q"); continue; }
                if ("quit".equals(act)) { markPending(sessionId, cards, terminal); return; }
                if ("view".equals(act)) { printApprovalCards(cards, terminal); continue; }
                if ("approve".equals(act) || "approve-remember".equals(act)
                    || "skip".equals(act) || "reject".equals(act)) {
                    var last = applyToAll(sessionId, cards, act, terminal);
                    finishApproval(sessionId, last, terminal, depth);
                    return;
                }
            }
        }
        var last = applyPerCard(sessionId, cards, terminal);
        finishApproval(sessionId, last, terminal, depth);
    }

    /** 全部应用同一个动作；返回最后一次响应（中间响应都是剩余卡片）。 */
    private Map<String, Object> applyToAll(String sessionId, List<Map<String, Object>> cards,
                                           String act, Terminal terminal) throws Exception {
        Map<String, Object> last = null;
        for (var card : cards) {
            boolean remember = "approve-remember".equals(act) && !alwaysAsk(card);
            if ("approve-remember".equals(act) && alwaysAsk(card)) {
                TuiTerminal.dim(terminal, "  ⚠ " + toolOf(card) + " 是高风险操作，不支持总是允许（本次按批准执行）");
            }
            String wire = "approve".equals(act) || "approve-remember".equals(act) ? "approve" : act;
            ack(act, toolOf(card), terminal);
            last = submitDecision(sessionId, callOf(card), wire, remember, commentOf(act), null,
                terminal);
            if (!"APPROVAL_REQUEST".equals(str(last, "type"))) return last;
        }
        return last;
    }

    private Map<String, Object> applyPerCard(String sessionId, List<Map<String, Object>> cards,
                                             Terminal terminal) throws Exception {
        Map<String, Object> last = null;
        var modified = new LinkedHashMap<String, Map<String, Object>>();
        for (int i = 0; i < cards.size(); i++) {
            var card = cards.get(i);
            printApprovalCard(card, i + 1, cards.size(), terminal);
            while (true) {
                var edited = modified.get(callOf(card));
                if (edited != null) {
                    TuiTerminal.dim(terminal, "    参数已修改（" + edited.size() + " 个键）；批准将使用修改值");
                }
                String line = askApproval(
                    "  [y]批准 [a]总是允许 [e]改参数 [s]跳过 [n]拒绝 [v]查看 [q]稍后 > ",
                    terminal);
                String act = approvalActionOf(line);
                if (act == null) { TuiTerminal.dim(terminal, "  请输入 y/a/e/s/n/v/q"); continue; }
                if ("quit".equals(act)) { markPending(sessionId, cards, terminal); return null; }
                if ("view".equals(act)) {
                    TuiTerminal.dim(terminal, "    参数: " + (edited != null
                        ? Json.write(edited) : str(card, "argsJson")));
                    continue;
                }
                if ("edit".equals(act)) {
                    editCardArgs(card, modified, terminal);
                    continue;
                }
                boolean remember = "approve-remember".equals(act);
                if (remember && alwaysAsk(card)) {
                    TuiTerminal.dim(terminal, "  ⚠ 高风险操作不支持总是允许；本次只按批准执行");
                    remember = false;
                }
                String wire = "approve".equals(act) || "approve-remember".equals(act) ? "approve" : act;
                ack(act, toolOf(card), terminal);
                last = submitDecision(sessionId, callOf(card), wire, remember, commentOf(act),
                    modified.get(callOf(card)), terminal);
                break;
            }
            if (!"APPROVAL_REQUEST".equals(str(last, "type"))) return last;
        }
        return last;
    }

    /**
     * 在 JLine 行编辑里修改参数 JSON（预填当前值；空输入取消）。
     * 只接受 JSON 对象——数组/标量/非法 JSON 一律不改，避免把坏参数送进工具。
     */
    private void editCardArgs(Map<String, Object> card,
                              Map<String, Map<String, Object>> modified,
                              Terminal terminal) {
        String callId = callOf(card);
        String current = modified.containsKey(callId)
            ? Json.write(modified.get(callId)) : str(card, "argsJson");
        if (current.isBlank()) current = "{}";
        TuiTerminal.dim(terminal, "  修改参数 JSON（回车保存，空行取消）；未改的键保留原值，置 null 清空该键");
        String line;
        try {
            line = reader != null ? reader.readLine("  > ", null, current) : null;
        } catch (UserInterruptException | EndOfFileException e) {
            line = null;
        }
        if (line == null || line.isBlank()) {
            TuiTerminal.dim(terminal, "  已取消修改");
            return;
        }
        try {
            var parsed = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
            if (parsed == null) {
                TuiTerminal.err(terminal, "参数必须是 JSON 对象（示例：{\"code\":\"600519\"}）");
                return;
            }
            var obj = parsed.toMap();
            modified.put(callId, obj);
            TuiTerminal.dim(terminal, "  ✓ 已修改 " + obj.size() + " 个参数；批准时将使用修改后的值");
        } catch (Exception e) {
            TuiTerminal.err(terminal, "JSON 解析失败: " + e.getMessage());
        }
    }

    private void finishApproval(String sessionId, Map<String, Object> last, Terminal terminal,
                                int depth) throws Exception {
        if (last == null) return;
        if ("APPROVAL_REQUEST".equals(str(last, "type"))) {
            var next = approvalCards(last);
            if (next.isEmpty()) {
                TuiTerminal.dim(terminal, "  审批已提交，等待恢复…");
                return;
            }
            // 新一批（续跑中再次触发）——继续走审批
            approvalFlow(str(last, "sessionId"), next, terminal, depth + 1);
            return;
        }
        state.setPendingCallId(null);
        state.setPendingSessionId(null);
        if (!state.decisionStreamRendered()) chatView.renderChat(last, terminal, false);
    }

    /**
     * 提交单卡决策并消费恢复 SSE。
     * 未齐备的批次只返回剩余卡；最后一张卡才进入流式续跑。
     */
    private Map<String, Object> submitDecision(String sessionId, String callId, String action,
                                               boolean remember, String comment,
                                               Map<String, Object> modifiedArgs,
                                               Terminal terminal) throws Exception {
        var body = new LinkedHashMap<String, Object>();
        body.put("sessionId", sessionId == null ? "" : sessionId);
        body.put("toolCallId", callId);
        body.put("decision", action);
        body.put("userId", ChatAgent.DEFAULT_USER_ID);
        body.put("accountId", state.activeAccountId());
        if (remember) body.put("remember", true);
        if (comment != null && !comment.isBlank()) body.put("comment", comment);
        if (modifiedArgs != null && !modifiedArgs.isEmpty()) {
            body.put("modifiedArgs", modifiedArgs);
        }
        state.setDecisionStreamRendered(false);
        var resp = api.postStream("/api/chat/hitl/respond?stream=1", body,
            Duration.ofMinutes(30));
        if (resp.statusCode() != 200) {
            String errorBody;
            try (var in = resp.body()) {
                errorBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            return Map.of("type", "ERROR",
                "text", "审批失败：HTTP " + resp.statusCode()
                    + (errorBody.isBlank() ? "" : "（" + errorBody.strip() + "）"));
        }
        // 跨版本兼容：旧后端忽略 ?stream=1，仍返回 application/json。
        String contentType = resp.headers().firstValue("Content-Type").orElse("").toLowerCase();
        if (!contentType.contains("text/event-stream")) {
            String raw;
            try (var in = resp.body()) {
                raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (raw.isBlank()) {
                return Map.of("type", "ERROR", "text", "审批恢复没有返回内容");
            }
            var parsed = Json.parse(raw);
            if (parsed.isEmpty()) {
                return Map.of("type", "ERROR", "text", "审批恢复返回无法解析");
            }
            return parsed;
        }
        var waiter = new TuiChatView.SpinWaiter(terminal);
        try {
            waiter.start("等待审批恢复");
            Map<String, Object> result = chatView.readChatStream(resp, terminal, waiter, true);
            return result != null ? result : Map.of("type", "");
        } finally {
            waiter.stop();
        }
    }

    private void ack(String act, String tool, Terminal terminal) {
        boolean ok = act.startsWith("approve");
        var b = new AttributedStringBuilder();
        b.append("  " + (ok ? "✓ " : act.equals("skip") ? "⏭ " : "✗ ")
            + (ok ? "已批准" : act.equals("skip") ? "已跳过" : "已拒绝") + " · ",
            TuiTheme.fg(ok ? TuiTheme.Role.SUCCESS
                : act.equals("skip") ? TuiTheme.Role.WARNING : TuiTheme.Role.ERROR));
        b.append(tool, TuiTheme.fg(TuiTheme.Role.MUTED));
        terminal.writer().println(b.toAnsi());
    }

    private static String commentOf(String act) {
        return switch (act) {
            case "skip" -> "用户选择跳过";
            case "reject" -> "用户拒绝执行";
            default -> "";
        };
    }

    private void printApprovalCards(List<Map<String, Object>> cards, Terminal terminal) {
        for (int i = 0; i < cards.size(); i++) printApprovalCard(cards.get(i), i + 1, cards.size(), terminal);
    }

    private void printApprovalCard(Map<String, Object> card, int idx, int total, Terminal terminal) {
        var b = new AttributedStringBuilder();
        b.append("  ⏸ 需要批准 " + idx + "/" + total + "：", TuiTheme.fg(TuiTheme.Role.WARNING));
        b.append(str(card, "title"), TuiTheme.bold(TuiTheme.Role.WARNING));
        b.append(DIM + " · " + toolOf(card) + R);
        terminal.writer().println(b.toAnsi());
        String summary = str(card, "summary");
        if (!summary.isBlank()) TuiTerminal.dim(terminal, "    参数: " + summary);
        String reason = str(card, "reason");
        if (!reason.isBlank()) TuiTerminal.dim(terminal, "    原因: " + reason);
        if (alwaysAsk(card)) TuiTerminal.dim(terminal, "    ⚠ 高风险操作：每次都需要确认");
    }

    private void markPending(String sessionId, List<Map<String, Object>> cards, Terminal terminal) {
        if (!cards.isEmpty()) {
            state.setPendingCallId(callOf(cards.get(0)));
            state.setPendingSessionId(sessionId);
        }
        TuiTerminal.dim(terminal, "  审批已挂起：输入 y/a/s/n 快速处理，或 /approvals 重新打开");
    }

    static String callOf(Map<String, Object> card) {
        String id = str(card, "callId");
        return id.isBlank() ? str(card, "toolCallId") : id;
    }

    static String toolOf(Map<String, Object> card) {
        return str(card, "toolName");
    }

    static boolean alwaysAsk(Map<String, Object> card) {
        Object v = card.get("alwaysAsk");
        return Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v));
    }

    private String askApproval(String prompt, Terminal terminal) {
        if (reader == null) return "q";
        try {
            String line = reader.readLine(prompt);
            return line == null ? "q" : line.strip();
        } catch (UserInterruptException | EndOfFileException e) {
            return "q";
        }
    }

    // ── 诊股 SSE 流 ──

    // ── 诊股 SSE 流（live-line 进度条 + 阶段摘要保留）──

    /** 当前原地刷新行（非空 = 下一个永久行打印前要先换行结束它）。 */

    /** GET /api/tools 按 ability 分组渲染（替代 raw JSON dump）。 */
    private void toolsFace(Terminal terminal) throws Exception {
        var data = Json.parse(api.getRaw("/api/tools"));
        @SuppressWarnings("unchecked")
        var abilities = (List<Map<String, Object>>) data.get("abilities");
        if (abilities == null || abilities.isEmpty()) { TuiTerminal.dim(terminal, "  工具面为空"); return; }
        TuiTerminal.header(terminal, "agent 工具面（" + abilities.size() + " abilities）");
        for (var a : abilities) {
            var b = new AttributedStringBuilder();
            b.append("  ").append(str(a, "title"), TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append(DIM + " (" + str(a, "id") + ")" + R);
            terminal.writer().println(b.toAnsi());
            TuiTerminal.dim(terminal, "    " + str(a, "whenToUse"));
            if (a.get("tools") instanceof List<?> tools)
                for (var t : tools) {
                    String tn = String.valueOf((t instanceof Map<?, ?> tm) ? tm.get("name") : t);
                    String td = (t instanceof Map<?, ?> tm) ? String.valueOf(tm.get("description")) : "";
                    var tb = new AttributedStringBuilder();
                    tb.append("    ").append(tn, TuiTheme.fg(TuiTheme.Role.ACCENT));
                    if (td.length() > 90) td = td.substring(0, 90) + "…";
                    tb.append(DIM + "  " + td + R);
                    terminal.writer().println(tb.toAnsi());
                }
        }
    }

    // ── 角色目录 / 观测 ──

    /** GET /api/roles — RoleCatalog 全集按类别分组渲染。 */
    private void roles(Terminal terminal) throws Exception {
        var data = Json.parse(api.getRaw("/api/roles"));
        @SuppressWarnings("unchecked")
        var roles = (List<Map<String, Object>>) data.get("roles");
        if (roles == null || roles.isEmpty()) { TuiTerminal.dim(terminal, "  角色目录为空"); return; }
        TuiTerminal.header(terminal, "诊断角色（" + roles.size() + "）— id / prompt 身份 / 职责 / 权限");
        String lastRight = "";
        for (var r : roles) {
            String right = str(r, "right");
            String rightKey = right.contains("：") ? right.substring(0, right.indexOf("：")) : right;
            if (!rightKey.equals(lastRight)) {
                TuiTerminal.dim(terminal, "  ── " + right + " ──");
                lastRight = rightKey;
            }
            var b = new AttributedStringBuilder();
            b.append("  ").append(str(r, "id"), TuiTheme.fg(TuiTheme.Role.INFO));
            b.append("  ").append(str(r, "displayName"), TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append(DIM + " (" + str(r, "identity") + ")" + R);
            terminal.writer().println(b.toAnsi());
            TuiTerminal.dim(terminal, "      " + str(r, "duty"));
        }
        TuiTerminal.dim(terminal, "  铁律：manager 质询无决策 · PM 决策无工具");
    }

    /** GET /api/metrics — LLM 观测（缓存命中率/token/成本）。 */
    private void metrics(Terminal terminal) throws Exception {
        var data = Json.parse(api.getRaw("/api/metrics"));
        TuiTerminal.header(terminal, "运行观测");
        @SuppressWarnings("unchecked")
        var llm = (Map<String, Object>) data.get("llm");
        if (llm != null) {
            var hitPct = llm.get("cacheHitPercent");
            if (hitPct != null && !"‑1".equals(String.valueOf(hitPct)) && !"-1".equals(String.valueOf(hitPct))) {
                var b = new AttributedStringBuilder();
                b.append("  prompt-cache 命中率: ", TuiTheme.fg(TuiTheme.Role.MUTED));
                int pct = ((Number) hitPct).intValue();
                b.append(pct + "%", TuiTheme.fg(pct >= 80 ? TuiTheme.Role.SUCCESS : pct >= 50 ? TuiTheme.Role.WARNING : TuiTheme.Role.ERROR));
                terminal.writer().println(b.toAnsi());
                TuiTerminal.dim(terminal, "    基准：直连官方 ≥80%——显著回落即 prompt 前缀被改动破坏");
            }
            TuiTerminal.metric(terminal, "cache tokens", str(llm, "cacheHitTokens"));
            TuiTerminal.metric(terminal, "prompt tokens", str(llm, "promptTokens"));
            TuiTerminal.metric(terminal, "估算成本", str(llm, "estimatedCost"));
        }
        Object hitRate = data.get("llmCacheHitRate");
        if (hitRate != null) TuiTerminal.metric(terminal, "llmCacheHitRate", String.valueOf(hitRate));
    }

    // ── 回测 ──


    private void backtest(String strategy, String start, String end, Terminal terminal) throws Exception {
        Map<String, Object> resp = api.postJson("/api/backtest/jobs",
            Map.of("strategy", strategy, "start", start, "end", end));
        String id = str(resp, "id");
        TuiTerminal.println(terminal, DIM + "  回测 job: " + id + " — 轮询中…" + R);
        for (int i = 0; i < 120; i++) {
            Thread.sleep(10_000);
            var job = Json.parse(api.getRaw("/api/backtest/jobs/" + id));
            String status = str(job, "status");
            if ("completed".equals(status)) {
                @SuppressWarnings("unchecked")
                var result = job.get("result") != null ? (Map<String, Object>) job.get("result") : Map.<String, Object>of();
                @SuppressWarnings("unchecked")
                var metrics = result.get("metrics") != null ? (Map<String, Object>) result.get("metrics") : Map.<String, Object>of();
                TuiTerminal.header(terminal, "回测完成: " + strategy + " " + start + "→" + end);
                TuiTerminal.metric(terminal, "收益", str(metrics, "totalReturn"));
                TuiTerminal.metric(terminal, "年化", str(metrics, "annualizedReturn"));
                TuiTerminal.metric(terminal, "回撤", str(metrics, "maxDrawdown"));
                TuiTerminal.metric(terminal, "夏普", str(metrics, "sharpe"));
                TuiTerminal.metric(terminal, "胜率", str(metrics, "winRate"));
                TuiTerminal.metric(terminal, "交易数", str(metrics, "totalTrades"));
                return;
            }
            if ("failed".equals(status)) {
                TuiTerminal.println(terminal, RED + "  回测失败: " + str(job, "error") + R);
                return;
            }
            TuiTerminal.print(terminal, DIM + "." + R);
        }
        TuiTerminal.println(terminal, YELLOW + "  轮询超时 — job " + id + " 仍在后台" + R);
    }

    // ── 布局 ──

    private void help(Terminal t) {
        TuiTerminal.header(t, "命令");
        record Item(String group, String cmd, String desc) {}
        var items = java.util.List.of(
            new Item("研究", "/diag <代码|名称> [quick|light|full]",
                "流式诊股（默认 quick；支持中文名/简称/风格/账户，含关键因子与失效条件）"),
            new Item("研究", "/val <代码|名称|简称>", "估值证据（PE/PB 分位/股息率）"),
            new Item("研究", "/inv [code]", "判断验证账本"),
            new Item("研究", "/bt <策略> <起> <止>", "提交回测 job"),
            new Item("研究", "/search <关键词>", "诊断历史全文搜索"),
            new Item("研究", "/alerts", "价格预警"),
            new Item("研究", "/pf", "持仓概要"),
            new Item("研究", "/memory [code]", "复盘记忆/长期记忆统计"),
            new Item("研究", "/roles", "诊断角色目录（14 角色）"),
            new Item("研究", "/metrics", "运行观测（缓存命中率/token）"),
            new Item("研究", "/health", "数据就绪（readiness 五维）"),
            new Item("数据", "/backfill <code> [since]",
                "显式补数（异步）：日线+基本面补到 since（缺省按统一窗口）"),
            new Item("数据", "/coverage [code]", "数据覆盖与缺口摘要（最早/最新/覆盖数/缺口段）"),
            new Item("设置", "/setup",
                "设置与数据准备：LLM 供应商/模型 → 联网（可选）→ 生效状态"),
            new Item("设置", "/theme [id]", "切换 TUI 主题（opencode/classic/midnight；记住偏好）"),
            new Item("设置", "/key llm|search", "改密钥（掩码输入，保存即热生效）"),
            new Item("设置", "/web on|off", "打开/关闭联网搜索"),
            new Item("账号", "/accounts", "列出本地账号（* 为当前；自选/持仓/盈亏各自独立）"),
            new Item("设置", "/approvals", "查看并处理当前会话挂起的工具审批"),
            new Item("设置", "/mode [ask|auto|readonly]", "会话审批模式（auto 只自动放行可逆写；readonly 禁写）"),
            new Item("账号", "/account <id>", "切换当前账号；pf/chat/diag 自动使用当前账号"),
            new Item("设置", "/status", "脱敏查看 LLM / 联网 / 数据就绪度"),
            new Item("设置", "/trace [on|off]",
                "查看上一轮工具轨迹；on/off 切换实时展开（默认折叠，记住偏好）"),
            new Item("资金面", "/margin [N] [code]", "两融余额/融资净买入趋势；给 code 查个股明细"),
            new Item("资金面", "/north [N]", "北向成交额与 N 大活跃股（净流入已停止披露，仅活跃度）"),
            new Item("设置", "/tools", "agent 工具面（按 ability 分组）"),
            new Item("会话", "/new", "新建会话"),
            new Item("会话", "/sessions", "会话列表（● = 当前）"),
            new Item("会话", "/switch <序号|id前缀>", "切换会话"),
            new Item("会话", "/attach <路径>", "上传附件（报告/截图，随下一条消息发出）"),
            new Item("会话", "/stop", "停止当前会话的运行（服务端真正中断，不只是关闭流）"),
            new Item("会话", "/quit", "退出"));

        int col = 0;
        for (var it : items) col = Math.max(col, TuiMarkdownRenderer.displayWidth(it.cmd()));
        // 命令列封顶，避免一个超长用法把所有说明推到屏幕很右侧
        col = Math.min(col, 36);
        String group = "";
        for (var it : items) {
            if (!it.group().equals(group)) {
                group = it.group();
                TuiTerminal.println(t, "");
                TuiTerminal.println(t, new AttributedStringBuilder().append("  " + group,
                    TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
            }
            var b = new AttributedStringBuilder();
            b.append("    " + it.cmd(), TuiTheme.fg(TuiTheme.Role.PRIMARY));
            int pad = Math.max(2, col - TuiMarkdownRenderer.displayWidth(it.cmd()) + 2);
            b.append(" ".repeat(pad) + it.desc(), TuiTheme.fg(TuiTheme.Role.MUTED));
            t.writer().println(b.toAnsi());
        }
        TuiTerminal.dim(t, "\n  直接输入文字 = 对话（工具循环 + 审批）");
        TuiTerminal.dim(t, "  Ctrl-J 换行 · Enter 发送 · ↑/↓ 历史 · Tab 补全\n");
    }

    private static void banner(Terminal t) {
        int width = Math.max(28, Math.min(52, TuiMarkdownRenderer.terminalWidth(t) - 4));
        TuiTerminal.println(t, "");
        var b = new AttributedStringBuilder();
        b.append("  free-harness", TuiTheme.bold(TuiTheme.Role.TEXT));
        b.append("  ·  agent terminal\n", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append("  " + "─".repeat(width), TuiTheme.fg(TuiTheme.Role.SUBTLE));
        t.writer().println(b.toAnsi());
    }

    // ── 首启（/setup，幂等）─────────────────────────────────

    /**
     * /setup：检查首启状态；已就绪不动，缺数据触发快速补采（自选 × 近 1 年）并等待。
     * 幂等：采集中重复执行只观察进度；已采数据由 backfill doneCodes 跳过，不会重拉。
     */
    private void setup(Terminal terminal) throws Exception {
        var status = Json.parse(api.getRaw("/api/boot/status"));
        // ① LLM 向导：供应商 → Base URL → Key → 模型（/models 探测）→ 保存 → 真实 chat 校验
        if (reader != null) setupLlm(terminal);
        status = Json.parse(api.getRaw("/api/boot/status"));
        // ② 联网（可选）：开关 + 搜索 Key（回车跳过）
        if (reader != null) {
            try {
                String on = reader.readLine("  启用联网搜索？(y/N): ");
                if (on != null && on.strip().toLowerCase().startsWith("y")) {
                    api.postJson("/api/setup/search", Map.of("enabled", true));
                    TuiTerminal.println(terminal, GREEN + "  ✓ 联网已开启" + R);
                }
                String sk = readSecret(terminal,
                    "  搜索 API Key（可选，回车跳过；配置后走 DeepSeek 搜索）: ");
                if (sk != null && !sk.isBlank()) {
                    api.postJson("/api/setup/search", Map.of("apiKey", sk.strip()));
                    TuiTerminal.println(terminal, GREEN + "  ✓ 搜索 Key 已保存" + R);
                }
            } catch (Exception ignored) {
                // 联网步骤失败不阻断准备流程
            }
        }
        // ③ 生效状态（脱敏）
        try { statusCommand(terminal); } catch (Exception ignored) { }

        if (Boolean.TRUE.equals(status.get("ready"))) {
            terminal.writer().println(new AttributedStringBuilder()
                .append("  ✅ 数据已就绪（无需初始化）", TuiTheme.fg(TuiTheme.Role.SUCCESS)).toAnsi());
            if ("running".equals(backgroundStage(status))) {
                TuiTerminal.dim(terminal, "  后台全市场补数仍在进行（不影响使用）");
            }
            return;
        }
        if ("collecting".equals(str(status, "stage"))) {
            TuiTerminal.dim(terminal, "  初始化已在运行，等待进度…");
        } else {
            TuiTerminal.dim(terminal, "  启动快速初始化：自选 × 近 1 年（已采数据不会重拉）…");
            try {
                api.postJson("/api/boot/start", Map.of());
            } catch (Exception e) {
                TuiTerminal.err(terminal, "启动失败：" + e.getMessage());
                return;
            }
        }
        int consecutiveFailures = 0;
        try {
            for (int i = 0; i < 900; i++) {   // 2s × 900 ≈ 30 分钟
                Thread.sleep(2000);
                Map<String, Object> st;
                try {
                    st = Json.parse(api.getRaw("/api/boot/status"));
                    consecutiveFailures = 0;
                } catch (InterruptedException ie) {
                    throw ie;
                } catch (Exception pollError) {
                    // 单次轮询失败不终止等待：连续 3 次才放弃并提示
                    if (++consecutiveFailures >= 3) {
                        clearLine(terminal);
                        TuiTerminal.hint(terminal, "状态轮询连续失败 3 次（" + pollError.getMessage() + "）——稍后再 /setup");
                        return;
                    }
                    continue;
                }
                // 原地刷新一行（\r + 清行），不滚动刷屏
                drawLine(terminal, statusLine(st, barWidth(terminal, 4), "  "));
                if (Boolean.TRUE.equals(st.get("ready"))) {
                    clearLine(terminal);
                    terminal.writer().println(new AttributedStringBuilder()
                        .append("  ✅ 初始化完成 — 现在可以 /diag <代码>", TuiTheme.fg(TuiTheme.Role.SUCCESS)).toAnsi());
                    return;
                }
                if ("failed".equals(str(st, "stage"))) {
                    clearLine(terminal);
                    terminal.writer().println(RED + "  ✗ " + statusLine(st, barWidth(terminal, 4), "") + R);
                    TuiTerminal.err(terminal, "初始化未完成：" + str(st, "error"));
                    TuiTerminal.hint(terminal, "可重试 /setup（已采数据不会重拉）");
                    return;
                }
                if ("completed".equals(phaseStatus(st))) {
                    clearLine(terminal);
                    TuiTerminal.println(terminal, statusLine(st, barWidth(terminal, 4), "  "));
                    printReadinessIssues(terminal, st);
                    TuiTerminal.hint(terminal, "采集已完成，但仍有股票未就绪 — 按上方原因补数或跳过");
                    return;
                }
            }
        } catch (InterruptedException e) {
            // Ctrl-C 离开准备页 = 跳过（P2-A）：后端在延迟后仍未就绪会自己开始准备
            Thread.currentThread().interrupt();
            deferPreparation();
            throw e;
        }
        TuiTerminal.hint(terminal, "等待超时 — 后台仍在继续，稍后再 /setup 查看");
        deferPreparation();
    }

    // ── 启动档位判定与准备视图 ───────────────────────────────

    /**
     * 启动状态显示（**零门禁**）：只要后端可达就进 prompt，这里只打印一行观察值。
     *
     * <p>数据就绪度（boot.json / ready）是**展示与后台调度**的信号，不参与任何 UI 阻断
     * （2026-11-19 设计变更）：没配 LLM 也能进主界面，配置走 /setup。
     */
    void showStartupStatus(Terminal terminal) {
        Map<String, Object> st = fetchBootStatus();
        if (st == null) return;
        // 后端刚通过 health 时，K线/财报 store 可能还在预热：稍等再判，
        // 避免把“刚启动的几秒”误报成“数据仍在准备”。
        for (int i = 0; i < 12 && !Boolean.TRUE.equals(st.get("ready"))
                && allWatchlistNotReady(st); i++) {
            try { Thread.sleep(250L); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            st = fetchBootStatus();
            if (st == null) return;
        }
        if (Boolean.TRUE.equals(st.get("ready"))) {
            TuiTerminal.println(terminal, GREEN + "  ✓ 数据就绪" + R);
            return;
        }
        TuiTerminal.println(terminal, statusLine(st, barWidth(terminal, 4), "  "));
        printReadinessIssues(terminal, st);
        TuiTerminal.hint(terminal, "数据仍在准备 — 输入 /setup 查看进度或配置密钥");
    }

    record ReadinessIssue(String code, String name, String reason) {}

    /** 把 /api/boot/status 中未就绪的自选展开成“代码 + 原因”，供启动页逐只显示。 */
    static List<ReadinessIssue> readinessIssues(Map<String, Object> status) {
        var out = new ArrayList<ReadinessIssue>();
        Object raw = status != null ? status.get("watchlist") : null;
        if (!(raw instanceof List<?> rows)) return out;
        for (Object o : rows) {
            if (!(o instanceof Map<?, ?> row)) continue;
            if (Boolean.TRUE.equals(row.get("skipped"))) continue;
            boolean kline = Boolean.TRUE.equals(row.get("klineReady"));
            boolean fund = Boolean.TRUE.equals(row.get("fundamentalsReady"));
            if (kline && fund) continue;
            String reason = row.get("notReadyReason") != null
                ? String.valueOf(row.get("notReadyReason")) : "";
            if (reason.isBlank()) {
                var parts = new ArrayList<String>();
                if (!kline) parts.add("日线未就绪");
                if (!fund) parts.add("财报未就绪");
                reason = String.join("；", parts);
            }
            out.add(new ReadinessIssue(
                row.get("code") != null ? String.valueOf(row.get("code")) : "",
                row.get("name") != null ? String.valueOf(row.get("name")) : "",
                reason));
        }
        return out;
    }

    private void printReadinessIssues(Terminal terminal, Map<String, Object> status) {
        var issues = readinessIssues(status);
        int shown = Math.min(issues.size(), 8);
        for (int i = 0; i < shown; i++) {
            var issue = issues.get(i);
            var b = new AttributedStringBuilder();
            b.append("  ! ", TuiTheme.fg(TuiTheme.Role.WARNING));
            b.append(issue.code(), TuiTheme.fg(TuiTheme.Role.INFO));
            b.append(" ").append(issue.name(), TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append("  ").append(issue.reason(), TuiTheme.fg(TuiTheme.Role.MUTED));
            terminal.writer().println(b.toAnsi());
        }
        if (issues.size() > shown) {
            TuiTerminal.dim(terminal, "  … 另有 " + (issues.size() - shown) + " 只未就绪");
        }
    }

    private Map<String, Object> fetchBootStatus() {
        try {
            return Json.parse(api.getRaw("/api/boot/status"));
        } catch (Exception e) {
            return null;   // 状态读不到不影响进界面
        }
    }

    private static boolean allWatchlistNotReady(Map<String, Object> st) {
        Object raw = st.get("watchlist");
        if (!(raw instanceof List<?> list) || list.isEmpty()) return false;
        for (Object o : list) {
            if (o instanceof Map<?, ?> m
                    && Boolean.TRUE.equals(m.get("klineReady"))) return false;
        }
        return true;
    }

    // ── /key /web /status（密钥闭环 TUI 面）──────────────────

    /**
     * 掩码读取密钥：JLine 的 mask 只在它自己控制回显时生效；pty/某些终端下 tty 仍会
     * 回显明文（实测 `script` 捕获里能看到完整 key）。这里显式关掉本地 ECHO，读完再恢复。
     */
    private String readSecret(Terminal terminal, String prompt) throws Exception {
        var saved = terminal.getAttributes();
        try {
            var noEcho = new org.jline.terminal.Attributes(saved);
            noEcho.setLocalFlag(org.jline.terminal.Attributes.LocalFlag.ECHO, false);
            terminal.setAttributes(noEcho);
            return reader.readLine(prompt, '*');
        } finally {
            terminal.setAttributes(saved);
        }
    }

    /** `/key llm|search` — 掩码输入，保存即热生效；输出永不含完整 key。 */
    private void keyCommand(String which, Terminal terminal) throws Exception {
        String target = which == null ? "" : which.strip().toLowerCase();
        if (target.isEmpty()) { TuiTerminal.hint(terminal, "/key llm | /key search"); return; }
        if (!"llm".equals(target) && !"search".equals(target)) {
            TuiTerminal.hint(terminal, "未知目标 " + target + " — 可选 llm / search");
            return;
        }
        String prompt = "  " + (target.equals("llm") ? "LLM" : "搜索") + " API Key（输入不回显，回车跳过）: ";
        String key;
        try {
            key = readSecret(terminal, prompt);
        } catch (Exception e) {
            return;
        }
        if (key == null || key.isBlank()) { TuiTerminal.dim(terminal, "  已跳过"); return; }
        try {
            if ("llm".equals(target)) {
                api.postJson("/api/setup/llm", Map.of("apiKey", key.strip()));
            } else {
                api.postJson("/api/setup/search", Map.of("apiKey", key.strip()));
            }
            TuiTerminal.println(terminal, GREEN + "  ✓ 已保存并热生效" + R);
        } catch (Exception e) {
            TuiTerminal.err(terminal, "保存失败：" + e.getMessage());
        }
    }

    /**
     * `/backfill <code> [since]` — 显式补数（不依赖模型理解；调 POST /api/data/backfill）。
     * since 缺省 = `collect.historyYears` 的年初对齐值（服务端同一口径，这里只提示）。
     */
    private void backfillCommand(String[] parts, Terminal terminal) throws Exception {
        String code = parts.length > 1 ? parts[1].strip() : "";
        if (!code.matches("(?<!\\d)\\d{6}(?!\\d)")) {
            TuiTerminal.hint(terminal, "用法: /backfill <6 位代码> [since YYYY-MM-DD]");
            return;
        }
        String since = parts.length > 2 ? parts[2].strip() : "";
        if (!since.isEmpty() && !since.matches("\\d{4}-\\d{2}-\\d{2}")) {
            TuiTerminal.hint(terminal, "since 需为 YYYY-MM-DD（例如 2015-01-01）");
            return;
        }
        String path = "/api/data/backfill?codes=" + code + "&phases=kline_daily,fundamentals"
            + (since.isEmpty() ? "" : "&since=" + since);
        try {
            var resp = api.postJsonRaw(path);
            if (resp.statusCode() != 200) {
                TuiTerminal.err(terminal, "补数启动失败: HTTP " + resp.statusCode() + " " + brief(resp.body()));
                return;
            }
            TuiTerminal.println(terminal, GREEN + "  ✓ 补数任务已启动（" + code
                + (since.isEmpty() ? "，since 用默认窗口" : "，since " + since) + "）" + R);
            TuiTerminal.dim(terminal, "  异步执行；进度: /coverage " + code + "　或 GET /api/data/backfill/progress");
        } catch (Exception e) {
            TuiTerminal.err(terminal, "补数启动失败: " + e.getMessage());
        }
    }

    /** `/coverage [code]` — 覆盖与缺口摘要（GET /api/data/coverage）。 */
    private void coverageCommand(String[] parts, Terminal terminal) throws Exception {
        String code = parts.length > 1 ? parts[1].strip() : "";
        String path = "/api/data/coverage" + (code.isEmpty() ? "" : "?code=" + code);
        try {
            var data = Json.parse(api.getRaw(path, 20));
            TuiTerminal.header(terminal, code.isEmpty() ? "全市场数据覆盖" : "数据覆盖 " + code);
            for (String topic : List.of("kline", "fundamentals", "news", "fundflow", "announcements")) {
                if (!(data.get(topic) instanceof Map<?, ?> m)) continue;
                var sb = new StringBuilder("  ").append(pad(topic, 14)).append(": ");
                sb.append("最早 ").append(m.get("earliest") != null ? m.get("earliest") : "—")
                  .append(" · 最新 ").append(m.get("latest") != null ? m.get("latest") : "—");
                if (m.get("covered") != null) {
                    sb.append(" · 覆盖 ").append(m.get("covered")).append("/").append(m.get("total"));
                }
                if (m.get("gaps") instanceof Map<?, ?> g && g.get("total") != null) {
                    sb.append(" · 缺口 ").append(g.get("total"));
                }
                if (m.get("note") != null) sb.append("（").append(m.get("note")).append("）");
                TuiTerminal.println(terminal, sb.toString());
            }
            // 单码时把缺口段也列出来（最多 5 段）
            if (!code.isEmpty() && data.get("kline") instanceof Map<?, ?> k
                && k.get("gaps") instanceof Map<?, ?> g && g.get("segments") instanceof List<?> segs) {
                for (Object o : segs.stream().limit(5).toList()) {
                    if (o instanceof Map<?, ?> seg && seg.get("from") != null) {
                        TuiTerminal.dim(terminal, "  缺口段: " + seg.get("from") + " → " + seg.get("to"));
                    } else if (o instanceof Map<?, ?> seg && seg.get("note") != null) {
                        TuiTerminal.dim(terminal, "  " + seg.get("note"));
                    }
                }
            }
        } catch (Exception e) {
            TuiTerminal.err(terminal, "覆盖查询失败：" + e.getMessage());
        }
    }

    private static String pad(String s, int n) {
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < n) sb.append(' ');
        return sb.toString();
    }

    private static String brief(String body) {
        if (body == null) return "";
        String b = body.replaceAll("\s+", " ").strip();
        return b.length() > 160 ? b.substring(0, 160) + "…" : b;
    }

    /** `/web on|off` — 切换联网并打印状态。 */
    private void webCommand(String arg, Terminal terminal) throws Exception {
        String a = arg == null ? "" : arg.strip().toLowerCase();
        if (a.equals("test")) {
            // /web test [query] — 结构化联网自检（不依赖模型选工具）
            String q = arg.strip().length() > 4 ? arg.strip().substring(4).strip() : "";
            webProbe(terminal, q);
            return;
        }
        if (!a.equals("on") && !a.equals("off")) { TuiTerminal.hint(terminal, "/web on | /web off | /web test [query]"); return; }
        try {
            api.postJson("/api/setup/search",
                Map.of("enabled", a.equals("on")));
            TuiTerminal.println(terminal, GREEN + "  ✓ 联网已" + (a.equals("on") ? "开启" : "关闭") + R);
            statusCommand(terminal);
        } catch (Exception e) {
            TuiTerminal.err(terminal, "切换失败：" + e.getMessage());
        }
    }

    /** `/web test [query]` — GET /api/setup/web-probe，打印 enabled/backend/detail/前几条结果。 */
    private void webProbe(Terminal terminal, String query) {
        String q = query == null || query.isBlank() ? "ping" : query.strip();
        try {
            var d = Json.parse(api.getRaw("/api/setup/web-probe?q="
                + java.net.URLEncoder.encode(q, StandardCharsets.UTF_8), 30));
            boolean enabled = Boolean.TRUE.equals(d.get("enabled"));
            boolean ok = Boolean.TRUE.equals(d.get("ok"));
            TuiTerminal.println(terminal, (ok ? GREEN + "  ✓ " : YELLOW + "  ! ")
                + "联网=" + (enabled ? "开" : "关")
                + " · 后端=" + (d.get("backend") != null ? d.get("backend") : "—")
                + " · " + d.get("detail") + R);
            if (d.get("results") instanceof List<?> rs) {
                for (Object o : rs.stream().limit(5).toList()) {
                    if (o instanceof Map<?, ?> r) {
                        TuiTerminal.dim(terminal, "    - " + r.get("title") + "　" + r.get("url"));
                    }
                }
            }
        } catch (Exception e) {
            TuiTerminal.err(terminal, "联网自检失败：" + e.getMessage());
        }
    }

    /** `/status` — 脱敏展示 LLM / 联网 / 数据就绪度。 */
    /**
     * /setup 的 LLM 向导：已有配置先展示，直接回车保留；否则按供应商目录配置。
     * 模型必须经 {@code /models} 探测或手输；保存后立即做一次真实 chat 请求，
     * 不再出现“保存成功但聊天 401”。
     */
    private void setupLlm(Terminal terminal) throws Exception {
        Map<String, Object> st;
        try { st = Json.parse(api.getRaw("/api/setup")); }
        catch (Exception e) { st = Map.of(); }
        Map<?, ?> llm = st.get("llm") instanceof Map<?, ?> m ? m : Map.of();
        boolean configured = Boolean.TRUE.equals(llm.get("configured"));
        String currentProvider = strMap(llm, "providerId");
        String currentBase = strMap(llm, "baseUrl");
        if (configured) {
            TuiTerminal.println(terminal, "  LLM    : " + currentProvider + " · "
                + strMap(llm, "masked") + " · " + strMap(llm, "fastModel")
                + " / " + strMap(llm, "deepModel"));
            String again = reader.readLine("  重新配置 LLM？(y/N): ");
            if (again == null || !again.strip().toLowerCase().startsWith("y")) return;
        }

        List<Map<String, Object>> providers = fetchProviders();
        if (providers.isEmpty()) { TuiTerminal.err(terminal, "provider 列表不可用（后端 /api/setup/providers 无响应）"); return; }
        TuiTerminal.println(terminal, "  选择供应商:");
        for (int i = 0; i < providers.size(); i++) {
            var p = providers.get(i);
            TuiTerminal.println(terminal, "   " + (i + 1) + ") " + str(p, "label")
                + (str(p, "id").equals(currentProvider) ? "  ← 当前" : ""));
        }
        String pick = reader.readLine("  序号或 id [1]: ");
        Map<String, Object> provider = providers.get(0);
        if (pick != null && !pick.isBlank()) {
            String v = pick.strip();
            if (v.matches("\\d+")) {
                int idx = Integer.parseInt(v);
                if (idx >= 1 && idx <= providers.size()) provider = providers.get(idx - 1);
            } else {
                for (var p : providers) {
                    if (str(p, "id").equalsIgnoreCase(v)) { provider = p; break; }
                }
            }
        }
        String pid = str(provider, "id");
        String baseDef = str(provider, "baseUrl");
        String base = reader.readLine("  Base URL"
            + (baseDef.isBlank() ? "" : " [" + baseDef + "]") + ": ");
        if (base == null || base.isBlank()) base = baseDef;
        if (base.isBlank()) { TuiTerminal.err(terminal, "Base URL 不能为空"); return; }

        String key;
        try { key = readSecret(terminal, "  API Key（输入不回显，回车保留现值）: "); }
        catch (Exception e) { key = null; }
        boolean keyOptional = Boolean.TRUE.equals(provider.get("keyOptional"));
        boolean providerChanged = !pid.equals(currentProvider) || !base.equals(currentBase);
        if ((key == null || key.isBlank()) && !configured && !keyOptional) {
            TuiTerminal.dim(terminal, "  未输入 key，跳过 LLM 配置（可稍后 /setup 重来）");
            return;
        }
        if ((key == null || key.isBlank()) && configured && providerChanged && !keyOptional) {
            TuiTerminal.err(terminal, "切换供应商/网关需要输入新 API Key（避免把旧 key 发到新网关）");
            return;
        }

        List<String> models = probeModels(terminal, base, key);
        String fastDef = str(provider, "fastModel");
        String fast = chooseModel(terminal, models, fastDef, "fast");
        if (fast.isBlank()) { TuiTerminal.dim(terminal, "  未选择模型，跳过"); return; }
        String deepDef = str(provider, "deepModel");
        if (deepDef.isBlank()) deepDef = fast;
        String deep = chooseModel(terminal, models, deepDef, "deep");

        var body = new LinkedHashMap<String, Object>();
        body.put("providerId", pid);
        body.put("baseUrl", base);
        if (key != null && !key.isBlank()) body.put("apiKey", key.strip());
        else if (!configured && keyOptional) body.put("apiKey", "local-no-key");
        body.put("fastModel", fast);
        body.put("deepModel", deep.isBlank() ? fast : deep);
        try {
            api.postJson("/api/setup/llm", body);
        } catch (Exception e) {
            TuiTerminal.err(terminal, "LLM 配置保存失败：" + e.getMessage());
            return;
        }
        try {
            var check = api.postJson("/api/setup/test", Map.of("target", "llm"));
            if (Boolean.TRUE.equals(check.get("ok"))) {
                TuiTerminal.println(terminal, GREEN + "  ✓ LLM 已配置并通过真实 chat 校验（"
                    + check.get("detail") + "）" + R);
            } else {
                TuiTerminal.err(terminal, "LLM 已保存，但连通性校验失败：" + check.get("detail"));
                TuiTerminal.dim(terminal, "  可重新 /setup 覆盖；手工改 config.toml/config.json 约 1s 内自动生效");
            }
        } catch (Exception e) {
            TuiTerminal.dim(terminal, "  LLM 已保存；连通性校验请求失败：" + e.getMessage());
        }
    }

    private List<Map<String, Object>> fetchProviders() {
        try {
            var m = Json.parse(api.getRaw("/api/setup/providers"));
            if (m.get("providers") instanceof List<?> list) {
                var out = new ArrayList<Map<String, Object>>();
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> raw)) continue;
                    var item = new LinkedHashMap<String, Object>();
                    raw.forEach((k, v) -> item.put(String.valueOf(k), v));
                    out.add(item);
                }
                return out;
            }
        } catch (Exception ignored) {
            // 端点不可用：返回空表，由调用方提示
        }
        return List.of();
    }

    private List<String> probeModels(Terminal terminal, String base, String key) {
        var body = new LinkedHashMap<String, Object>();
        body.put("baseUrl", base);
        if (key != null && !key.isBlank()) body.put("apiKey", key.strip());
        try {
            var r = api.postJson("/api/setup/models", body);
            var out = new ArrayList<String>();
            if (r.get("models") instanceof List<?> list) {
                for (Object o : list) {
                    if (o != null && !String.valueOf(o).isBlank()) out.add(String.valueOf(o));
                }
            }
            String err = str(r, "error");
            if (!err.isBlank()) TuiTerminal.dim(terminal, "  模型列表探测失败（可手输）: " + err);
            return out;
        } catch (Exception e) {
            TuiTerminal.dim(terminal, "  模型列表探测失败（可手输）: " + e.getMessage());
            return List.of();
        }
    }

    private String chooseModel(Terminal terminal, List<String> models, String def,
                               String label) throws Exception {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (models.isEmpty()) {
                String v = reader.readLine("  输入 " + label + " 模型名"
                    + (def.isBlank() ? "" : " [" + def + "]") + ": ");
                if (v == null || v.isBlank()) {
                    if (!def.isBlank()) return def;
                    TuiTerminal.dim(terminal, "  模型名不能为空");
                    continue;
                }
                return v.strip();
            }
            int show = Math.min(models.size(), 20);
            TuiTerminal.println(terminal, "  可选模型（" + label + "）:");
            for (int i = 0; i < show; i++) {
                TuiTerminal.println(terminal, "   " + (i + 1) + ") " + models.get(i));
            }
            String pick = reader.readLine("  选择 " + label + " 模型（序号/模型名"
                + (def.isBlank() ? "" : "，回车用 " + def) + "）: ");
            if (pick == null || pick.isBlank()) {
                if (!def.isBlank()) return def;
                return models.get(0);
            }
            pick = pick.strip();
            if (pick.matches("\\d+")) {
                int idx = Integer.parseInt(pick);
                if (idx >= 1 && idx <= models.size()) return models.get(idx - 1);
                TuiTerminal.dim(terminal, "  序号超出范围");
                continue;
            }
            return pick;
        }
        return "";
    }

    /** Map<?,?> 的字符串取值（JSON 解析出来的嵌套对象类型是通配的）。 */
    private static String strMap(Map<?, ?> m, String k) {
        Object v = m != null ? m.get(k) : null;
        return v != null ? String.valueOf(v) : "";
    }

    /** `/trace` — 上一轮工具轨迹详情；`/trace on|off` 切换实时展开。 */
    private void traceCommand(String[] parts, Terminal terminal) {
        String arg = parts.length > 1 ? parts[1].strip().toLowerCase() : "";
        if (arg.equals("on") || arg.equals("off")) {
            state.setTraceExpanded(arg.equals("on"));
            try {
                api.postJson("/api/settings/tui", Map.of("traceExpanded", state.traceExpanded()));
                TuiTerminal.println(terminal, GREEN + "  ✓ 工具调用实时展开："
                    + (state.traceExpanded() ? "开" : "关（默认折叠）") + " · 已记住" + R);
            } catch (Exception e) {
                TuiTerminal.println(terminal, GREEN + "  ✓ 工具调用实时展开："
                    + (state.traceExpanded() ? "开" : "关（默认折叠）") + R);
                TuiTerminal.dim(terminal, "  偏好保存失败（本次会话仍生效）: " + e.getMessage());
            }
            return;
        }
        if (!arg.isEmpty()) { TuiTerminal.hint(terminal, "/trace | /trace on|off"); return; }
        TuiTerminal.println(terminal, "  当前：工具轨迹" + (state.traceExpanded() ? "实时展开" : "默认折叠"));
        if (state.lastToolTrace().isEmpty()) { TuiTerminal.dim(terminal, "  上一轮没有工具调用"); return; }
        TuiTerminal.header(terminal, "上一轮工具轨迹（" + state.turnToolCount() + " 次）");
        for (String entry : state.lastToolTrace()) {
            TuiTerminal.println(terminal, TuiTheme.BODY + "  " + entry.replace("\n", "\n  ") + R);
        }
        TuiTerminal.dim(terminal, "  提示: /trace on 可让之后的工具调用实时展开");
    }

    /** `/margin [N] [code]` — 两融余额/融资净买入趋势（市场级，或个股明细）。 */
    private void marginCommand(String[] parts, Terminal terminal) throws Exception {
        int periods = 10;
        String code = null;
        if (parts.length > 1) {
            try { periods = Integer.parseInt(parts[1].strip()); } catch (Exception ignored) { }
            if (parts.length > 2) code = parts[2].strip();
        }
        periods = Math.max(3, Math.min(30, periods));
        String url = "/api/margin?periods=" + periods
            + (code != null && code.matches("\\d{6}") ? "&code=" + code : "");
        Map<String, Object> st;
        try { st = Json.parse(api.getRaw(url)); }
        catch (Exception e) { TuiTerminal.err(terminal, "两融数据不可读：" + e.getMessage()); return; }
        if (st.get("error") != null) { TuiTerminal.err(terminal, "两融数据不可用：" + st.get("error")); return; }
        TuiTerminal.header(terminal, code == null ? "两融 · 沪深两市（T+1）" : "两融 · " + code);
        Map<?, ?> latest = st.get("latest") instanceof Map<?, ?> m ? m : Map.of();
        if (latest.isEmpty()) { TuiTerminal.dim(terminal, "  源端暂无两融数据"); return; }
        int W = TuiMarkdownRenderer.terminalWidth(terminal);
        String balance = fmtYi(dbl(latest.get("financingBalanceYi")));
        String total = fmtYi(dbl(latest.get("totalBalanceYi")));
        String net = signedYi(dbl(latest.get("financingNetYi")));
        String date = strMap(latest, "date");
        String pct = latest.get("financingBalancePct") != null
            ? String.format("%.3f%%", dbl(latest.get("financingBalancePct"))) : null;

        if (W >= 44) {
            var b1 = new AttributedStringBuilder();
            b1.append("  融资余额 ", TuiTheme.fg(TuiTheme.Role.MUTED));
            b1.append(balance, TuiTheme.bold(TuiTheme.Role.STRONG));
            b1.append(" 亿   两融余额 ", TuiTheme.fg(TuiTheme.Role.MUTED));
            b1.append(total, TuiTheme.fg(TuiTheme.Role.TEXT));
            b1.append(" 亿", TuiTheme.fg(TuiTheme.Role.MUTED));
            TuiTerminal.println(terminal, b1.toAnsi());
            var b2 = new AttributedStringBuilder();
            if (pct != null) {
                b2.append("  占流通 " + pct + " · ", TuiTheme.fg(TuiTheme.Role.MUTED));
            }
            b2.append("当日净买入 ", TuiTheme.fg(TuiTheme.Role.MUTED));
            b2.append(net, TuiTheme.bold(dbl(latest.get("financingNetYi")) >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR));
            b2.append(" 亿 · " + date, TuiTheme.fg(TuiTheme.Role.MUTED));
            TuiTerminal.println(terminal, b2.toAnsi());
        } else {
            TuiTerminal.println(terminal, metricLine("融资余额", balance, "亿", TuiTheme.Role.STRONG, true));
            TuiTerminal.println(terminal, metricLine("两融余额", total, "亿", TuiTheme.Role.TEXT, false));
            if (pct != null) TuiTerminal.println(terminal, metricLine("占流通", pct, null, TuiTheme.Role.TEXT, false));
            TuiTheme.Role netColor = dbl(latest.get("financingNetYi")) >= 0
            ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR;
            if (W >= 40) {
                TuiTerminal.println(terminal, metricLine("当日净买入", net, "亿 · " + date, netColor, true));
            } else {
                TuiTerminal.println(terminal, metricLine("当日净买入", net, "亿", netColor, true));
                TuiTerminal.println(terminal, metricLine("日期", date, null, TuiTheme.Role.MUTED, false));
            }
        }

        Map<?, ?> change = st.get("change") instanceof Map<?, ?> m ? m : Map.of();
        if (!change.isEmpty()) {
            String d1 = signedYi(dbl(change.get("d1BalanceYi")));
            String d5 = signedYi(dbl(change.get("d5NetYi")));
            String d10 = signedYi(dbl(change.get("d10NetYi")));
            if (W >= 62) {
                var c = new AttributedStringBuilder();
                c.append("  1日 " + d1 + " 亿 · 5日净买入 " + d5 + " 亿 · 10日净买入 " + d10 + " 亿",
                    TuiTheme.fg(TuiTheme.Role.TEXT));
                TuiTerminal.println(terminal, c.toAnsi());
            } else if (W >= 40) {
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  1日 " + d1 + " 亿 · 5日 " + d5 + " 亿",
                        TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  10日 " + d10 + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
            } else {
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  1日 " + d1 + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  5日 " + d5 + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  10日 " + d10 + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
            }
        }

        @SuppressWarnings("unchecked")
        var history = st.get("history") instanceof List<?> l ? l : List.of();
        var points = new java.util.ArrayList<Map<?, ?>>();
        for (Object o : history) if (o instanceof Map<?, ?> m) points.add(m);
        java.util.Collections.reverse(points);   // 左旧右新
        int shown = Math.min(points.size(), 12);
        if (shown > 0) {
            TuiTerminal.println(terminal, "");
            TuiTerminal.println(terminal, new AttributedStringBuilder()
                .append("  融资净买入（亿，左旧右新）", TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
            double maxAbs = 0;
            for (int i = points.size() - shown; i < points.size(); i++) {
                maxAbs = Math.max(maxAbs, Math.abs(dbl(points.get(i).get("financingNetYi"))));
            }
            int barWidth = Math.max(0, Math.min(26, W - 20));
            for (int i = points.size() - shown; i < points.size(); i++) {
                var p = points.get(i);
                double v = dbl(p.get("financingNetYi"));
                var row = new AttributedStringBuilder();
                row.append("  " + strMap(p, "date").substring(5), TuiTheme.fg(TuiTheme.Role.MUTED));
                row.append(String.format(" %+8.2f  ", v),
                    TuiTheme.fg(v >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR));
                if (barWidth > 0) {
                    int len = maxAbs <= 0 ? 0 : (int) Math.round(Math.abs(v) / maxAbs * barWidth);
                    row.append("█".repeat(Math.max(v == 0 ? 0 : 1, len)),
                        TuiTheme.fg(v >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR));
                }
                TuiTerminal.println(terminal, row.toAnsi());
            }
            if (points.size() >= 2) {
                var spark = new java.util.ArrayList<Double>();
                for (var p : points) spark.add(dbl(p.get("financingBalanceYi")));
                double min = spark.stream().mapToDouble(Double::doubleValue).min().orElse(0);
                double max = spark.stream().mapToDouble(Double::doubleValue).max().orElse(0);
                if (W >= 34) {
                    int maxSpark = Math.max(4, Math.min(spark.size(), W - 22));
                    var tail = spark.subList(spark.size() - maxSpark, spark.size());
                    TuiTerminal.println(terminal, new AttributedStringBuilder()
                        .append("  余额趋势 " + sparkline(tail) + "  ", TuiTheme.fg(TuiTheme.Role.TEXT))
                        .append(String.format("%.0f–%.0f 亿", min, max),
                            TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
                } else {
                    TuiTerminal.println(terminal, new AttributedStringBuilder()
                        .append(String.format("  余额 %.0f→%.0f 亿", spark.get(0), spark.get(spark.size() - 1)),
                            TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                }
            }
            for (String line : TuiMarkdownRenderer.wrapStyledMarkdown(
                "口径：交易所 T+1 汇总；净买入=融资买入-融资偿还，余额变化含其他调整。",
                Math.max(16, W - 2), false)) {
                TuiTerminal.println(terminal, "  " + line);
            }
        }
    }

    private static String metricLine(String label, String value, String suffix,
                                     TuiTheme.Role color, boolean bold) {
        var b = new AttributedStringBuilder();
        b.append("  " + label + " ", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(value, bold ? TuiTheme.bold(color) : TuiTheme.fg(color));
        if (suffix != null) b.append(" " + suffix, TuiTheme.fg(TuiTheme.Role.MUTED));
        return b.toAnsi();
    }

    /** `/north [N]` — 北向成交额与 N 大活跃股（明确：净流入已停止披露）。 */
    private void northCommand(String[] parts, Terminal terminal) throws Exception {
        int top = 10;
        if (parts.length > 1) {
            try { top = Integer.parseInt(parts[1].strip()); } catch (Exception ignored) { }
        }
        top = Math.max(3, Math.min(20, top));
        Map<String, Object> st;
        try { st = Json.parse(api.getRaw("/api/northbound?top=" + top)); }
        catch (Exception e) { TuiTerminal.err(terminal, "北向数据不可读：" + e.getMessage()); return; }
        if (st.get("error") != null) { TuiTerminal.err(terminal, "北向数据不可用：" + st.get("error")); return; }
        int W = TuiMarkdownRenderer.terminalWidth(terminal);
        TuiTerminal.header(terminal, "北向 · 成交口径（沪股通+深股通）");
        String note = str(st, "note");
        var noteLines = TuiMarkdownRenderer.wrapStyledMarkdown(note, Math.max(16, W - 6), false);
        for (int i = 0; i < noteLines.size(); i++) {
            TuiTerminal.println(terminal, i == 0
                ? "  ⚠ " + noteLines.get(i) : "    " + noteLines.get(i));
        }

        Map<?, ?> turnover = st.get("turnover") instanceof Map<?, ?> m ? m : Map.of();
        if (!turnover.isEmpty()) {
            String date = strMap(turnover, "date");
            String total = fmtYi(dbl(turnover.get("totalYi")));
            String sh = fmtYi(dbl(turnover.get("shYi")));
            String sz = fmtYi(dbl(turnover.get("szYi")));
            String deals = String.format("%,d", (long) dbl(turnover.get("totalDeals")));
            if (W >= 56) {
                var b = new AttributedStringBuilder();
                b.append("  " + date + " 成交 ", TuiTheme.fg(TuiTheme.Role.MUTED));
                b.append(total + " 亿", TuiTheme.bold(TuiTheme.Role.STRONG));
                b.append("   沪 " + sh + " / 深 " + sz + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT));
                b.append("   " + deals + " 笔", TuiTheme.fg(TuiTheme.Role.MUTED));
                TuiTerminal.println(terminal, b.toAnsi());
            } else if (W >= 50) {
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  " + date + " 成交 ", TuiTheme.fg(TuiTheme.Role.MUTED))
                    .append(total + " 亿", TuiTheme.bold(TuiTheme.Role.STRONG)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  沪 " + sh + " / 深 " + sz + " 亿 · " + deals + " 笔",
                        TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
            } else {
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  " + date + " 成交 " + total + " 亿",
                        TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  沪 " + sh + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  深 " + sz + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  " + deals + " 笔", TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
            }
        }
        @SuppressWarnings("unchecked")
        var rows = st.get("top") instanceof List<?> l ? l : List.of();
        if (!rows.isEmpty()) {
            TuiTerminal.println(terminal, "");
            TuiTerminal.println(terminal, new AttributedStringBuilder()
                .append("  活跃股（按成交额，亿）", TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
            double max = 0;
            for (Object o : rows) if (o instanceof Map<?, ?> m) max = Math.max(max, dbl(m.get("turnoverYi")));
            int i = 1;
            for (Object o : rows) {
                if (!(o instanceof Map<?, ?> m)) continue;
                double amt = dbl(m.get("turnoverYi"));
                String name = strMap(m, "name");
                String channel = strMap(m, "channel");
                double ch = dbl(m.get("changePct"));
                if (W >= 64) {
                    int barWidth = Math.max(4, Math.min(20, W - 54));
                    var b = new AttributedStringBuilder();
                    b.append(String.format("  %2d ", i++), TuiTheme.fg(TuiTheme.Role.MUTED));
                    b.append(padDisplay(name, 12), TuiTheme.fg(TuiTheme.Role.TEXT));
                    b.append(" " + channel + " ", TuiTheme.fg(TuiTheme.Role.MUTED));
                    b.append(String.format("%6.2f", amt), TuiTheme.fg(TuiTheme.Role.TEXT));
                    int len = max <= 0 ? 0 : (int) Math.round(amt / max * barWidth);
                    b.append("  " + "█".repeat(Math.max(amt > 0 ? 1 : 0, len)),
                        TuiTheme.fg(TuiTheme.Role.PRIMARY));
                    if (m.get("mutualRatio") != null) {
                        b.append(String.format("  占比 %.1f%%", dbl(m.get("mutualRatio"))),
                            TuiTheme.fg(TuiTheme.Role.MUTED));
                    }
                    b.append(String.format("  %+.2f%%", ch),
                        TuiTheme.fg(ch >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR));
                    TuiTerminal.println(terminal, b.toAnsi());
                } else if (W >= 40) {
                    var b1 = new AttributedStringBuilder();
                    b1.append(String.format("  %2d ", i++), TuiTheme.fg(TuiTheme.Role.MUTED));
                    b1.append(name, TuiTheme.fg(TuiTheme.Role.TEXT));
                    b1.append("  " + channel + "  " + String.format("%.2f", amt) + " 亿",
                        TuiTheme.fg(TuiTheme.Role.MUTED));
                    b1.append(String.format("  %+.2f%%", ch),
                        TuiTheme.fg(ch >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR));
                    TuiTerminal.println(terminal, b1.toAnsi());
                    int barWidth = Math.max(4, Math.min(16, W - 24));
                    var b2 = new AttributedStringBuilder();
                    int len = max <= 0 ? 0 : (int) Math.round(amt / max * barWidth);
                    b2.append("      " + "█".repeat(Math.max(amt > 0 ? 1 : 0, len)),
                        TuiTheme.fg(TuiTheme.Role.PRIMARY));
                    if (m.get("mutualRatio") != null) {
                        b2.append(String.format("  占比 %.1f%%", dbl(m.get("mutualRatio"))),
                            TuiTheme.fg(TuiTheme.Role.MUTED));
                    }
                    TuiTerminal.println(terminal, b2.toAnsi());
                } else {
                    TuiTerminal.println(terminal, new AttributedStringBuilder()
                        .append(String.format("  %2d ", i++) + name + " " + channel,
                            TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                    TuiTerminal.println(terminal, new AttributedStringBuilder()
                        .append("     " + String.format("%.2f", amt) + " 亿",
                            TuiTheme.fg(TuiTheme.Role.TEXT))
                        .append(String.format("  %+.2f%%", ch),
                            TuiTheme.fg(ch >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR)).toAnsi());
                    int barWidth = Math.max(4, Math.min(12, W - 18));
                    var b3 = new AttributedStringBuilder();
                    int len = max <= 0 ? 0 : (int) Math.round(amt / max * barWidth);
                    b3.append("     " + "█".repeat(Math.max(amt > 0 ? 1 : 0, len)),
                        TuiTheme.fg(TuiTheme.Role.PRIMARY));
                    if (m.get("mutualRatio") != null) {
                        b3.append(String.format("  占比 %.1f%%", dbl(m.get("mutualRatio"))),
                            TuiTheme.fg(TuiTheme.Role.MUTED));
                    }
                    TuiTerminal.println(terminal, b3.toAnsi());
                }
            }
        }
    }

    private static double dbl(Object v) {
        return v instanceof Number n ? n.doubleValue() : 0;
    }

    private static String fmtYi(double v) {
        return String.format("%,.2f", v);
    }

    private static String signedYi(double v) {
        return String.format("%+,.2f", v);
    }

    /** 迷你趋势线：8 级块字符；无波动时居中。 */
    private static String sparkline(java.util.List<Double> vals) {
        if (vals == null || vals.isEmpty()) return "";
        String chars = "▁▂▃▄▅▆▇█";
        double min = vals.stream().mapToDouble(Double::doubleValue).min().orElse(0);
        double max = vals.stream().mapToDouble(Double::doubleValue).max().orElse(0);
        if (max - min < 1e-9) return String.valueOf(chars.charAt(3)).repeat(vals.size());
        var sb = new StringBuilder();
        for (double v : vals) {
            int idx = (int) Math.round((v - min) / (max - min) * (chars.length() - 1));
            sb.append(chars.charAt(Math.max(0, Math.min(chars.length() - 1, idx))));
        }
        return sb.toString();
    }

    /** 按显示宽度补空格（CJK 2 列）。 */
    private static String padDisplay(String s, int width) {
        int w = TuiMarkdownRenderer.displayWidth(s);
        return w >= width ? s : s + " ".repeat(width - w);
    }

    private void statusCommand(Terminal terminal) throws Exception {
        Map<String, Object> st;
        try {
            st = Json.parse(api.getRaw("/api/setup"));
        } catch (Exception e) {
            TuiTerminal.err(terminal, "设置状态不可读：" + e.getMessage());
            return;
        }
        TuiTerminal.header(terminal, "配置状态");
        Map<?, ?> llm = st.get("llm") instanceof Map<?, ?> m ? m : Map.of();
        TuiTerminal.println(terminal, "  LLM    : " + (Boolean.TRUE.equals(llm.get("configured"))
            ? "已配置 " + llm.get("masked") + " · provider " + llm.get("providerId")
                + " · " + llm.get("fastModel") + " / " + llm.get("deepModel")
                + " · 网关 " + llm.get("baseUrl")
            : "未配置（对话/诊断会提示，其它功能照常）"));

        Map<?, ?> search = st.get("search") instanceof Map<?, ?> m ? m : Map.of();
        Map<?, ?> web = st.get("webTools") instanceof Map<?, ?> m ? m : Map.of();
        Object effective = search.get("effective");
        TuiTerminal.println(terminal, "  联网   : " + (Boolean.TRUE.equals(web.get("enabled")) ? "开" : "关")
            + " · 后端链 " + search.get("backends")
            + " · 生效 " + effective
            + (Boolean.TRUE.equals(search.get("configured"))
                ? " · 搜索 key " + search.get("masked") : " · 未配置搜索密钥（只走 DDG 兜底）"));

        try {
            var boot = Json.parse(api.getRaw("/api/boot/status"));
            TuiTerminal.println(terminal, "  数据   : " + statusLine(boot, barWidth(terminal, 8), ""));
            printReadinessIssues(terminal, boot);
        } catch (Exception e) {
            TuiTerminal.println(terminal, "  数据   : 状态不可读（" + e.getMessage() + "）");
        }
    }

    /**
     * 拉取诊断完成事件（游标增量），有则打印一行提示——异步 {@code run_diagnosis} 的
     * 完成通知在 TUI 侧就靠这个，不阻塞输入。
     */
    private void pollDiagnosisEvents(Terminal terminal) {
        try {
            var d = Json.parse(api.getRaw("/api/diagnosis/events?after=" + state.diagnosisEventCursor(), 3));
            if (d.get("events") instanceof List<?> evs) {
                for (Object o : evs) {
                    if (!(o instanceof Map<?, ?> e)) continue;
                    String code = String.valueOf(e.get("code"));
                    boolean failed = "diagnosis.failed".equals(String.valueOf(e.get("type")));
                    if (failed) {
                        TuiTerminal.err(terminal, "✗ " + code + " 诊断失败"
                            + (e.get("error") != null ? "：" + e.get("error") : ""));
                        continue;
                    }
                    String decision = e.get("decision") != null ? String.valueOf(e.get("decision")) : "—";
                    String conf = percent(e.get("confidence"));
                    terminal.writer().println(new AttributedStringBuilder()
                        .append("  ✓ " + code + " 诊断完成（" + decision
                            + (conf != null ? " · " + conf : "") + "）— 输入 \"" + code + "诊断结果\" 查看",
                            TuiTheme.fg(TuiTheme.Role.SUCCESS)).toAnsi());
                    terminal.flush();
                }
            }
            if (d.get("cursor") instanceof Number n) state.setDiagnosisEventCursor(n.longValue());
        } catch (Exception ignored) {
            // 事件拉取失败不影响输入（下次再试）
        }
    }

    /** 0.82 → "82%"；无法解析 → null。 */
    static String percent(Object v) {
        if (!(v instanceof Number n)) return null;
        double d = n.doubleValue();
        double pct = d <= 1.0 ? d * 100 : d;
        return Math.round(pct) + "%";
    }

    /** 离开准备页：通知后端「N 秒后仍未就绪就自动准备」（P2-A，与 WebUI 同一接口）。 */
    private void deferPreparation() {
        try {
            api.postJson("/api/boot/defer", Map.of());
        } catch (Exception ignored) {
            // 已经要走了，通知失败不拦路
        }
    }

    // ── 横向进度条 / 档位判定（纯函数，可测） ──────────────

    static final int BAR_MIN = 20;
    static final int BAR_MAX = 48;

    /** 横向进度条：{@code [████░░░░] 45%}；percent 钳 0–100，width 钳 20–48。 */
    static String hbar(int percent, int width) {
        int p = Math.max(0, Math.min(100, percent));
        int w = Math.max(BAR_MIN, Math.min(BAR_MAX, width));
        int filled = Math.round(p * w / 100f);
        return "[" + "█".repeat(filled) + "░".repeat(w - filled) + "] " + p + "%";
    }

    /** 进度条格数：按终端宽度留出前缀/后缀余量，钳 20–48（窄终端也不挤成一条线）。 */
    static int barWidth(Terminal terminal, int prefixLen) {
        int cols;
        try { cols = terminal != null ? terminal.getWidth() : 80; } catch (Exception e) { cols = 80; }
        if (cols <= 0) cols = 80;
        return Math.max(BAR_MIN, Math.min(BAR_MAX, cols - prefixLen - 24));
    }

    /** 总进度百分比（与 WebUI 同口径：{@code phases.phases} 各阶段 completed/total 汇总）。 */
    static int overallPercent(Map<String, Object> status) {
        int done = 0;
        int total = 0;
        Object phasesObj = status != null ? status.get("phases") : null;
        if (phasesObj instanceof Map<?, ?> bp && bp.get("phases") instanceof Map<?, ?> phases) {
            for (Object v : phases.values()) {
                if (v instanceof Map<?, ?> p) {
                    int t = num(p.get("total"));
                    if (t > 0) {
                        done += num(p.get("completed"));
                        total += t;
                    }
                }
            }
        }
        return total > 0 ? Math.min(100, done * 100 / total) : 0;
    }

    /** dumb 终端（TERM=dumb / 无 raw mode）：不能等单键，降级为一次性提示。 */
    static boolean isDumb(Terminal terminal) {
        // JLine 的 dumb 回退（system(false)）并不总把 type 报成 "dumb"，环境变量更可靠
        String env = System.getenv("TERM");
        if (env != null && env.equalsIgnoreCase("dumb")) return true;
        try {
            return "dumb".equalsIgnoreCase(String.valueOf(terminal.getType()));
        } catch (Exception e) {
            return true;
        }
    }

    /** 档位：0 = A 就绪；1 = B 可用未就绪；2 = C 不可用。**只用后端 /api/boot/status**。 */
    static int tier(Map<String, Object> status) {
        if (Boolean.TRUE.equals(status != null ? status.get("ready") : null)) return 0;
        return llmConfigured(status) && anyKlineReady(status) ? 1 : 2;
    }

    /** 自选里是否至少 1 只 K 线可用（非跳过且 klineReady）。 */
    static boolean anyKlineReady(Map<String, Object> status) {
        Object wl = status != null ? status.get("watchlist") : null;
        if (!(wl instanceof List<?> rows)) return false;
        for (Object o : rows) {
            if (o instanceof Map<?, ?> w && !Boolean.TRUE.equals(w.get("skipped"))
                && Boolean.TRUE.equals(w.get("klineReady"))) return true;
        }
        return false;
    }

    /** C 档阻塞原因（与进度条同屏可见，优先级按「下一步能做什么」排）。 */
    static String blockingReason(Map<String, Object> status) {
        if (!llmConfigured(status)) return "LLM 未配置";
        if (!anyKlineReady(status)) return "自选无可用数据";
        if (!Boolean.TRUE.equals(status != null ? status.get("benchmarkReady") : null)) return "基准指数缺失";
        return "数据准备中";
    }

    /** 就地刷新一行（{@code \r} + 清整行）——不滚屏。 */
    private static void drawLine(Terminal terminal, String line) {
        terminal.writer().print("\r\u001b[2K" + line);
        terminal.flush();
    }

    private static void clearLine(Terminal terminal) {
        terminal.writer().print("\r\u001b[2K");
        terminal.flush();
    }

    /** 一行状态条：进度条 + 已就绪 + （可选）阻塞原因。 */
    static String statusLine(Map<String, Object> status, int width, String prefix) {
        int pct = overallPercent(status);
        int ready = 0;
        int active = 0;
        Object wl = status != null ? status.get("watchlist") : null;
        if (wl instanceof List<?> rows) {
            for (Object o : rows) {
                if (o instanceof Map<?, ?> w && !Boolean.TRUE.equals(w.get("skipped"))) {
                    active++;
                    if (Boolean.TRUE.equals(w.get("klineReady"))
                        && Boolean.TRUE.equals(w.get("fundamentalsReady"))) ready++;
                }
            }
        }
        String line = prefix + "采集进度 " + hbar(pct, width) + " · 已就绪 " + ready + "/" + active + " 只";
        String reason = blockingReason(status);
        if (tier(status) == 2) line += " · 待配置: " + reason;
        return line;
    }

    private static String phaseStatus(Map<String, Object> status) {
        Object p = status != null ? status.get("phases") : null;
        return p instanceof Map<?, ?> m && m.get("status") != null
            ? String.valueOf(m.get("status")) : "";
    }

    static boolean llmConfigured(Map<String, Object> status) {
        Object llm = status != null ? status.get("llm") : null;
        return llm instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("configured"));
    }

    private static String backgroundStage(Map<String, Object> status) {
        Object bg = status.get("background");
        return bg instanceof Map<?, ?> m && m.get("stage") != null
            ? String.valueOf(m.get("stage")) : "";
    }

    /** 纯格式化（可单测）：总进度 / 已就绪只数 / 当前阶段。 */
    static String formatSetupProgress(Map<String, Object> status) {
        int done = 0;
        int total = 0;
        Object phasesObj = status.get("phases");
        if (phasesObj instanceof Map<?, ?> bp && bp.get("phases") instanceof Map<?, ?> phases) {
            for (Object v : phases.values()) {
                if (v instanceof Map<?, ?> p) {
                    int t = num(p.get("total"));
                    if (t > 0) {
                        done += num(p.get("completed"));
                        total += t;
                    }
                }
            }
        }
        int pct = total > 0 ? Math.min(100, done * 100 / total) : 0;

        int ready = 0;
        int active = 0;
        Object wl = status.get("watchlist");
        if (wl instanceof List<?> rows) {
            for (Object o : rows) {
                if (o instanceof Map<?, ?> w && !Boolean.TRUE.equals(w.get("skipped"))) {
                    active++;
                    if (Boolean.TRUE.equals(w.get("klineReady"))
                        && Boolean.TRUE.equals(w.get("fundamentalsReady"))) ready++;
                }
            }
        }
        String stage = status.get("stage") != null
            ? String.valueOf(status.get("stage")) : "pending";
        return "进度 " + pct + "% · 已就绪 " + ready + "/" + active + " · 阶段 " + stage;
    }

    private static int num(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    // ── HTTP ──

    static final class Json {
        static Map<String, Object> parse(String raw) {
            try {
                var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(raw);
                return obj != null ? obj.toMap() : new java.util.LinkedHashMap<>();
            } catch (Exception e) { return new java.util.LinkedHashMap<>(); }
        }
        static String write(Object o) {
            return com.jujin.freeway.commons.json.JsonUtils.toJson(o);
        }
    }

    static String str(Map<String, Object> m, String k) {
        Object v = m != null ? m.get(k) : null;
        return v != null ? String.valueOf(v) : "";
    }
}
