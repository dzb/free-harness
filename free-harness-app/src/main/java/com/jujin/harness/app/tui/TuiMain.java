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
    /** TUI 会话/运行/状态栏状态（B5a 外移；线程可见性保持原语义）。 */
    private final TuiSessionState state = new TuiSessionState();
    /** 对话/诊断流渲染（B5c-1 外移）。 */
    private final TuiChatView chatView;
    /** 审批交互视图（B5c-2 外移）。 */
    private final TuiApprovalView approvals;
    /** 命令分组与分发（B5d 外移）。 */
    private final TuiChatCommands chatCommands;
    private final TuiSystemCommands systemCommands;
    private final TuiSettingsCommands settingsCommands;
    private final TuiCommandRouter router;

    public TuiMain(String baseUrl) {
        this.api = new TuiApiClient(baseUrl);
        this.chatView = new TuiChatView(api, state, this::renderChat);
        this.approvals = new TuiApprovalView(api, state);
        this.approvals.setChatView(chatView);
        this.chatView.setApprovalHandler(approvals::renderApproval);
        this.chatCommands = new TuiChatCommands(api, state, chatView, approvals);
        var research = new TuiResearchCommands(api, state, chatView, approvals);
        var account = new TuiAccountCommands(api, state, chatView, approvals);
        account.setChat(chatCommands);
        this.systemCommands = new TuiSystemCommands(api, state, chatView, approvals);
        this.settingsCommands = new TuiSettingsCommands(api, state, chatView, approvals);
        this.settingsCommands.setSystem(systemCommands);
        var data = new TuiDataCommands(api, state, chatView, approvals);
        this.router = new TuiCommandRouter(
            java.util.List.of(chatCommands, research, account, systemCommands, settingsCommands, data),
            java.util.List.of("/diag", "/val", "/inv", "/bt", "/search", "/alerts", "/pf",
                "/memory", "/roles", "/metrics", "/health", "/tools", "/trace", "/margin",
                "/north", "/setup", "/key", "/web", "/status", "/theme", "/accounts",
                "/account", "/approvals", "/mode", "/backfill", "/coverage", "/new", "/sessions", "/switch",
                "/attach", "/stop", "/help", "/quit"));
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
    static void refreshThemeConstants() {
        GREEN = TuiTheme.GREEN;
        CYAN = TuiTheme.CYAN;
        YELLOW = TuiTheme.YELLOW;
        RED = TuiTheme.RED;
        ACCENT = TuiTheme.ACCENT;
    }

    /** 启动时读取后端持久化的 TUI 偏好（失败保持默认折叠）。 */
    private void loadPrefs() {
        try {
            var r = TuiJson.Json.parse(api.getRaw("/api/settings/tui"));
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
        tui.approvals.setReader(reader0);
        tui.settingsCommands.setReader(reader0);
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
            tui.systemCommands.showStartupStatus(terminal);
        }
        var reader = reader0;
        tui.loadStatus(terminal);
        tui.loadPrefs();
        tui.chatCommands.restoreSession(terminal);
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
                        && TuiApprovalView.approvalActionOf(line) != null) {
                    tui.approvals.respondPending(line, terminal);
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
                TuiTerminal.clearLine(terminal);
                return false;
            }
            int pct = (int) Math.min(99, elapsed * 100 / Math.max(1, timeoutMs));
            long left = Math.max(0, (timeoutMs - elapsed) / 1000);
            TuiTerminal.drawLine(terminal, "  等待后端就绪 " + TuiTerminal.hbar(pct, TuiTerminal.barWidth(terminal, 16))
                + " · 剩 " + left + "s（到点仍可进命令行）");
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                TuiTerminal.clearLine(terminal);
                return false;
            }
            if (api.healthCheck()) {
                TuiTerminal.clearLine(terminal);
                TuiTerminal.println(terminal, GREEN + "  ✓ 后端就绪: " + api.baseUrl() + R);
                return true;
            }
        }
    }

    private void loadStatus(Terminal terminal) {
        try {
            var tools = TuiJson.Json.parse(api.getRaw("/api/tools", 5));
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
            var st = TuiJson.Json.parse(api.getRaw(path, 2));
            online = true;
            busy = Boolean.TRUE.equals(st.get("busy"));
            pending = TuiJson.intOf(st.get("pendingHitl"));
            steers = TuiJson.intOf(st.get("queuedSteers"));
        } catch (Exception ignored) {
            // 状态接口不可达：保留离线降级，不打印错误（下一行命令会重试）
        }
        try {
            String path = "/api/chat/queue?userId=" + ChatAgent.DEFAULT_USER_ID
                + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8);
            if (state.activeSessionId() != null && !state.activeSessionId().isBlank()) {
                path += "&sessionId=" + java.net.URLEncoder.encode(state.activeSessionId(), StandardCharsets.UTF_8);
            }
            var q = TuiJson.Json.parse(api.getRaw(path, 2));
            queueState = TuiJson.str(q, "state");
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



    // ── Tab 补全 ──

    private Completer completer() {
        return (rdr, line, candidates) -> {
            String word = line.word().strip();
            if (word.startsWith("/"))
                for (String cmd : router.commands())
                    if (cmd.startsWith(word)) candidates.add(new Candidate(cmd));
        };
    }

    // ── 命令分发 ──

    private void command(String line, Terminal terminal) throws Exception {
        String[] parts = line.split("\\s+", 4);
        if (parts.length == 0) return;
        router.route(parts[0], parts, terminal);
    }



    // ── 股票解析（代码/名称/简称 → code+name）──

    /**
     * 6 位代码直用（名称经 /api/search 反查）；名称/简称走 /api/search 解析——
     * 唯一命中自动选中，多命中列出供按代码重试。
     *
     * @return {code, name}；解析失败返回 null（错误已打印）
     */


    /** 代码 → 中文名（经 /api/search 反查；失败返回空——不阻塞诊断）。 */


    /** 提示符显示当前账号：local / local[A]。 */
    String promptLabel() {
        return "default".equals(state.activeAccountId()) ? "local" : "local[" + state.activeAccountId() + "]";
    }





    /** /approvals — 重新打开当前会话的挂起审批（刷新/重启/弹窗取消后）。 */


    /** /mode — 会话审批模式（ask/auto/readonly）与「总是允许」记忆条数。 */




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




    // ── 多会话与附件 ──









    /** 启动时恢复当前会话 id（不打印历史——REPL 不刷屏）。 */


    // ── 诊股 SSE 流 ──

    // ── 诊股 SSE 流（live-line 进度条 + 阶段摘要保留）──

    /** 当前原地刷新行（非空 = 下一个永久行打印前要先换行结束它）。 */

    /** GET /api/tools 按 ability 分组渲染（替代 raw JSON dump）。 */


    // ── 角色目录 / 观测 ──

    /** GET /api/roles — RoleCatalog 全集按类别分组渲染。 */


    /** GET /api/metrics — LLM 观测（缓存命中率/token/成本）。 */


    // ── 回测 ──




    // ── 布局 ──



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


    // ── 启动档位判定与准备视图 ───────────────────────────────

    /**
     * 启动状态显示（**零门禁**）：只要后端可达就进 prompt，这里只打印一行观察值。
     *
     * <p>数据就绪度（boot.json / ready）是**展示与后台调度**的信号，不参与任何 UI 阻断
     * （2026-11-19 设计变更）：没配 LLM 也能进主界面，配置走 /setup。
     */


    /** 把 /api/boot/status 中未就绪的自选展开成“代码 + 原因”，供启动页逐只显示。 */








    // ── /key /web /status（密钥闭环 TUI 面）──────────────────

    /**
     * 掩码读取密钥：JLine 的 mask 只在它自己控制回显时生效；pty/某些终端下 tty 仍会
     * 回显明文（实测 `script` 捕获里能看到完整 key）。这里显式关掉本地 ECHO，读完再恢复。
     */


    /** `/key llm|search` — 掩码输入，保存即热生效；输出永不含完整 key。 */


    /**
     * `/backfill <code> [since]` — 显式补数（不依赖模型理解；调 POST /api/data/backfill）。
     * since 缺省 = `collect.historyYears` 的年初对齐值（服务端同一口径，这里只提示）。
     */


    /** `/coverage [code]` — 覆盖与缺口摘要（GET /api/data/coverage）。 */






    /** `/web on|off` — 切换联网并打印状态。 */


    /** `/web test [query]` — GET /api/setup/web-probe，打印 enabled/backend/detail/前几条结果。 */


    /** `/status` — 脱敏展示 LLM / 联网 / 数据就绪度。 */
    /**
     * /setup 的 LLM 向导：已有配置先展示，直接回车保留；否则按供应商目录配置。
     * 模型必须经 {@code /models} 探测或手输；保存后立即做一次真实 chat 请求，
     * 不再出现“保存成功但聊天 401”。
     */








    /** Map<?,?> 的字符串取值（JSON 解析出来的嵌套对象类型是通配的）。 */


    /** `/trace` — 上一轮工具轨迹详情；`/trace on|off` 切换实时展开。 */


    /** `/margin [N] [code]` — 两融余额/融资净买入趋势（市场级，或个股明细）。 */




    /** `/north [N]` — 北向成交额与 N 大活跃股（明确：净流入已停止披露）。 */








    /** 迷你趋势线：8 级块字符；无波动时居中。 */


    /** 按显示宽度补空格（CJK 2 列）。 */




    /**
     * 拉取诊断完成事件（游标增量），有则打印一行提示——异步 {@code run_diagnosis} 的
     * 完成通知在 TUI 侧就靠这个，不阻塞输入。
     */
    private void pollDiagnosisEvents(Terminal terminal) {
        try {
            var d = TuiJson.Json.parse(api.getRaw("/api/diagnosis/events?after=" + state.diagnosisEventCursor(), 3));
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
                    String conf = TuiJson.percent(e.get("confidence"));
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


    /** 离开准备页：通知后端「N 秒后仍未就绪就自动准备」（P2-A，与 WebUI 同一接口）。 */


    // ── 横向进度条 / 档位判定（纯函数，可测） ──────────────


    /** 横向进度条：{@code [████░░░░] 45%}；percent 钳 0–100，width 钳 20–48。 */


    /** 进度条格数：按终端宽度留出前缀/后缀余量，钳 20–48（窄终端也不挤成一条线）。 */


    /** 总进度百分比（与 WebUI 同口径：{@code phases.phases} 各阶段 completed/total 汇总）。 */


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


    /** 自选里是否至少 1 只 K 线可用（非跳过且 klineReady）。 */


    /** C 档阻塞原因（与进度条同屏可见，优先级按「下一步能做什么」排）。 */


    /** 就地刷新一行（{@code \r} + 清整行）——不滚屏。 */




    /** 一行状态条：进度条 + 已就绪 + （可选）阻塞原因。 */








    /** 纯格式化（可单测）：总进度 / 已就绪只数 / 当前阶段。 */




    // ── HTTP ──




}
