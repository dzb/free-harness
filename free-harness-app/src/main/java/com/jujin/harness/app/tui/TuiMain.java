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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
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
    private static final String R = TuiTheme.RESET;
    private static final String DIM = TuiTheme.DIM;
    private static final String BOLD = TuiTheme.BOLD;
    private static String GREEN = TuiTheme.GREEN;
    private static String CYAN = TuiTheme.CYAN;
    private static String YELLOW = TuiTheme.YELLOW;
    private static String RED = TuiTheme.RED;
    /** 主色（提示符/标题）。 */
    private static String ACCENT = TuiTheme.ACCENT;
    /** 行内代码色。 */
    private static String CODE = TuiTheme.CODE;
    /** 正文。 */
    private static String BODY = TuiTheme.BODY;
    /** 标题（classic 与加粗不同色）。 */
    private static String HEADING = TuiTheme.HEADING;

    private static final String[] COMMANDS = {
        "/diag", "/val", "/inv", "/bt", "/search", "/alerts", "/pf", "/memory",
        "/roles", "/metrics", "/health", "/tools", "/trace", "/margin", "/north",
        "/setup", "/key", "/web", "/status", "/theme",
        "/accounts", "/account", "/backfill", "/coverage",
        "/new", "/sessions", "/switch", "/attach", "/stop", "/help", "/quit"
    };

    /** LLM 错误条件 → 终端文案（与前端 ERROR_CONDITION_TEXT 同口径）。 */
    private static final Map<String, String> ERROR_CONDITION_TEXT = Map.of(
        "unauthorized", "鉴权失败（API Key 无效或过期）",
        "insufficient-balance", "余额不足，请充值后重试",
        "too-large", "请求体积超限",
        "rate-limited", "触发限流，请稍后重试",
        "server-busy", "服务繁忙，请稍后重试",
        "busy", "上一条消息还在处理中，请稍候或先停止",
        "network", "网络异常，请检查连接",
        "other", "请求失败");

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10)).build();
    private final String baseUrl;
    /** 远程 TUI 的 admin token（HARNESS_ADMIN_TOKEN）；loopback 不需要。 */
    private final String adminToken;
    /** /setup 需要掩码输入 API Key（main 建好 reader 后赋值）。 */
    private LineReader reader;
    private String pendingCallId;
    private String pendingSessionId;
    /** 本次 submitDecision 的最终 result 是否已由 SSE 渲染。 */
    private boolean decisionStreamRendered;
    private int toolCount;
    /** 工具调用是否实时展开（默认折叠；/trace on|off 切换）。 */
    private boolean traceExpanded;
    /** 上一轮工具轨迹（折叠时 RESULT 只打摘要，/trace 展开详情）。 */
    private final List<String> lastToolTrace = new ArrayList<>();
    private int turnToolCount;
    private final LinkedHashMap<String, Integer> turnToolCounts = new LinkedHashMap<>();
    /**
     * 审批挂起前已发生的工具调用。续跑 SSE 是同一轮的第二段流，计数必须接着上一段，
     * 否则摘要只剩审批后的调用；同时在 APPROVAL_REQUEST 时不能先打一次摘要。
     */
    private int deferredToolCount;
    private final LinkedHashMap<String, Integer> deferredToolCounts = new LinkedHashMap<>();
    /** 多会话：当前活动会话（/api/chat/session 生命周期；空 = 未建，首条消息服务端自建）。 */
    private String activeSessionId = "";
    /** 状态行快照：后台 poller 更新，printStatusBar 只读缓存，不阻塞命令/对话。 */
    private volatile TuiStatusLine.Snapshot statusSnapshot;
    private volatile long statusFetchedAt;
    private volatile String statusSession;
    private volatile String statusAccount;
    private volatile boolean statusPollerRunning;
    private Thread statusPoller;

    /** 诊断完成事件游标（/api/diagnosis/events?after=）。 */
    private long diagnosisEventCursor = 0;
    /** 待发附件（/attach 上传后的 id+名），随下一条消息发出后清空。 */
    private final List<Map<String, String>> pendingAttachments = new java.util.ArrayList<>();

    public TuiMain(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String token = System.getProperty("HARNESS_ADMIN_TOKEN");
        if (token == null || token.isBlank()) token = System.getenv("HARNESS_ADMIN_TOKEN");
        this.adminToken = token == null || token.isBlank() ? null : token.strip();
    }

    /** 非 loopback 直连时带 admin token；loopback 加了也无妨。 */
    private HttpRequest.Builder auth(HttpRequest.Builder builder) {
        return adminToken == null ? builder
            : builder.header("Authorization", "Bearer " + adminToken);
    }

    /** 测试/嵌入：切换工具轨迹实时展开（默认折叠）。 */
    void setTraceExpanded(boolean expanded) { this.traceExpanded = expanded; }

    /** TuiTheme 的静态字符串需要随主题切换刷新。 */
    private static void refreshThemeConstants() {
        GREEN = TuiTheme.GREEN;
        CYAN = TuiTheme.CYAN;
        YELLOW = TuiTheme.YELLOW;
        RED = TuiTheme.RED;
        ACCENT = TuiTheme.ACCENT;
        CODE = TuiTheme.CODE;
        BODY = TuiTheme.BODY;
        HEADING = TuiTheme.HEADING;
    }

    /** 启动时读取后端持久化的 TUI 偏好（失败保持默认折叠）。 */
    private void loadPrefs() {
        try {
            var r = Json.parse(getRaw("/api/settings/tui"));
            if (r.get("traceExpanded") instanceof Boolean b) traceExpanded = b;
            if (r.get("activeAccount") instanceof String a && !a.isBlank()) activeAccountId = a.strip();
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
            hint(terminal, "dumb 终端：无行编辑/补全；如需完整交互请用 TERM=xterm-256color");
        }
        // 后端不可达不再直接 return：等它（进度条 + 按秒重试），到点照样进交互循环
        try {
        // 上限可用 -Dharness.tui.waitBackendMs 覆盖（排障/自动化测试用）
        long waitMs = Long.getLong("harness.tui.waitBackendMs", WAIT_BACKEND_MS);
        if (!tui.waitForBackend(terminal, waitMs)) {
            hint(terminal, "后端仍未就绪 — 照常进入命令行（命令会报连接错误）；日志: "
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
                } else if (tui.pendingCallId != null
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
                err(terminal, e.getMessage());
                tui.printStatusBar(terminal);
            }
        }
        println(terminal, DIM + "  再见" + R);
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

    private boolean healthCheck() {
        try {
            return http.send(auth(HttpRequest.newBuilder(URI.create(baseUrl + "/healthz")))
                .timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
        } catch (Exception e) { return false; }
    }

    /**
     * 等后端就绪：横向进度条原地刷新 + 按秒重试，最多 {@link #WAIT_BACKEND_MS}。
     * 到点返回 false（调用方打印警告后照样进交互循环）——不再让 TUI 直接退出。
     */
    boolean waitForBackend(Terminal terminal, long timeoutMs) {
        long start = System.currentTimeMillis();
        if (healthCheck()) return true;
        println(terminal, DIM + "  ● 等待后端就绪: " + baseUrl + R);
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
            if (healthCheck()) {
                clearLine(terminal);
                println(terminal, GREEN + "  ✓ 后端就绪: " + baseUrl + R);
                return true;
            }
        }
    }

    private void loadStatus(Terminal terminal) {
        try {
            var tools = Json.parse(getRaw("/api/tools", 5));
            @SuppressWarnings("unchecked")
            var abilities = (List<Map<String, Object>>) tools.get("abilities");
            toolCount = 0;
            if (abilities != null)
                for (var a : abilities)
                    if (a.get("tools") instanceof List<?> tl) toolCount += tl.size();
            var b = new AttributedStringBuilder();
            b.append("  ✓ ", TuiTheme.fg(TuiTheme.Role.SUCCESS));
            b.append("connected · " + abilities.size() + " abilities · " + toolCount + " tools",
                TuiTheme.fg(TuiTheme.Role.MUTED));
            b.append("  ·  ", TuiTheme.fg(TuiTheme.Role.SUBTLE));
            b.append("/help", TuiTheme.fg(TuiTheme.Role.PRIMARY));
            terminal.writer().println(b.toAnsi());
        } catch (Exception ignored) { toolCount = 0; }
    }

    /**
     * 命令后的状态行：● 在线 · 账号 · 会话 · 运行中 · 待审批/排队/插话 · /help。
     *
     * <p>只读后台 poller 的快照，绝不在这里发 HTTP——否则每轮对话结束都要多等
     * 两次状态请求，正好破坏状态栏“锦上添花”的定位。启动时先同步取一次。
     */
    void printStatusBar(Terminal terminal) {
        var snap = statusSnapshot;
        if (snap == null) snap = fetchStatusSnapshot();   // 仅启动/未 startPoller 的兜底
        if (snap == null) return;
        println(terminal, DIM + "  " + TuiStatusLine.render(snap) + R);
    }

    /** 启动后台状态刷新；初始同步取一次，进入 prompt 后每 1.5s 异步更新。 */
    void startStatusPoller() {
        if (statusPollerRunning) return;
        fetchStatusSnapshot();   // 启动首屏需要确定在线/审批，不放在每条命令路径
        statusPollerRunning = true;
        statusPoller = Thread.ofVirtual().name("tui-status-poller").start(() -> {
            while (statusPollerRunning) {
                try {
                    Thread.sleep(1_500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (!statusPollerRunning) break;
                fetchStatusSnapshot();
            }
        });
    }

    void stopStatusPoller() {
        statusPollerRunning = false;
        var t = statusPoller;
        if (t != null) t.interrupt();
        statusPoller = null;
    }

    /** 对话刚结束：先本地清掉 busy，避免状态行在 poller 下一次刷新前误报“运行中”。 */
    void markChatFinished() {
        var s = statusSnapshot;
        if (s == null) return;
        int pending = s.pendingHitl();
        if (pendingCallId != null && pending == 0) pending = 1;
        if (pendingCallId == null) pending = 0;
        statusSnapshot = new TuiStatusLine.Snapshot(s.online(), s.account(), activeSessionId,
            false, pending, s.queuedChat(), s.queuedSteers(), s.queueState());
    }

    private TuiStatusLine.Snapshot fetchStatusSnapshot() {
        long now = System.currentTimeMillis();
        boolean sameTarget = statusSnapshot != null
            && java.util.Objects.equals(statusSession, activeSessionId)
            && java.util.Objects.equals(statusAccount, activeAccountId);
        if (sameTarget && statusSnapshot != null && !statusSnapshot.online()
                && now - statusFetchedAt < 5_000L) {
            return statusSnapshot;
        }

        boolean online = false;
        boolean busy = false;
        int pending = 0;
        int steers = 0;
        int queued = 0;
        String queueState = "";
        try {
            String path = "/api/chat/status?userId=" + ChatAgent.DEFAULT_USER_ID
                + "&accountId=" + java.net.URLEncoder.encode(activeAccountId, StandardCharsets.UTF_8);
            if (activeSessionId != null && !activeSessionId.isBlank()) {
                path += "&sessionId=" + java.net.URLEncoder.encode(activeSessionId, StandardCharsets.UTF_8);
            }
            var st = Json.parse(getRaw(path, 2));
            online = true;
            busy = Boolean.TRUE.equals(st.get("busy"));
            pending = intOf(st.get("pendingHitl"));
            steers = intOf(st.get("queuedSteers"));
        } catch (Exception ignored) {
            // 状态接口不可达：保留离线降级，不打印错误（下一行命令会重试）
        }
        try {
            String path = "/api/chat/queue?userId=" + ChatAgent.DEFAULT_USER_ID
                + "&accountId=" + java.net.URLEncoder.encode(activeAccountId, StandardCharsets.UTF_8);
            if (activeSessionId != null && !activeSessionId.isBlank()) {
                path += "&sessionId=" + java.net.URLEncoder.encode(activeSessionId, StandardCharsets.UTF_8);
            }
            var q = Json.parse(getRaw(path, 2));
            queueState = str(q, "state");
            queued = ("queued".equals(queueState) || "running".equals(queueState)) ? 1 : 0;
        } catch (Exception ignored) {
            // 队列接口失败不影响状态行主体
        }

        statusSnapshot = new TuiStatusLine.Snapshot(online,
            "default".equals(activeAccountId) ? "local" : activeAccountId,
            activeSessionId, busy, pending, queued, steers, queueState);
        statusFetchedAt = now;
        statusSession = activeSessionId;
        statusAccount = activeAccountId;
        return statusSnapshot;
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
            case "/alerts" -> section(terminal, "预警", getRaw("/api/alerts"));
            case "/search" -> {
                if (parts.length < 2) { hint(terminal, "/search <关键词>"); break; }
                var hits = Json.parse(getRaw("/api/diagnosis/search?q="
                    + java.net.URLEncoder.encode(parts[1], StandardCharsets.UTF_8) + "&limit=8"));
                @SuppressWarnings("unchecked")
                var results = (List<Map<String, Object>>) hits.get("results");
                if (results == null || results.isEmpty()) { dim(terminal, "  无匹配诊断记录"); break; }
                header(terminal, "诊断历史: " + parts[1]);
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
                var data = Json.parse(getRaw(path));
                @SuppressWarnings("unchecked")
                var tickets = (List<Map<String, Object>>) data.get("tickets");
                if (tickets == null || tickets.isEmpty()) { dim(terminal, "  暂无验证单"); break; }
                header(terminal, "判断验证账本 (" + data.get("count") + " 条)");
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
                    dim(terminal, "    " + str(t, "invalidation"));
                }
            }
            case "/bt" -> {
                if (parts.length < 4) { hint(terminal, "/bt <策略> <起YYYY-MM-DD> <止YYYY-MM-DD>"); break; }
                backtest(parts[1], parts[2], parts[3], terminal);
            }
            case "/new" -> {
                var resp = postJson("/api/chat/session/new?userId=" + ChatAgent.DEFAULT_USER_ID
                    + "&accountId=" + java.net.URLEncoder.encode(activeAccountId, StandardCharsets.UTF_8), Map.of());
                activeSessionId = str(resp, "sessionId");
                println(terminal, GREEN + "  ✓ 新会话 " + activeSessionId + R);
            }
            case "/sessions" -> listSessions(terminal);
            case "/stop" -> {
                var body = new LinkedHashMap<String, Object>();
                body.put("userId", ChatAgent.DEFAULT_USER_ID);
                body.put("accountId", activeAccountId);
                if (activeSessionId != null && !activeSessionId.isBlank())
                    body.put("sessionId", activeSessionId);
                var resp = postJson("/api/chat/stop", body);
                boolean stopped = Boolean.TRUE.equals(resp.get("stopped"));
                @SuppressWarnings("unchecked")
                var st = resp.get("status") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m : Map.<String, Object>of();
                println(terminal, (stopped ? GREEN + "  ✓ 已请求停止当前运行" : DIM + "  · 当前没有运行中的对话")
                    + R + DIM + "  pendingHitl=" + str(st, "pendingHitl") + R);
            }
            case "/switch" -> {
                if (parts.length < 2) { hint(terminal, "/switch <序号|会话id前缀> — 先 /sessions 查看"); break; }
                switchSession(parts[1], terminal);
            }
            case "/attach" -> {
                if (parts.length < 2) { hint(terminal, "/attach <文件路径>（报告/截图 ≤4.5MB）"); break; }
                attachFile(parts[1], terminal);
            }
            case "/val" -> {
                if (parts.length < 2) { hint(terminal, "/val <代码|名称|简称> — 估值分位/股息率（get_valuation_history）"); break; }
                String[] stock = resolveStock(parts[1], terminal);
                if (stock == null) break;
                var resp = postJson("/api/tools/invoke",
                    Map.of("tool", "get_valuation_history", "args", Map.of("code", stock[0])));
                header(terminal, "估值证据 " + stock[1] + "(" + stock[0] + ")");
                println(terminal, "  " + str(resp, "result").replace("\n", "\n  "));
            }
            case "/memory" -> {
                var path = parts.length >= 2 ? "/api/memory?code=" + java.net.URLEncoder.encode(parts[1], StandardCharsets.UTF_8)
                                             : "/api/memory/stats";
                var data = Json.parse(getRaw(path));
                if (parts.length >= 2) {
                    @SuppressWarnings("unchecked")
                    var entries = (List<Map<String, Object>>) data.get("entries");
                    if (entries == null || entries.isEmpty()) { dim(terminal, "  该股无复盘记忆"); break; }
                    header(terminal, "复盘记忆 " + parts[1] + " (" + entries.size() + " 条)");
                    for (var e : entries) {
                        var b = new AttributedStringBuilder();
                        b.append("  ").append(str(e, "date"), TuiTheme.fg(TuiTheme.Role.MUTED));
                        b.append(" [").append(str(e, "decision"), TuiTheme.fg(TuiTheme.Role.WARNING)).append("]");
                        b.append(" conf=").append(str(e, "confidence"));
                        b.append(DIM + "  收益 " + str(e, "rawReturn") + " · 持仓 " + str(e, "holdingDays") + R);
                        terminal.writer().println(b.toAnsi());
                        dim(terminal, "    " + str(e, "reflection").replace("\n", "\n    "));
                    }
                } else {
                    header(terminal, "长期记忆统计");
                    metric(terminal, "总条数", str(data, "total"));
                    @SuppressWarnings("unchecked")
                    var byType = (Map<String, Object>) data.get("byType");
                    if (byType != null) for (var e : byType.entrySet()) metric(terminal, "  " + e.getKey(), String.valueOf(e.getValue()));
                }
            }
            case "/roles" -> roles(terminal);
            case "/metrics" -> metrics(terminal);
            case "/health" -> {
                var data = Json.parse(getRaw("/api/data/readiness"));
                @SuppressWarnings("unchecked")
                var summary = (Map<String, Object>) data.get("summary");
                if (summary == null) { dim(terminal, "  readiness 无 summary"); break; }
                int total = Integer.parseInt(str(summary, "totalStocks").isEmpty() ? "0" : str(summary, "totalStocks"));
                header(terminal, "数据就绪（universe " + total + " 只）");
                row(terminal, "K线有数据", str(summary, "klineHasData"), total);
                row(terminal, "K线≥120根", str(summary, "klineEnough120"), total);
                row(terminal, "K线新鲜", str(summary, "klineFresh"), total);
                row(terminal, "财务有数据", str(summary, "fundHasData"), total);
                row(terminal, "新闻有数据", str(summary, "newsHasData"), total);
                row(terminal, "新闻新鲜", str(summary, "newsFresh"), total);
                row(terminal, "资金流有数据", str(summary, "flowHasData"), total);
                row(terminal, "板块热度就绪", str(summary, "sectorHeatReady"), total);
                row(terminal, "五维全就绪", str(summary, "allFiveReady"), total);
            }
            case "/theme" -> {
                if (parts.length < 2) {
                    header(terminal, "主题");
                    for (var th : TuiTheme.themes()) {
                        println(terminal, "  " + th.id + "	" + th.label
                            + (th.id.equals(TuiTheme.themeId()) ? "  * 当前" : ""));
                    }
                    dim(terminal, "  切换：/theme "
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
                var data = Json.parse(getRaw("/api/portfolio?account="
                    + java.net.URLEncoder.encode(activeAccountId, StandardCharsets.UTF_8)));
                header(terminal, "持仓（" + str(data, "account") + "）");
                metric(terminal, "现金", str(data, "cash"));
                metric(terminal, "盈亏", str(data, "pnl") + " (" + str(data, "pnlPct") + ")");
                @SuppressWarnings("unchecked")
                var holdings = (List<Map<String, Object>>) data.get("holdings");
                if (holdings == null || holdings.isEmpty()) dim(terminal, "  （空仓）");
                else for (var h : holdings) {
                    var b = new AttributedStringBuilder();
                    b.append("  ").append(str(h, "code"), TuiTheme.fg(TuiTheme.Role.INFO));
                    b.append(" ").append(str(h, "name")).append("  ")
                      .append(str(h, "quantity")).append(" 股 @ ").append(str(h, "cost"));
                    terminal.writer().println(b.toAnsi());
                }
            }
            case "/diag" -> {
                if (parts.length < 2) { hint(terminal, "/diag <代码|名称|简称> [风格] [quick|light|full] [账户]"); break; }
                String style = parts.length > 2 ? parts[2] : "value";
                // 日常诊断默认 quick（与前端一致——token 1/5、时长 1/3）；回测/正式记录用 light/full
                String mode = parts.length > 3 ? parts[3] : "quick";
                // 账户上下文（第 4 参缺省 local——与 web/chat 同源；长期记忆按账户召回）
                String account = parts.length > 4 ? parts[4] : activeAccountId;
                String[] stock = resolveStock(parts[1], terminal);
                if (stock == null) break;
                String code = stock[0], name = stock[1];
                dim(terminal, "  诊股 " + name + "(" + code + ") (" + style + "/" + mode
                    + " · 账户 " + account + ") …");
                streamSSE("/api/analysis/" + code + "/stream?investStyle=" + style
                    + "&mode=" + mode + "&account=" + java.net.URLEncoder.encode(account, StandardCharsets.UTF_8),
                    terminal);
            }
            case "/setup" -> setup(terminal);
            case "/key" -> keyCommand(parts.length > 1 ? parts[1] : "", terminal);
            case "/web" -> webCommand(parts.length > 1 ? parts[1] : "", terminal);
            case "/status" -> statusCommand(terminal);
            case "/backfill" -> backfillCommand(parts, terminal);
            case "/coverage" -> coverageCommand(parts, terminal);
            default -> hint(terminal, "未知命令 " + parts[0] + " — /help 查看");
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
        var hits = Json.parse(getRaw("/api/search?q="
            + java.net.URLEncoder.encode(s, StandardCharsets.UTF_8) + "&limit=8"));
        @SuppressWarnings("unchecked")
        var results = (List<Map<String, Object>>) hits.get("results");
        if (results == null || results.isEmpty()) { err(terminal, "未找到股票: " + s); return null; }
        var first = results.get(0);
        String code = str(first, "code"), name = str(first, "name");
        if (results.size() > 1) {
            dim(terminal, "  多个匹配 — 已选第一个（/search " + s + " 查看全部）：");
            for (var r : results)
                dim(terminal, "    " + str(r, "code") + " " + str(r, "name"));
        }
        return new String[]{code, name};
    }

    /** 代码 → 中文名（经 /api/search 反查；失败返回空——不阻塞诊断）。 */
    private String lookupName(String code) {
        try {
            var hits = Json.parse(getRaw("/api/search?q="
                + java.net.URLEncoder.encode(code, StandardCharsets.UTF_8) + "&limit=1"));
            @SuppressWarnings("unchecked")
            var results = (List<Map<String, Object>>) hits.get("results");
            if (results != null && !results.isEmpty()) return str(results.get(0), "name");
        } catch (Exception ignored) { }
        return "";
    }

    /** 提示符显示当前账号：local / local[A]。 */
    String promptLabel() {
        return "default".equals(activeAccountId) ? "local" : "local[" + activeAccountId + "]";
    }

    private void applyTheme(String id, Terminal terminal) throws Exception {
        if (!TuiTheme.setTheme(id)) {
            err(terminal, "未知主题: " + id + "；可用: "
                + String.join(", ", TuiTheme.themes().stream().map(t -> t.id).toList()));
            return;
        }
        refreshThemeConstants();
        try {
            postJson("/api/settings/tui", Map.of("theme", TuiTheme.themeId()));
        } catch (Exception ignored) {
            dim(terminal, "  （当前会话已切换，主题偏好保存失败）");
        }
        println(terminal, GREEN + "  ✓ 主题: " + TuiTheme.themeLabel()
            + " (" + TuiTheme.themeId() + ")" + R);
    }

    private void accountsCommand(Terminal terminal) throws Exception {
        var data = Json.parse(getRaw("/api/accounts"));
        @SuppressWarnings("unchecked")
        var list = (List<Map<String, Object>>) data.get("accounts");
        header(terminal, "账号（当前 " + activeAccountId + "）");
        if (list == null || list.isEmpty()) {
            dim(terminal, "  暂无账号");
            return;
        }
        for (var a : list) {
            String id = str(a, "id");
            var b = new AttributedStringBuilder();
            b.append(id.equals(activeAccountId) ? "  * " : "    ", TuiTheme.fg(TuiTheme.Role.PRIMARY));
            b.append(str(a, "id"), TuiTheme.fg(TuiTheme.Role.INFO));
            b.append("  ").append(str(a, "name"), TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append("  风格=").append(str(a, "investStyle"));
            b.append("  现金=").append(str(a, "cash"));
            b.append("  初始=").append(str(a, "initialCash"));
            terminal.writer().println(b.toAnsi());
        }
        dim(terminal, "  切换：/account <id>");
    }

    /** /approvals — 重新打开当前会话的挂起审批（刷新/重启/弹窗取消后）。 */
    private void approvalsCommand(Terminal terminal) throws Exception {
        if (activeSessionId == null || activeSessionId.isEmpty()) {
            dim(terminal, "  当前没有活动会话");
            return;
        }
        var data = Json.parse(getRaw("/api/chat/hitl/pending?sessionId="
            + java.net.URLEncoder.encode(activeSessionId, StandardCharsets.UTF_8)
            + "&userId=" + java.net.URLEncoder.encode(ChatAgent.DEFAULT_USER_ID, StandardCharsets.UTF_8)
            + "&accountId=" + java.net.URLEncoder.encode(activeAccountId, StandardCharsets.UTF_8)));
        @SuppressWarnings("unchecked")
        var pending = (List<Map<String, Object>>) data.get("pending");
        if (pending == null || pending.isEmpty()) {
            dim(terminal, "  当前会话没有待审批的工具调用");
            return;
        }
        var batch = pending.get(0);
        if (Boolean.TRUE.equals(batch.get("degraded"))) {
            dim(terminal, "  ⚠ 这是服务重启前遗留的审批单（执行上下文已丢失，只能查看/拒绝）");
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
            dim(terminal, "  本批已全部决策，等待恢复…");
            return;
        }
        // 这条路径没有挂起前的 SSE 上下文：不要继承上一轮/另一批的工具计数。
        turnToolCount = 0;
        turnToolCounts.clear();
        deferredToolCount = 0;
        deferredToolCounts.clear();
        lastToolTrace.clear();
        renderApproval(Map.of("type", "APPROVAL_REQUEST", "sessionId", activeSessionId,
            "cards", cards), terminal);
    }

    /** /mode — 会话审批模式（ask/auto/readonly）与「总是允许」记忆条数。 */
    private void approvalModeCommand(String[] parts, Terminal terminal) throws Exception {
        if (activeSessionId == null || activeSessionId.isEmpty()) {
            dim(terminal, "  当前没有活动会话");
            return;
        }
        if (parts.length < 2) {
            var data = Json.parse(getRaw("/api/chat/approval/mode?sessionId="
                + java.net.URLEncoder.encode(activeSessionId, StandardCharsets.UTF_8)
                + "&userId=" + java.net.URLEncoder.encode(ChatAgent.DEFAULT_USER_ID, StandardCharsets.UTF_8)
                + "&accountId=" + java.net.URLEncoder.encode(activeAccountId, StandardCharsets.UTF_8)));
            header(terminal, "会话审批");
            metric(terminal, "模式", str(data, "mode"));
            metric(terminal, "已记住的批准", str(data, "remembered"));
            dim(terminal, "  切换：/mode ask|auto|readonly");
            dim(terminal, "  ask=写操作询问 · auto=自动放行可逆写 · readonly=拒绝一切写");
            return;
        }
        var data = postJson("/api/chat/approval/mode",
            Map.of("sessionId", activeSessionId, "mode", parts[1],
                "userId", ChatAgent.DEFAULT_USER_ID, "accountId", activeAccountId));
        println(terminal, GREEN + "  ✓ 会话审批模式: " + str(data, "mode")
            + "（已记住 " + str(data, "remembered") + " 条）" + R);
    }

    private void switchAccount(String id, Terminal terminal) throws Exception {
        try {
            Json.parse(getRaw("/api/accounts/"
                + java.net.URLEncoder.encode(id, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            err(terminal, "账号不存在或不可用: " + id);
            return;
        }
        boolean changed = !id.equals(activeAccountId);
        activeAccountId = id;
        activeSessionId = "";
        try {
            postJson("/api/settings/tui", Map.of("activeAccount", id));
        } catch (Exception ignored) {
            dim(terminal, "  （当前会话已切换，偏好保存失败）");
        }
        println(terminal, GREEN + "  ✓ 当前账号: " + id + R);
        if (changed) restoreSession(terminal);
    }

    // ── chat（含 HITL）──

    private void chat(String message, Terminal terminal) throws Exception {
        // userId 与 web chat 同源（ChatAgent.DEFAULT_USER_ID）——用户画像不因客户端分叉。
        // 流式端点：delta 逐字渲染 + tool 轨迹实时 + result 复用 POST 同形状。
        var ids = new StringBuilder();
        for (var a : pendingAttachments) {
            if (ids.length() > 0) ids.append(',');
            ids.append(a.get("id"));
        }
        var url = new StringBuilder(baseUrl).append("/api/chat/stream?userId=")
            .append(ChatAgent.DEFAULT_USER_ID)
            .append("&message=").append(java.net.URLEncoder.encode(message, StandardCharsets.UTF_8))
            .append("&accountId=").append(java.net.URLEncoder.encode(activeAccountId, StandardCharsets.UTF_8));
        if (!activeSessionId.isEmpty())
            url.append("&sessionId=").append(java.net.URLEncoder.encode(activeSessionId));
        if (ids.length() > 0)
            url.append("&attachmentIds=").append(java.net.URLEncoder.encode(ids.toString()));
        pendingAttachments.clear();
        // 用户输入与 agent 回复之间用长分割线做明确视觉边界。
        divider(terminal);
        try {
            streamChat(url.toString(), terminal);
        } finally {
            println(terminal, "");
        }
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
        if (lastToolTrace.size() >= 100) lastToolTrace.remove(0);
        lastToolTrace.add(entry);
    }

    /** 长分割线：正文/工具块与相邻内容之间的视觉边界。 */
    private void divider(Terminal terminal) {
        int width = Math.max(20, terminalWidth(terminal) - 4);
        println(terminal, TuiTheme.BORDER + "  " + "─".repeat(width) + R);
    }

    /** 折叠态的结尾摘要：次数 + 工具分布 + /trace 入口。 */
    private void printToolSummary(Terminal terminal) {
        divider(terminal);
        var b = new AttributedStringBuilder();
        b.append("  🔧 本轮工具调用 " + turnToolCount + " 次",
            TuiTheme.fg(TuiTheme.Role.MUTED));
        var names = new StringBuilder();
        int shown = 0;
        for (var e : turnToolCounts.entrySet()) {
            if (shown++ == 6) { names.append(" …"); break; }
            if (names.length() > 0) names.append("、");
            names.append(e.getKey()).append(" ×").append(e.getValue());
        }
        if (names.length() > 0) b.append("：" + names, TuiTheme.fg(TuiTheme.Role.TEXT));
        b.append("  · /trace 查看详情", TuiTheme.fg(TuiTheme.Role.MUTED));
        println(terminal, b.toAnsi());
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
     * {@link #OUT_LOCK} 下清行 —— 否则 ticker 会在后续输出里插字、或留下空行残影。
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
            synchronized (OUT_LOCK) {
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
                synchronized (OUT_LOCK) {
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
    private void streamChat(String url, Terminal terminal) throws Exception {
        var req = auth(HttpRequest.newBuilder(URI.create(url)))
            .timeout(Duration.ofMinutes(30)).GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            println(terminal, RED + "  HTTP " + resp.statusCode() + R);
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
    private void readChatStream(HttpResponse<java.io.InputStream> resp, Terminal terminal,
                                SpinWaiter waiter) throws Exception {
        readChatStream(resp, terminal, waiter, false);
    }

    private Map<String, Object> readChatStream(HttpResponse<java.io.InputStream> resp,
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
            turnToolCount = deferredToolCount;
            turnToolCounts.clear();
            turnToolCounts.putAll(deferredToolCounts);
        } else {
            lastToolTrace.clear();
            turnToolCount = 0;
            turnToolCounts.clear();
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
            var ev = Json.parse(payload);
            @SuppressWarnings("unchecked")
            var payloadObj = ev.get("payload") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.<String, Object>of();
            switch (classifyStreamEvent(str(ev, "event"))) {
                case START -> waiter.start("等待模型响应");
                case TOOL_USE -> {
                    // 默认折叠：细节进 /trace 缓冲，spinner 只显示"第几次 + 工具名"；
                    // /trace on 后恢复实时逐条展开。
                    String tool = str(payloadObj, "name");
                    String args = str(payloadObj, "args");
                    String ms = "";
                    turnToolCount++;
                    if (traceExpanded && turnToolCount == 1) divider(terminal);
                    turnToolCounts.merge(tool, 1, Integer::sum);
                    rememberTool("→ " + tool + (args.isBlank() ? "" : " " + args)
                        + (ms.isBlank() ? "" : "  " + ms + "ms"));
                    waiter.stop();
                    if (deltaPrinted) { println(terminal, R); deltaPrinted = false; }
                    if (traceExpanded) {
                        var b = new AttributedStringBuilder();
                        b.append("  🔧 ").append(tool, TuiTheme.fg(TuiTheme.Role.ACCENT));
                        if (!args.isBlank()) b.append(" " + args, TuiTheme.fg(TuiTheme.Role.MUTED));
                        if (!ms.isBlank()) b.append("  " + ms + "ms", TuiTheme.fg(TuiTheme.Role.MUTED));
                        println(terminal, b.toAnsi());
                    }
                    waiter.start("工具执行中：" + tool + "（第 " + turnToolCount + " 次）");
                }
                case TOOL_RESULT -> {
                    waiter.stop();
                    String summary = str(payloadObj, "result");
                    String ms = str(payloadObj, "elapsedMs");
                    String failed = "true".equalsIgnoreCase(str(payloadObj, "isError")) ? "❌ " : "";
                    String tail = "    ↳ " + failed + summary
                        + (ms.isBlank() ? "" : "（" + ms + "ms）");
                    if (!lastToolTrace.isEmpty()) {
                        int i = lastToolTrace.size() - 1;
                        lastToolTrace.set(i, lastToolTrace.get(i) + "\n" + tail);
                    }
                    if (traceExpanded) {
                        // 展开态：结果摘要用亮灰（此前 238 在深色背景上几乎看不清）
                        var b = new AttributedStringBuilder();
                        b.append("  ↳ ", TuiTheme.fg(TuiTheme.Role.MUTED));
                        if (!failed.isBlank()) b.append(failed, TuiTheme.fg(TuiTheme.Role.ERROR));
                        if (!summary.isBlank()) b.append(summary, TuiTheme.fg(TuiTheme.Role.TEXT));
                        if (!ms.isBlank()) b.append("（" + ms + "ms）", TuiTheme.fg(TuiTheme.Role.MUTED));
                        println(terminal, b.toAnsi());
                    }
                    waiter.start("等待模型响应");
                }
                case TEXT_BLOCK -> waiter.stop();   // 正文要开始了，等待行让位
                case TEXT_DELTA -> {
                    waiter.stop();
                    String delta = str(payloadObj, "delta");
                    deltaBuf.append(delta);
                    streamedAll.append(delta);   // 记住已流出的全文，result 时比对
                    flushDeltaLines(terminal);
                    deltaPrinted = true;
                    textStreamed = true;
                }
                case USAGE -> {
                    waiter.stop();   // 打印前必须先清掉原地行，否则会拼在同行
                    long prompt = Long.parseLong(str(payloadObj, "prompt").isEmpty()
                        ? "-1" : str(payloadObj, "prompt"));
                    long hit = Long.parseLong(str(payloadObj, "cacheHit").isEmpty()
                        ? "-1" : str(payloadObj, "cacheHit"));
                    long comp = Long.parseLong(str(payloadObj, "completion").isEmpty()
                        ? "-1" : str(payloadObj, "completion"));
                    var b = new AttributedStringBuilder();
                    b.append("  ⚡ ", TuiTheme.fg(TuiTheme.Role.SUBTLE));
                    if (hit >= 0 && prompt > 0)
                        b.append("cache " + Math.round(hit * 100f / prompt) + "%  ",
                            TuiTheme.fg(TuiTheme.Role.SUCCESS));
                    b.append(fmtTokens(prompt + comp) + " tok", TuiTheme.fg(TuiTheme.Role.SUBTLE));
                    println(terminal, b.toAnsi());
                }
                case RESULT -> {
                    waiter.stop();
                    flushDeltaTail(terminal);
                    if (deltaPrinted) { println(terminal, R); deltaPrinted = false; }
                    boolean hasTools = turnToolCount > 0;
                    @SuppressWarnings("unchecked")
                    var data = (Map<String, Object>) payloadObj.get("data");
                    finalData = data;
                    boolean approvalRequest = data != null
                        && "APPROVAL_REQUEST".equals(str(data, "type"));
                    if (approvalRequest) {
                        // 在 renderApproval 触发续跑前保存计数：续跑流会从这里继续累加。
                        deferredToolCount = turnToolCount;
                        deferredToolCounts.clear();
                        deferredToolCounts.putAll(turnToolCounts);
                    } else {
                        deferredToolCount = 0;
                        deferredToolCounts.clear();
                    }
                    if (data != null) {
                        boolean deferred = deferApprovalResult && approvalRequest;
                        if (!deferred) {
                            // 只有 result 正文与已流式输出完全一致才跳过重渲：
                            // 不一致（例如正文只在 result 里给）宁可重复一次，也不能把答案吞掉
                            String finalText = str(data, "text").strip();
                            boolean alreadyShown = textStreamed && !finalText.isEmpty()
                                && finalText.equals(streamedAll.toString().strip());
                            renderChat(data, terminal, alreadyShown);
                            if (deferApprovalResult) decisionStreamRendered = true;
                        }
                    }
                    // APPROVAL_REQUEST 不是本轮终点：摘要等续跑流结束后合并打印，
                    // 否则会在嵌套的续跑流之后再打一次（真机表现为同一条摘要重复两遍）。
                    if (hasTools && !approvalRequest) {
                        if (!traceExpanded) printToolSummary(terminal);
                        else divider(terminal);
                    }
                }
                case ERROR -> {
                    waiter.stop();
                    flushDeltaTail(terminal);
                    if (deltaPrinted) { println(terminal, R); deltaPrinted = false; }
                    String hint = ERROR_CONDITION_TEXT.getOrDefault(
                        str(payloadObj, "condition"), "请求失败");
                    println(terminal, RED + "  ❌ " + hint
                        + (str(payloadObj, "message").isEmpty()
                            ? "" : "\n  " + str(payloadObj, "message")) + R);
                }
                // 未知事件（含未知 blockType）忽略，但不清等待态——否则界面又静止了
                case IGNORED -> { }
            }
        }
        if (deltaPrinted) println(terminal, R);   // 流未以 result 结束也要收口
        return finalData;
    }


    // ── 轻量 markdown 渲染（TUI ANSI 子集）──────────────────
    // chat 正文是 markdown（**粗体**/标题/`code`）——原样裸露难看。
    // 渲染策略：delta 行缓冲（遇 \n 渲染该行，保留流式渐进感），
    // 非流式 TEXT 整段渲染。只覆盖子集：标题/粗体/行内 code/列表。

    private final StringBuilder deltaBuf = new StringBuilder();
    /** 当前 TUI 账号；local 为默认本地账号。 */
    private String activeAccountId = "default";

    /** 单行 markdown → ANSI（标题/粗体/行内 code）。基础色由调用方设置。 */
    static String md(String line) {
        String base = TuiTheme.BODY;
        // 标题（#/##/###）→ 加粗 + 青
        if (line.matches("^#{1,4}\\s+.*")) {
            String head = line.replaceFirst("^#+\\s*", "");
            head = inline(head);
            return TuiTheme.BOLD + TuiTheme.HEADING + head + TuiTheme.RESET + base;
        }
        return base + inline(line) + "\u001b[0m";
    }

    /** 行内渲染：`code` → 青；**bold** → 加粗。code 先抽取防 bold 误伤。 */
    static String inline(String s) {
        var codes = new java.util.ArrayList<String>();
        var m = java.util.regex.Pattern.compile("`([^`]+)`").matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            codes.add(m.group(1));
            m.appendReplacement(sb, "\u0000" + (codes.size() - 1) + "\u0000");
        }
        m.appendTail(sb);
        s = sb.toString();
        // 粗体：**x** → 亮白加粗（重点更醒目），恢复后回正文色
        s = s.replaceAll("\\*\\*([^*]+)\\*\\*",
            TuiTheme.BOLD + TuiTheme.EMPHASIS + "$1" + "\u001b[22m" + TuiTheme.BODY);
        // 恢复 code span（蓝青）
        for (int i = 0; i < codes.size(); i++)
            s = s.replace("\u0000" + i + "\u0000",
                TuiTheme.CODE + codes.get(i) + "\u001b[22m" + TuiTheme.BODY);
        return s;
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
        if (inCodeBlock) { println(t, "    " + line); return; }
        if (isTableRow(line)) {
            tableBuf.add(line);
            return;
        }
        flushTableBlock(t);
        int width = Math.max(20, terminalWidth(t) - 2);
        // 无行内标记的普通行沿用旧路径（少 ANSI、文本可 grep）；有 **/` 才走样式感知换行
        if (!line.contains("**") && line.indexOf('`') < 0) {
            for (String part : wrapProse(line, width)) println(t, "  " + md(part));
            return;
        }
        boolean heading = line.strip().matches("^#{1,4}\\s+.*");
        for (String part : wrapStyledMarkdown(line, width, heading)) {
            println(t, "  " + part);
        }
    }

    /** 表格块整块渲染（列宽按显示宽度对齐；分隔行只用于定对齐，不输出）。 */
    void flushTableBlock(Terminal t) {
        if (tableBuf.isEmpty()) return;
        var rendered = renderTable(tableBuf, Math.max(24, terminalWidth(t) - 2));
        if (rendered.isEmpty()) {
            // 退化块（只有分隔行/没有表头）：原样输出，别把用户看得见的内容静默吞掉
            for (String raw : tableBuf) println(t, "  " + md(raw));
        } else {
            for (String line : rendered) println(t, line);
        }
        tableBuf.clear();
    }

    // ── markdown 表格（块级）─────────────────────────────────
    // 纯逐行渲染必然把表格打散（表头/分隔行/数据行各自成行），所以连续表格行攒成一块
    // 再整块对齐输出。边框只用 ASCII "|" "-"：East Asian Ambiguous 的制表符（│─┌）
    // 在不同终端占 1 或 2 列，会把对齐打歪。列宽按显示宽度算（CJK/全角 2 列，ANSI 0 列）。

    /** 流式表格块缓冲（跨 flushDeltaLines / flushDeltaTail 调用，必须是实例字段）。 */
    private final java.util.List<String> tableBuf = new java.util.ArrayList<>();
    /** 代码块状态：围栏之间不折行、不加 markdown 样式。 */
    private boolean inCodeBlock;

    /**
     * 是否为表格行：{@code strip()} 后以 {@code |} 开头，且至少 2 个单元格——
     * {@code | 引用} 这类只有一对竖线的普通行不算（竖线数 ≥ 3 或非空单元格 ≥ 2）。
     */
    static boolean isTableRow(String line) {
        if (line == null) return false;
        String s = line.strip();
        if (!s.startsWith("|")) return false;
        long pipes = s.chars().filter(ch -> ch == '|').count();
        if (pipes >= 3) return true;
        return splitTableCells(line).stream().filter(c -> !c.isEmpty()).count() >= 2;
    }

    /** 按 {@code |} 切单元格（去掉首尾边框竖线），每格 strip。 */
    static java.util.List<String> splitTableCells(String line) {
        String s = line.strip();
        if (s.startsWith("|")) s = s.substring(1);
        if (s.endsWith("|")) s = s.substring(0, s.length() - 1);
        var cells = new java.util.ArrayList<String>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '|') {
                cells.add(s.substring(start, i).strip());
                start = i + 1;
            }
        }
        cells.add(s.substring(start).strip());
        return cells;
    }

    /** 分隔行：每个非空单元格都形如 {@code :?-{1,}:?}，且至少一个非空。 */
    static boolean isTableSeparator(java.util.List<String> cells) {
        boolean any = false;
        for (String c : cells) {
            if (c.isEmpty()) continue;
            if (!c.matches("^:?-{1,}:?$")) return false;
            any = true;
        }
        return any;
    }

    /**
     * 表格块 → 渲染后的行（含两空格缩进；分隔行只用于确定对齐方式，不输出）。
     * 无数据行（例如全是分隔行）→ 返回空列表。
     */
    static java.util.List<String> renderTable(java.util.List<String> lines) {
        return renderTable(lines, Integer.MAX_VALUE);
    }

    /**
     * 表格块 → 渲染后的行。{@code maxWidth} 为含两空格缩进的总宽上限（终端宽度-2）；
     * 超宽时按列收缩 + 单元格换行，不再让终端把整行硬折导致竖线错位。
     */
    static java.util.List<String> renderTable(java.util.List<String> lines, int maxWidth) {
        var rows = new java.util.ArrayList<java.util.List<String>>();
        char[] aligns = null;
        int ncols = 0;
        for (String line : lines) {
            var cells = splitTableCells(line);
            if (isTableSeparator(cells)) {
                if (aligns == null) {
                    aligns = new char[cells.size()];
                    for (int c = 0; c < cells.size(); c++) aligns[c] = alignOf(cells.get(c));
                }
                ncols = Math.max(ncols, cells.size());
                continue;
            }
            rows.add(cells);
            ncols = Math.max(ncols, cells.size());
        }
        if (rows.isEmpty() || ncols == 0) return java.util.List.of();

        char[] al = new char[ncols];
        for (int c = 0; c < ncols; c++)
            al[c] = aligns != null && c < aligns.length ? aligns[c] : 'l';

        int[] widths = new int[ncols];
        for (var cells : rows) {
            for (int c = 0; c < ncols; c++) {
                String raw = c < cells.size() ? cells.get(c) : "";
                widths[c] = Math.max(widths[c], displayWidth(raw));
            }
        }
        for (int c = 0; c < ncols; c++) widths[c] = Math.max(1, widths[c]);

        // 总宽 = 3（"  |"）+ Σ(列宽 + 3)；超限时从最宽列逐格收缩（最低 3 列宽）
        if (maxWidth != Integer.MAX_VALUE && maxWidth > 0) {
            int budget = maxWidth - 3 - 3 * ncols;
            int minCol = 3;
            if (budget >= ncols * minCol) {
                while (sumInts(widths) > budget) {
                    int idx = widestAbove(widths, minCol);
                    if (idx < 0) break;
                    widths[idx]--;
                }
            }
        }

        var rendered = new java.util.ArrayList<String>();
        for (int r = 0; r < rows.size(); r++) {
            var cells = rows.get(r);
            var wrapped = new java.util.ArrayList<java.util.List<String>>(ncols);
            int linesPerRow = 1;
            for (int c = 0; c < ncols; c++) {
                String raw = c < cells.size() ? cells.get(c) : "";
                var chunks = wrapStyledCell(raw, widths[c]);
                if (chunks.isEmpty()) chunks = java.util.List.of("");
                wrapped.add(chunks);
                linesPerRow = Math.max(linesPerRow, chunks.size());
            }
            for (int li = 0; li < linesPerRow; li++) {
                var styled = new java.util.ArrayList<String>(ncols);
                for (int c = 0; c < ncols; c++) {
                    var chunks = wrapped.get(c);
                    styled.add(li < chunks.size() ? chunks.get(li) : "");
                }
                String row = tableRowLine(styled, widths, al);
                // 表头加粗（内容本身仍走 inline 的配色），数据行保持安静
                rendered.add(r == 0 ? "\u001b[1m" + row : row);
            }
            if (r == 0 && aligns != null) rendered.add(tableSeparatorLine(widths));
        }
        return rendered;
    }

    private static int sumInts(int[] a) {
        int n = 0;
        for (int v : a) n += v;
        return n;
    }

    private static int widestAbove(int[] widths, int min) {
        int idx = -1;
        for (int i = 0; i < widths.length; i++) {
            if (widths[i] <= min) continue;
            if (idx < 0 || widths[i] > widths[idx]) idx = i;
        }
        return idx;
    }

    /**
     * 按显示宽度换行（CJK 2 列、ANSI 0 列）。优先在空格/中日韩字符/全角标点处断，
     * 超长英文单词按字符断，保证每段可见宽度 ≤ width。
     */
    static java.util.List<String> wrapDisplay(String text, int width) {
        return wrapDisplay(text, width, false);
    }

    /** keepClosing=true：不把收尾标点（，。）】等）甩到下一行开头。 */
    static java.util.List<String> wrapDisplay(String text, int width, boolean keepClosing) {
        var out = new java.util.ArrayList<String>();
        if (text == null || text.isEmpty()) { out.add(""); return out; }
        int w = Math.max(1, width);
        int start = 0;
        while (start < text.length()) {
            int cur = 0, i = start, lastBreak = -1;
            while (i < text.length()) {
                int cp = text.codePointAt(i);
                int cc = Character.charCount(cp);
                String ch = text.substring(i, i + cc);
                int cw = displayWidth(ch);
                if (cur + cw > w && i > start) break;
                cur += cw;
                if (cp == ' ' || cp == '\t' || breakable(cp)) lastBreak = i + cc;
                i += cc;
            }
            int cut = i >= text.length() ? text.length()
                : (lastBreak > start ? lastBreak : i);
            out.add(text.substring(start, cut).stripTrailing());
            start = cut;
            while (start < text.length() && text.charAt(start) == ' ') start++;
        }
        if (keepClosing) fixOrphanPunctuation(out);
        return out;
    }

    private static boolean isClosingPunct(int cp) {
        return "，。；：、！？）》】」』".indexOf(cp) >= 0;
    }

    /** 把行首的收尾标点回贴到上一行（最多超宽 2 列，换取可读性）。 */
    private static void fixOrphanPunctuation(java.util.List<String> lines) {
        for (int i = 1; i < lines.size(); i++) {
            while (!lines.get(i).isEmpty()) {
                int cp = lines.get(i).codePointAt(0);
                if (!isClosingPunct(cp)) break;
                int cc = Character.charCount(cp);
                lines.set(i - 1, lines.get(i - 1) + lines.get(i).substring(0, cc));
                lines.set(i, lines.get(i).substring(cc));
            }
        }
        lines.removeIf(String::isEmpty);
    }

    /** 可在其后换行的 CJK 字符/全角标点。 */
    private static boolean breakable(int cp) {
        return Character.isIdeographic(cp)
            || (cp >= 0x3040 && cp <= 0x30FF)
            || "，。；：、！？）》】」』".indexOf(cp) >= 0;
    }

    // ── 行内 Markdown 感知换行 ─────────────────────────────
    // 旧实现在原始文本上换行后再 inline()，粗体/代码跨行时标记会被切断（** 裸露）。
    // 这里先把 **粗体** / `code` 解析成带样式的最小单元，再按显示宽度换行并逐行重新上色。

    private static final int ST_PLAIN = 0;
    private static final int ST_BOLD = 1;
    private static final int ST_CODE = 2;

    private record Segment(String text, int style) {}

    private record Atom(String text, int style, int width, boolean breakAfter) {}

    /** 解析行内 {@code **bold**} 与 {@code `code`}；未闭合的标记按普通文本保留。 */
    private static java.util.List<Segment> parseSegments(String s) {
        var out = new java.util.ArrayList<Segment>();
        var plain = new StringBuilder();
        for (int i = 0; i < s.length(); ) {
            if (s.charAt(i) == '`') {
                int end = s.indexOf('`', i + 1);
                if (end > i + 1) {
                    if (plain.length() > 0) { out.add(new Segment(plain.toString(), ST_PLAIN)); plain.setLength(0); }
                    out.add(new Segment(s.substring(i + 1, end), ST_CODE));
                    i = end + 1;
                    continue;
                }
            }
            if (s.startsWith("**", i)) {
                int end = s.indexOf("**", i + 2);
                if (end > i + 2) {
                    if (plain.length() > 0) { out.add(new Segment(plain.toString(), ST_PLAIN)); plain.setLength(0); }
                    out.add(new Segment(s.substring(i + 2, end), ST_BOLD));
                    i = end + 2;
                    continue;
                }
            }
            plain.append(s.charAt(i));
            i++;
        }
        if (plain.length() > 0) out.add(new Segment(plain.toString(), ST_PLAIN));
        return out;
    }

    private static java.util.List<Atom> atoms(java.util.List<Segment> segments) {
        var out = new java.util.ArrayList<Atom>();
        for (var seg : segments) {
            for (int i = 0; i < seg.text().length(); ) {
                int cp = seg.text().codePointAt(i);
                int cc = Character.charCount(cp);
                String ch = seg.text().substring(i, i + cc);
                out.add(new Atom(ch, seg.style(), displayWidth(ch),
                    cp == ' ' || cp == '\t' || breakable(cp)));
                i += cc;
            }
        }
        return out;
    }

    private static java.util.List<java.util.List<Atom>> wrapAtoms(java.util.List<Atom> atoms, int width,
                                                                  boolean keepClosing) {
        if (atoms.isEmpty()) return java.util.List.of(java.util.List.of());
        var lines = new java.util.ArrayList<java.util.List<Atom>>();
        int start = 0;
        while (start < atoms.size()) {
            int w = 0, lastBreak = -1, i = start;
            while (i < atoms.size()) {
                Atom a = atoms.get(i);
                if (w + a.width() > width && i > start) break;
                w += a.width();
                if (a.breakAfter()) lastBreak = i + 1;
                i++;
            }
            int cut = i >= atoms.size() ? atoms.size() : (lastBreak > start ? lastBreak : i);
            var line = new java.util.ArrayList<Atom>(atoms.subList(start, cut));
            while (!line.isEmpty() && line.get(line.size() - 1).text().isBlank()) line.remove(line.size() - 1);
            lines.add(line);
            start = cut;
            while (start < atoms.size() && atoms.get(start).text().isBlank()) start++;
        }
        if (keepClosing) fixOrphanAtoms(lines);
        return lines;
    }

    private static void fixOrphanAtoms(java.util.List<java.util.List<Atom>> lines) {
        for (int i = 1; i < lines.size(); i++) {
            while (!lines.get(i).isEmpty()) {
                Atom first = lines.get(i).get(0);
                int cp = first.text().codePointAt(0);
                if (!isClosingPunct(cp)) break;
                lines.get(i - 1).add(first);
                lines.get(i).remove(0);
            }
        }
        lines.removeIf(java.util.List::isEmpty);
    }

    private static String styleCode(int style, boolean heading) {
        return switch (style) {
            case ST_BOLD -> TuiTheme.BOLD + TuiTheme.EMPHASIS;
            case ST_CODE -> TuiTheme.CODE;
            default -> heading ? TuiTheme.BOLD + TuiTheme.HEADING : TuiTheme.BODY;
        };
    }

    private static String renderAtoms(java.util.List<Atom> line, boolean heading) {
        var sb = new StringBuilder();
        int current = -1;
        for (Atom a : line) {
            if (a.style() != current) {
                sb.append(styleCode(a.style(), heading));
                current = a.style();
            }
            sb.append(a.text());
        }
        return sb.append("\u001b[0m").toString();
    }

    /** 行内样式感知的换行（正文/标题/列表），返回已上色、可直接打印的行。 */
    static java.util.List<String> wrapStyledMarkdown(String raw, int width, boolean heading) {
        if (raw == null || raw.isEmpty()) return java.util.List.of("");
        String text = heading ? raw.replaceFirst("^#+\\s*", "") : raw;
        String prefix = "";
        if (!heading) {
            var m = java.util.regex.Pattern
                .compile("^(\\s*(?:[-*+]|\\d+[.)])\\s+|\\s*>\\s?)").matcher(text);
            if (m.find()) {
                prefix = m.group(1);
                text = text.substring(prefix.length());
            }
        }
        int pw = displayWidth(prefix);
        int avail = Math.max(8, width - pw);
        var lines = wrapAtoms(atoms(parseSegments(text)), avail, true);
        var out = new java.util.ArrayList<String>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            String body = renderAtoms(lines.get(i), heading);
            out.add(i == 0 ? prefix + body : " ".repeat(pw) + body);
        }
        return out;
    }

    /** 表格单元格：不做列表/标题前缀识别，返回已上色、按宽度切好的片段。 */
    static java.util.List<String> wrapStyledCell(String raw, int width) {
        if (raw == null || raw.isEmpty()) return java.util.List.of("");
        // 普通单元格走无样式快路径：少一堆 ANSI，表格文本保持可 grep/可复制
        if (!raw.contains("**") && raw.indexOf('`') < 0) {
            return wrapDisplay(raw, width);
        }
        var lines = wrapAtoms(atoms(parseSegments(raw)), Math.max(1, width), false);
        var out = new java.util.ArrayList<String>(lines.size());
        for (var line : lines) out.add(renderAtoms(line, false));
        return out;
    }

    /**
     * 正文换行 + 列表悬挂缩进：{@code - item} 的续行对齐到内容起点，而不是回到行首。
     */
    static java.util.List<String> wrapProse(String line, int width) {
        if (line == null || line.isEmpty()) return java.util.List.of("");
        String prefix = "";
        var m = java.util.regex.Pattern
            .compile("^(\\s*(?:[-*+]|\\d+[.)])\\s+|\\s*>\\s?)").matcher(line);
        if (m.find()) prefix = m.group(1);
        String rest = line.substring(prefix.length());
        int pw = displayWidth(prefix);
        int avail = Math.max(8, width - pw);
        var chunks = wrapDisplay(rest, avail, true);
        var out = new java.util.ArrayList<String>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            out.add(i == 0 ? prefix + chunks.get(i) : " ".repeat(pw) + chunks.get(i));
        }
        return out;
    }

    /** 一行表格（ASCII 边框 + 按对齐方式补空格）。 */
    private static String tableRowLine(java.util.List<String> cells, int[] widths, char[] aligns) {
        var sb = new StringBuilder(TuiTheme.BODY + "  |");
        for (int c = 0; c < widths.length; c++) {
            String cell = c < cells.size() ? cells.get(c) : "";
            int pad = Math.max(0, widths[c] - displayWidth(cell));
            sb.append(' ');
            if (aligns[c] == 'r') {
                sb.append(" ".repeat(pad)).append(cell);
            } else if (aligns[c] == 'c') {
                int left = pad / 2;
                sb.append(" ".repeat(left)).append(cell).append(" ".repeat(pad - left));
            } else {
                sb.append(cell).append(" ".repeat(pad));
            }
            sb.append(" |");
        }
        return sb.append("\u001b[0m").toString();
    }

    /** 分隔线（ASCII 短横；与数据行同列宽，保证每根 | 位置一致）。 */
    private static String tableSeparatorLine(int[] widths) {
        var sb = new StringBuilder(TuiTheme.BORDER + "  |");
        for (int w : widths) sb.append("-".repeat(w + 2)).append('|');
        return sb.append("\u001b[0m").toString();
    }

    /** 分隔格里 `---` 左 / `---:` 右 / `:---:` 居中；空或非法 → 左。 */
    private static char alignOf(String cell) {
        String c = cell.strip();
        if (c.isEmpty()) return 'l';
        boolean left = c.startsWith(":");
        boolean right = c.endsWith(":");
        if (left && right) return 'c';
        return right ? 'r' : 'l';
    }

    /** 可见显示宽度：ANSI 转义不计列，CJK/全角算 2 列，零宽修饰符 0 列，其余 1 列。 */
    static int displayWidth(String s) {
        int w = 0;
        for (int i = 0; i < s.length(); ) {
            if (s.charAt(i) == '\u001b') {
                i = skipAnsi(s, i);
                continue;
            }
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (isZeroWidth(cp)) continue;
            w += isWide(cp) ? 2 : 1;
        }
        return w;
    }

    /** 终端列数（拿不到时按 80，避免除零/负宽）。 */
    static int terminalWidth(Terminal t) {
        try {
            int w = t != null ? t.getWidth() : 0;
            return w > 0 ? w : 80;
        } catch (Exception e) {
            return 80;
        }
    }

    /** 零宽修饰/连接字符：ZWJ、变体选择符、肤色修饰、组合附加符——终端不额外占列。 */
    private static boolean isZeroWidth(int cp) {
        return cp == 0x200B || cp == 0x200C || cp == 0x200D
            || (cp >= 0x0300 && cp <= 0x036F)
            || (cp >= 0xFE00 && cp <= 0xFE0F)
            || (cp >= 0x1F3FB && cp <= 0x1F3FF);
    }

    /** 跳过一个 CSI 序列（ESC [ … 终止字节 0x40–0x7E）；返回其后下标。 */
    private static int skipAnsi(String s, int escAt) {
        int i = escAt + 1;
        if (i < s.length() && s.charAt(i) == '[') {
            i++;
            while (i < s.length() && (s.charAt(i) < 0x40 || s.charAt(i) > 0x7E)) i++;
            return i < s.length() ? i + 1 : i;
        }
        return i;
    }

    /** East Asian Wide/Fullwidth 区段（CJK 汉字、假名、谚文、全角标点/字母、emoji）。 */
    private static boolean isWide(int cp) {
        return (cp >= 0x1100 && cp <= 0x115F)
            || (cp >= 0x2E80 && cp <= 0xA4CF && cp != 0x303F)
            || (cp >= 0xA960 && cp <= 0xA97F)
            || (cp >= 0xAC00 && cp <= 0xD7A3)
            || (cp >= 0xF900 && cp <= 0xFAFF)
            || (cp >= 0xFE10 && cp <= 0xFE19)
            || (cp >= 0xFE30 && cp <= 0xFE6F)
            || (cp >= 0xFF00 && cp <= 0xFF60)
            || (cp >= 0xFFE0 && cp <= 0xFFE6)
            || (cp >= 0x1F300 && cp <= 0x1FAFF && !(cp >= 0x1F3FB && cp <= 0x1F3FF))
            || (cp >= 0x20000 && cp <= 0x3FFFD);
    }

    private static String fmtTokens(long n) {
        return n >= 1000 ? (n / 1000.0) >= 10 ? String.valueOf(n / 1000) + "k"
            : String.format("%.1fk", n / 1000.0) : String.valueOf(n);
    }

    // ── 多会话与附件 ──

    private void listSessions(Terminal terminal) throws Exception {
        var data = Json.parse(getRaw("/api/chat/history?userId=" + ChatAgent.DEFAULT_USER_ID
            + "&accountId=" + java.net.URLEncoder.encode(activeAccountId, StandardCharsets.UTF_8)));
        @SuppressWarnings("unchecked")
        var sessions = (List<Map<String, Object>>) data.get("sessions");
        if (sessions == null || sessions.isEmpty()) { dim(terminal, "  （无会话——直接输入文字开始）"); return; }
        header(terminal, "会话 (" + sessions.size() + ")");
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
        dim(terminal, "  /switch <序号> 切换 · /new 新建");
    }

    private void switchSession(String ref, Terminal terminal) throws Exception {
        var data = Json.parse(getRaw("/api/chat/history?userId=" + ChatAgent.DEFAULT_USER_ID
            + "&accountId=" + java.net.URLEncoder.encode(activeAccountId, StandardCharsets.UTF_8)));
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
        if (target == null) { err(terminal, "会话不存在: " + ref); return; }
        var resp = postJson("/api/chat/session/switch?userId=" + ChatAgent.DEFAULT_USER_ID
            + "&accountId=" + java.net.URLEncoder.encode(activeAccountId, StandardCharsets.UTF_8)
            + "&sessionId=" + java.net.URLEncoder.encode(target), Map.of());
        activeSessionId = str(resp, "sessionId");
        @SuppressWarnings("unchecked")
        var messages = (List<Map<String, Object>>) resp.get("messages");
        println(terminal, GREEN + "  ✓ 已切换 " + activeSessionId + "（"
            + (messages != null ? messages.size() : 0) + " 条历史）" + R);
    }

    private void attachFile(String path, Terminal terminal) throws Exception {
        var file = java.nio.file.Path.of(path.strip().replaceAll("^[\"]|[\"]$", ""));
        if (!java.nio.file.Files.isRegularFile(file)) { err(terminal, "文件不存在: " + path); return; }
        long size = java.nio.file.Files.size(file);
        if (size > 4_500_000) { err(terminal, "文件过大 " + size + "B（上限 4.5MB）"); return; }
        String name = file.getFileName().toString();
        String mime = guessMime(name);
        String b64 = Base64.getEncoder().encodeToString(java.nio.file.Files.readAllBytes(file));
        var resp = postJson("/api/chat/attachment",
            Map.of("userId", ChatAgent.DEFAULT_USER_ID, "name", name, "mime", mime, "base64", b64));
        pendingAttachments.add(Map.of("id", str(resp, "attachmentId"), "name", str(resp, "name")));
        var b = new AttributedStringBuilder();
        b.append("  📎 ", TuiTheme.fg(TuiTheme.Role.WARNING));
        b.append(str(resp, "name"), TuiTheme.fg(TuiTheme.Role.TEXT));
        b.append(DIM + "（" + str(resp, "kind") + "，待发 " + pendingAttachments.size() + " 个）" + R);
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
            var data = Json.parse(getRaw("/api/chat/history?userId=" + ChatAgent.DEFAULT_USER_ID
                + "&accountId=" + java.net.URLEncoder.encode(activeAccountId, StandardCharsets.UTF_8)));
            String current = str(data, "current");
            activeSessionId = current;
            if (!current.isEmpty()) {
                dim(terminal, "  会话 " + current.substring(0, Math.min(13, current.length()))
                    + " · /sessions 查看 · /new 新建");
            }
        } catch (Exception ignored) { }
    }

    private void renderChat(Map<String, Object> resp, Terminal terminal) throws Exception {
        renderChat(resp, terminal, false);
    }

    /** streamed=true：正文已由 delta 逐字渲染——TEXT/TOOL_TRACE 不重复打印（审批/诊断升级仍处理）。 */
    private void renderChat(Map<String, Object> resp, Terminal terminal, boolean streamed) throws Exception {
        String type = str(resp, "type");
        String text = str(resp, "text");
        switch (type) {
            case "APPROVAL_REQUEST" -> renderApproval(resp, terminal);
            case "DIAGNOSIS_STREAMING" -> {
                println(terminal, CYAN + "  " + text + R);
                String streamUrl = str(resp, "streamUrl");
                if (!streamUrl.isEmpty()) streamSSE(streamUrl, terminal);
            }
            case "TEXT", "TOOL_TRACE" -> {
                if (streamed) break;   // delta 已按行渲染过
                for (var l : text.split("\n", -1)) emitMarkdownLine(terminal, l);
                flushTableBlock(terminal);
            }
        }
    }

    /** 快速回复（弹窗挂起后的回退通道）：y/a/s/n 处理第一张卡，q 取消。 */
    private void respondPending(String input, Terminal terminal) throws Exception {
        String action = approvalActionOf(input);
        if (action == null || "quit".equals(action)) return;
        if ("view".equals(action)) {
            dim(terminal, "  输入 /approvals 查看审批卡与完整参数");
            return;
        }
        String callId = pendingCallId;
        String sessionId = pendingSessionId == null ? "" : pendingSessionId;
        boolean remember = "approve-remember".equals(action);
        String wire = "approve".equals(action) || remember ? "approve" : action;
        var resp = submitDecision(sessionId, callId, wire, remember, commentOf(action), null,
            terminal);
        if ("APPROVAL_REQUEST".equals(str(resp, "type"))) {
            renderApproval(resp, terminal);
        } else {
            pendingCallId = null;
            pendingSessionId = null;
            if (!decisionStreamRendered) renderChat(resp, terminal, false);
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
            dim(terminal, "  审批单为空（可能已被处理）");
            return;
        }
        approvalFlow(str(resp, "sessionId"), cards, terminal, 0);
    }

    private void approvalFlow(String sessionId, List<Map<String, Object>> cards,
                              Terminal terminal, int depth) throws Exception {
        if (depth > 4) {
            dim(terminal, "  审批嵌套过深，已停止自动处理；输入 /approvals 继续");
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
                if (act == null) { dim(terminal, "  请输入 Y/A/i/S/N/q"); continue; }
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
                dim(terminal, "  ⚠ " + toolOf(card) + " 是高风险操作，不支持总是允许（本次按批准执行）");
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
                    dim(terminal, "    参数已修改（" + edited.size() + " 个键）；批准将使用修改值");
                }
                String line = askApproval(
                    "  [y]批准 [a]总是允许 [e]改参数 [s]跳过 [n]拒绝 [v]查看 [q]稍后 > ",
                    terminal);
                String act = approvalActionOf(line);
                if (act == null) { dim(terminal, "  请输入 y/a/e/s/n/v/q"); continue; }
                if ("quit".equals(act)) { markPending(sessionId, cards, terminal); return null; }
                if ("view".equals(act)) {
                    dim(terminal, "    参数: " + (edited != null
                        ? Json.write(edited) : str(card, "argsJson")));
                    continue;
                }
                if ("edit".equals(act)) {
                    editCardArgs(card, modified, terminal);
                    continue;
                }
                boolean remember = "approve-remember".equals(act);
                if (remember && alwaysAsk(card)) {
                    dim(terminal, "  ⚠ 高风险操作不支持总是允许；本次只按批准执行");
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
        dim(terminal, "  修改参数 JSON（回车保存，空行取消）；未改的键保留原值，置 null 清空该键");
        String line;
        try {
            line = reader != null ? reader.readLine("  > ", null, current) : null;
        } catch (UserInterruptException | EndOfFileException e) {
            line = null;
        }
        if (line == null || line.isBlank()) {
            dim(terminal, "  已取消修改");
            return;
        }
        try {
            var parsed = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
            if (parsed == null) {
                err(terminal, "参数必须是 JSON 对象（示例：{\"code\":\"600519\"}）");
                return;
            }
            var obj = parsed.toMap();
            modified.put(callId, obj);
            dim(terminal, "  ✓ 已修改 " + obj.size() + " 个参数；批准时将使用修改后的值");
        } catch (Exception e) {
            err(terminal, "JSON 解析失败: " + e.getMessage());
        }
    }

    private void finishApproval(String sessionId, Map<String, Object> last, Terminal terminal,
                                int depth) throws Exception {
        if (last == null) return;
        if ("APPROVAL_REQUEST".equals(str(last, "type"))) {
            var next = approvalCards(last);
            if (next.isEmpty()) {
                dim(terminal, "  审批已提交，等待恢复…");
                return;
            }
            // 新一批（续跑中再次触发）——继续走审批
            approvalFlow(str(last, "sessionId"), next, terminal, depth + 1);
            return;
        }
        pendingCallId = null;
        pendingSessionId = null;
        if (!decisionStreamRendered) renderChat(last, terminal, false);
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
        body.put("accountId", activeAccountId);
        if (remember) body.put("remember", true);
        if (comment != null && !comment.isBlank()) body.put("comment", comment);
        if (modifiedArgs != null && !modifiedArgs.isEmpty()) {
            body.put("modifiedArgs", modifiedArgs);
        }
        decisionStreamRendered = false;
        var req = auth(HttpRequest.newBuilder(URI.create(baseUrl + "/api/chat/hitl/respond?stream=1")))
            .timeout(Duration.ofMinutes(30))
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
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
        var waiter = new SpinWaiter(terminal);
        try {
            waiter.start("等待审批恢复");
            Map<String, Object> result = readChatStream(resp, terminal, waiter, true);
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
        if (!summary.isBlank()) dim(terminal, "    参数: " + summary);
        String reason = str(card, "reason");
        if (!reason.isBlank()) dim(terminal, "    原因: " + reason);
        if (alwaysAsk(card)) dim(terminal, "    ⚠ 高风险操作：每次都需要确认");
    }

    private void markPending(String sessionId, List<Map<String, Object>> cards, Terminal terminal) {
        if (!cards.isEmpty()) {
            pendingCallId = callOf(cards.get(0));
            pendingSessionId = sessionId;
        }
        dim(terminal, "  审批已挂起：输入 y/a/s/n 快速处理，或 /approvals 重新打开");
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
    private String liveLine = "";
    private int liveToolCount = 0;

    /** 原地刷新单行（\r + ANSI 清行，不换行）——进度条/工具活动。 */
    private void live(Terminal t, String content) {
        liveLine = content;
        print(t, "\r\033[2K" + content);
    }

    /** 结束当前 live 行（换行落定），后续输出从新行开始。 */
    private void sealLive(Terminal t) {
        if (!liveLine.isEmpty()) { println(t, R); liveLine = ""; }
    }

    /** 进度条：▓▓▓░░░ 8 格。 */
    private static String bar(int pct) {
        int w = 8, fill = Math.max(0, Math.min(8, Math.round(pct / 12.5f)));
        return "▓".repeat(fill) + "░".repeat(w - fill);
    }

    private void streamSSE(String pathAndQuery, Terminal terminal) throws Exception {
        var req = auth(HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery)))
            .timeout(Duration.ofMinutes(40)).GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            println(terminal, RED + "  HTTP " + resp.statusCode() + R);
            return;
        }
        try (var rdr = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = rdr.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String payload = line.substring(5).strip();
                if (payload.isEmpty()) continue;
                var ev = Json.parse(payload);
                String node = str(ev, "node");
                String status = str(ev, "status");
                if ("result".equals(status)) { sealLive(terminal); renderResult(ev, terminal); continue; }

                boolean ask = node.startsWith("ask_");
                boolean isError = "error".equals(status);
                String progress = str(ev, "progress");
                String label = str(ev, "label");
                int pct = progress.isEmpty() ? -1 : parseIntOr(progress, -1);

                // ── 分类渲染 ──
                // quick PM loop 的工具事件：node=tool（无 progress 语义）→ 单行活动指示
                if ("tool".equals(node)) {
                    if ("running".equals(status)) {
                        liveToolCount++;
                        live(terminal, CYAN + "  ⏳ 工具调用 " + liveToolCount + DIM
                            + " · " + str(ev, "tool") + " " + str(ev, "argsSummary") + R);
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
                            println(terminal, DIM + "    " + String.valueOf(summary).replace("\n", "\n    ") + R);
                    }
                } else if (isError) {
                    sealLive(terminal);
                    println(terminal, RED + "  ✗ " + label + " — " + str(ev, "message") + R);
                } else {
                    // start/running → 进度条单行
                    int shown = pct < 0 ? 0 : pct;
                    live(terminal, CYAN + "  " + bar(shown) + " " + shown + "% " + label + R);
                }
            }
        }
        sealLive(terminal);
    }

    private static int parseIntOr(String s, int def) {
        try { return Integer.parseInt(s.strip()); } catch (Exception e) { return def; }
    }

    private void renderResult(Map<String, Object> ev, Terminal terminal) {
        @SuppressWarnings("unchecked")
        var extra = ev.get("extra") != null ? (Map<String, Object>) ev.get("extra") : Map.<String, Object>of();
        println(terminal, "");
        var b = new AttributedStringBuilder();
        b.append("  ══ 诊断完成 ══", TuiTheme.bold(TuiTheme.Role.SUCCESS));
        boolean degraded = "true".equalsIgnoreCase(str(extra, "degraded"));
        if (degraded) b.append("  ⚠ 降级", TuiTheme.bold(TuiTheme.Role.ERROR));
        terminal.writer().println(b.toAnsi());
        b = new AttributedStringBuilder();
        String diagName = str(extra, "tickerName");
        if (!diagName.isBlank())
            b.append("  ").append(diagName, TuiTheme.fg(TuiTheme.Role.TEXT));
        b.append("  决策=", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(str(extra, "decision"), TuiTheme.bold(TuiTheme.Role.SUCCESS));
        b.append("  置信=", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(str(extra, "confidence") + "%", TuiTheme.fg(TuiTheme.Role.TEXT));
        b.append("  仓位=", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(str(extra, "position") + "%", TuiTheme.fg(TuiTheme.Role.TEXT));
        terminal.writer().println(b.toAnsi());

        String keyFactor = str(extra, "keyFactor");
        if (!keyFactor.isBlank()) {
            var kb = new AttributedStringBuilder();
            kb.append("  ★ ", TuiTheme.fg(TuiTheme.Role.WARNING));
            kb.append(keyFactor, TuiTheme.fg(TuiTheme.Role.TEXT));
            terminal.writer().println(kb.toAnsi());
        }
        Object reasoning = extra.get("reasoning");
        if (reasoning != null && !String.valueOf(reasoning).isBlank())
            println(terminal, "\u001b[38;5;250m  "
                + String.valueOf(reasoning).replace("\n", "\n  ") + R);
        String plan = str(extra, "investmentPlan");
        if (!plan.isBlank()) {
            header(terminal, "执行计划");
            println(terminal, DIM + "  " + plan.replace("\n", "\n  ") + R);
        }
        String inv = str(extra, "invalidation");
        if (!inv.isBlank()) {
            header(terminal, "失效条件（可证伪）");
            println(terminal, DIM + "  " + inv.replace("\n", "\n  ") + R);
        }
        String basis = str(extra, "confidenceBasis");
        if (!basis.isBlank()) {
            header(terminal, "置信度依据");
            println(terminal, DIM + "  " + basis.replace("\n", "\n  ") + R);
        }
    }

    /** GET /api/tools 按 ability 分组渲染（替代 raw JSON dump）。 */
    private void toolsFace(Terminal terminal) throws Exception {
        var data = Json.parse(getRaw("/api/tools"));
        @SuppressWarnings("unchecked")
        var abilities = (List<Map<String, Object>>) data.get("abilities");
        if (abilities == null || abilities.isEmpty()) { dim(terminal, "  工具面为空"); return; }
        header(terminal, "agent 工具面（" + abilities.size() + " abilities）");
        for (var a : abilities) {
            var b = new AttributedStringBuilder();
            b.append("  ").append(str(a, "title"), TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append(DIM + " (" + str(a, "id") + ")" + R);
            terminal.writer().println(b.toAnsi());
            dim(terminal, "    " + str(a, "whenToUse"));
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
        var data = Json.parse(getRaw("/api/roles"));
        @SuppressWarnings("unchecked")
        var roles = (List<Map<String, Object>>) data.get("roles");
        if (roles == null || roles.isEmpty()) { dim(terminal, "  角色目录为空"); return; }
        header(terminal, "诊断角色（" + roles.size() + "）— id / prompt 身份 / 职责 / 权限");
        String lastRight = "";
        for (var r : roles) {
            String right = str(r, "right");
            String rightKey = right.contains("：") ? right.substring(0, right.indexOf("：")) : right;
            if (!rightKey.equals(lastRight)) {
                dim(terminal, "  ── " + right + " ──");
                lastRight = rightKey;
            }
            var b = new AttributedStringBuilder();
            b.append("  ").append(str(r, "id"), TuiTheme.fg(TuiTheme.Role.INFO));
            b.append("  ").append(str(r, "displayName"), TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append(DIM + " (" + str(r, "identity") + ")" + R);
            terminal.writer().println(b.toAnsi());
            dim(terminal, "      " + str(r, "duty"));
        }
        dim(terminal, "  铁律：manager 质询无决策 · PM 决策无工具");
    }

    /** GET /api/metrics — LLM 观测（缓存命中率/token/成本）。 */
    private void metrics(Terminal terminal) throws Exception {
        var data = Json.parse(getRaw("/api/metrics"));
        header(terminal, "运行观测");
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
                dim(terminal, "    基准：直连官方 ≥80%——显著回落即 prompt 前缀被改动破坏");
            }
            metric(terminal, "cache tokens", str(llm, "cacheHitTokens"));
            metric(terminal, "prompt tokens", str(llm, "promptTokens"));
            metric(terminal, "估算成本", str(llm, "estimatedCost"));
        }
        Object hitRate = data.get("llmCacheHitRate");
        if (hitRate != null) metric(terminal, "llmCacheHitRate", String.valueOf(hitRate));
    }

    // ── 回测 ──


    private void backtest(String strategy, String start, String end, Terminal terminal) throws Exception {
        Map<String, Object> resp = postJson("/api/backtest/jobs",
            Map.of("strategy", strategy, "start", start, "end", end));
        String id = str(resp, "id");
        println(terminal, DIM + "  回测 job: " + id + " — 轮询中…" + R);
        for (int i = 0; i < 120; i++) {
            Thread.sleep(10_000);
            var job = Json.parse(getRaw("/api/backtest/jobs/" + id));
            String status = str(job, "status");
            if ("completed".equals(status)) {
                @SuppressWarnings("unchecked")
                var result = job.get("result") != null ? (Map<String, Object>) job.get("result") : Map.<String, Object>of();
                @SuppressWarnings("unchecked")
                var metrics = result.get("metrics") != null ? (Map<String, Object>) result.get("metrics") : Map.<String, Object>of();
                header(terminal, "回测完成: " + strategy + " " + start + "→" + end);
                metric(terminal, "收益", str(metrics, "totalReturn"));
                metric(terminal, "年化", str(metrics, "annualizedReturn"));
                metric(terminal, "回撤", str(metrics, "maxDrawdown"));
                metric(terminal, "夏普", str(metrics, "sharpe"));
                metric(terminal, "胜率", str(metrics, "winRate"));
                metric(terminal, "交易数", str(metrics, "totalTrades"));
                return;
            }
            if ("failed".equals(status)) {
                println(terminal, RED + "  回测失败: " + str(job, "error") + R);
                return;
            }
            print(terminal, DIM + "." + R);
        }
        println(terminal, YELLOW + "  轮询超时 — job " + id + " 仍在后台" + R);
    }

    // ── 布局 ──

    private static void header(Terminal t, String title) {
        int cols = terminalWidth(t);
        // 窄终端：标题本身先按显示宽度换行，避免标题+分隔线硬折行
        if (displayWidth(title) > Math.max(12, cols - 8)) {
            for (String part : wrapProse(title, Math.max(8, cols - 4))) {
                println(t, new AttributedStringBuilder()
                    .append("  " + part, TuiTheme.bold(TuiTheme.Role.PRIMARY)).toAnsi());
            }
            println(t, new AttributedStringBuilder()
                .append("  " + "─".repeat(Math.max(4, cols - 4)),
                    TuiTheme.fg(TuiTheme.Role.SUBTLE)).toAnsi());
            return;
        }
        println(t, "");
        var b = new AttributedStringBuilder();
        b.append("  " + title, TuiTheme.bold(TuiTheme.Role.PRIMARY));
        int lineWidth = Math.max(4, Math.min(50, cols - 4) - displayWidth(title));
        b.append("  " + "─".repeat(lineWidth), TuiTheme.fg(TuiTheme.Role.SUBTLE));
        t.writer().println(b.toAnsi());
    }

    private static void row(Terminal t, String label, String count, int total) {
        int n = 0;
        try { n = Integer.parseInt(count.strip()); } catch (Exception ignored) { }
        double pct = total > 0 ? n * 100.0 / total : 0;
        var b = new AttributedStringBuilder();
        b.append("  ").append(pct >= 95 ? "✓" : pct >= 60 ? "◐" : "✗",
            TuiTheme.fg(pct >= 95 ? TuiTheme.Role.SUCCESS : pct >= 60 ? TuiTheme.Role.WARNING : TuiTheme.Role.ERROR));
        b.append(" ").append(label, TuiTheme.fg(TuiTheme.Role.TEXT));
        b.append("  " + n + "/" + total + " (" + String.format("%.1f", pct) + "%)",
            TuiTheme.fg(pct >= 95 ? TuiTheme.Role.MUTED : TuiTheme.Role.WARNING));
        t.writer().println(b.toAnsi());
    }

    private static void metric(Terminal t, String label, String value) {
        var b = new AttributedStringBuilder();
        b.append("  " + label + ": ", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(value, TuiTheme.bold(TuiTheme.Role.STRONG));
        t.writer().println(b.toAnsi());
    }

    /**
     * 终端写入互斥锁：等待指示器的 ticker 线程与主线程（流式正文/工具行）都会写终端，
     * 不加锁会出现"一行被竖着劈开两半"。所有输出都走这把锁。
     */
    private static final Object OUT_LOCK = new Object();

    private static void println(Terminal t, String s) {
        synchronized (OUT_LOCK) { t.writer().println(s); t.flush(); }
    }

    private static void print(Terminal t, String s) {
        synchronized (OUT_LOCK) { t.writer().print(s); t.flush(); }
    }

    private static void dim(Terminal t, String s) { println(t, DIM + s + R); }
    private static void hint(Terminal t, String s) { println(t, YELLOW + "  " + s + R); }

    private void section(Terminal t, String title, String rawJson) {
        header(t, title);
        println(t, DIM + "  " + rawJson.replace(",", ",\n  ").replace("{", "")
            .replace("}", "").replace("[", "").replace("]", "").strip() + R);
    }

    private void help(Terminal t) {
        header(t, "命令");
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
        for (var it : items) col = Math.max(col, displayWidth(it.cmd()));
        // 命令列封顶，避免一个超长用法把所有说明推到屏幕很右侧
        col = Math.min(col, 36);
        String group = "";
        for (var it : items) {
            if (!it.group().equals(group)) {
                group = it.group();
                println(t, "");
                println(t, new AttributedStringBuilder().append("  " + group,
                    TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
            }
            var b = new AttributedStringBuilder();
            b.append("    " + it.cmd(), TuiTheme.fg(TuiTheme.Role.PRIMARY));
            int pad = Math.max(2, col - displayWidth(it.cmd()) + 2);
            b.append(" ".repeat(pad) + it.desc(), TuiTheme.fg(TuiTheme.Role.MUTED));
            t.writer().println(b.toAnsi());
        }
        dim(t, "\n  直接输入文字 = 对话（工具循环 + 审批）");
        dim(t, "  Ctrl-J 换行 · Enter 发送 · ↑/↓ 历史 · Tab 补全\n");
    }

    private static void banner(Terminal t) {
        int width = Math.max(28, Math.min(52, terminalWidth(t) - 4));
        println(t, "");
        var b = new AttributedStringBuilder();
        b.append("  free-harness", TuiTheme.bold(TuiTheme.Role.TEXT));
        b.append("  ·  agent terminal\n", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append("  " + "─".repeat(width), TuiTheme.fg(TuiTheme.Role.SUBTLE));
        t.writer().println(b.toAnsi());
    }

    private static void err(Terminal t, String msg) {
        t.writer().println(new AttributedStringBuilder()
            .append("  ✗ " + msg, TuiTheme.fg(TuiTheme.Role.ERROR)).toAnsi());
    }

    // ── 首启（/setup，幂等）─────────────────────────────────

    /**
     * /setup：检查首启状态；已就绪不动，缺数据触发快速补采（自选 × 近 1 年）并等待。
     * 幂等：采集中重复执行只观察进度；已采数据由 backfill doneCodes 跳过，不会重拉。
     */
    private void setup(Terminal terminal) throws Exception {
        var status = Json.parse(getRaw("/api/boot/status"));
        // ① LLM 向导：供应商 → Base URL → Key → 模型（/models 探测）→ 保存 → 真实 chat 校验
        if (reader != null) setupLlm(terminal);
        status = Json.parse(getRaw("/api/boot/status"));
        // ② 联网（可选）：开关 + 搜索 Key（回车跳过）
        if (reader != null) {
            try {
                String on = reader.readLine("  启用联网搜索？(y/N): ");
                if (on != null && on.strip().toLowerCase().startsWith("y")) {
                    postJson("/api/setup/search", Map.of("enabled", true));
                    println(terminal, GREEN + "  ✓ 联网已开启" + R);
                }
                String sk = readSecret(terminal,
                    "  搜索 API Key（可选，回车跳过；配置后走 DeepSeek 搜索）: ");
                if (sk != null && !sk.isBlank()) {
                    postJson("/api/setup/search", Map.of("apiKey", sk.strip()));
                    println(terminal, GREEN + "  ✓ 搜索 Key 已保存" + R);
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
                dim(terminal, "  后台全市场补数仍在进行（不影响使用）");
            }
            return;
        }
        if ("collecting".equals(str(status, "stage"))) {
            dim(terminal, "  初始化已在运行，等待进度…");
        } else {
            dim(terminal, "  启动快速初始化：自选 × 近 1 年（已采数据不会重拉）…");
            try {
                postJson("/api/boot/start", Map.of());
            } catch (Exception e) {
                err(terminal, "启动失败：" + e.getMessage());
                return;
            }
        }
        int consecutiveFailures = 0;
        try {
            for (int i = 0; i < 900; i++) {   // 2s × 900 ≈ 30 分钟
                Thread.sleep(2000);
                Map<String, Object> st;
                try {
                    st = Json.parse(getRaw("/api/boot/status"));
                    consecutiveFailures = 0;
                } catch (InterruptedException ie) {
                    throw ie;
                } catch (Exception pollError) {
                    // 单次轮询失败不终止等待：连续 3 次才放弃并提示
                    if (++consecutiveFailures >= 3) {
                        clearLine(terminal);
                        hint(terminal, "状态轮询连续失败 3 次（" + pollError.getMessage() + "）——稍后再 /setup");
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
                    err(terminal, "初始化未完成：" + str(st, "error"));
                    hint(terminal, "可重试 /setup（已采数据不会重拉）");
                    return;
                }
                if ("completed".equals(phaseStatus(st))) {
                    clearLine(terminal);
                    println(terminal, statusLine(st, barWidth(terminal, 4), "  "));
                    printReadinessIssues(terminal, st);
                    hint(terminal, "采集已完成，但仍有股票未就绪 — 按上方原因补数或跳过");
                    return;
                }
            }
        } catch (InterruptedException e) {
            // Ctrl-C 离开准备页 = 跳过（P2-A）：后端在延迟后仍未就绪会自己开始准备
            Thread.currentThread().interrupt();
            deferPreparation();
            throw e;
        }
        hint(terminal, "等待超时 — 后台仍在继续，稍后再 /setup 查看");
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
            println(terminal, GREEN + "  ✓ 数据就绪" + R);
            return;
        }
        println(terminal, statusLine(st, barWidth(terminal, 4), "  "));
        printReadinessIssues(terminal, st);
        hint(terminal, "数据仍在准备 — 输入 /setup 查看进度或配置密钥");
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
            dim(terminal, "  … 另有 " + (issues.size() - shown) + " 只未就绪");
        }
    }

    private Map<String, Object> fetchBootStatus() {
        try {
            return Json.parse(getRaw("/api/boot/status"));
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
        if (target.isEmpty()) { hint(terminal, "/key llm | /key search"); return; }
        if (!"llm".equals(target) && !"search".equals(target)) {
            hint(terminal, "未知目标 " + target + " — 可选 llm / search");
            return;
        }
        String prompt = "  " + (target.equals("llm") ? "LLM" : "搜索") + " API Key（输入不回显，回车跳过）: ";
        String key;
        try {
            key = readSecret(terminal, prompt);
        } catch (Exception e) {
            return;
        }
        if (key == null || key.isBlank()) { dim(terminal, "  已跳过"); return; }
        try {
            if ("llm".equals(target)) {
                postJson("/api/setup/llm", Map.of("apiKey", key.strip()));
            } else {
                postJson("/api/setup/search", Map.of("apiKey", key.strip()));
            }
            println(terminal, GREEN + "  ✓ 已保存并热生效" + R);
        } catch (Exception e) {
            err(terminal, "保存失败：" + e.getMessage());
        }
    }

    /**
     * `/backfill <code> [since]` — 显式补数（不依赖模型理解；调 POST /api/data/backfill）。
     * since 缺省 = `collect.historyYears` 的年初对齐值（服务端同一口径，这里只提示）。
     */
    private void backfillCommand(String[] parts, Terminal terminal) throws Exception {
        String code = parts.length > 1 ? parts[1].strip() : "";
        if (!code.matches("(?<!\\d)\\d{6}(?!\\d)")) {
            hint(terminal, "用法: /backfill <6 位代码> [since YYYY-MM-DD]");
            return;
        }
        String since = parts.length > 2 ? parts[2].strip() : "";
        if (!since.isEmpty() && !since.matches("\\d{4}-\\d{2}-\\d{2}")) {
            hint(terminal, "since 需为 YYYY-MM-DD（例如 2015-01-01）");
            return;
        }
        String path = "/api/data/backfill?codes=" + code + "&phases=kline_daily,fundamentals"
            + (since.isEmpty() ? "" : "&since=" + since);
        try {
            var resp = postJsonRaw(path);
            if (resp.statusCode() != 200) {
                err(terminal, "补数启动失败: HTTP " + resp.statusCode() + " " + brief(resp.body()));
                return;
            }
            println(terminal, GREEN + "  ✓ 补数任务已启动（" + code
                + (since.isEmpty() ? "，since 用默认窗口" : "，since " + since) + "）" + R);
            dim(terminal, "  异步执行；进度: /coverage " + code + "　或 GET /api/data/backfill/progress");
        } catch (Exception e) {
            err(terminal, "补数启动失败: " + e.getMessage());
        }
    }

    /** `/coverage [code]` — 覆盖与缺口摘要（GET /api/data/coverage）。 */
    private void coverageCommand(String[] parts, Terminal terminal) throws Exception {
        String code = parts.length > 1 ? parts[1].strip() : "";
        String path = "/api/data/coverage" + (code.isEmpty() ? "" : "?code=" + code);
        try {
            var data = Json.parse(getRaw(path, 20));
            header(terminal, code.isEmpty() ? "全市场数据覆盖" : "数据覆盖 " + code);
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
                println(terminal, sb.toString());
            }
            // 单码时把缺口段也列出来（最多 5 段）
            if (!code.isEmpty() && data.get("kline") instanceof Map<?, ?> k
                && k.get("gaps") instanceof Map<?, ?> g && g.get("segments") instanceof List<?> segs) {
                for (Object o : segs.stream().limit(5).toList()) {
                    if (o instanceof Map<?, ?> seg && seg.get("from") != null) {
                        dim(terminal, "  缺口段: " + seg.get("from") + " → " + seg.get("to"));
                    } else if (o instanceof Map<?, ?> seg && seg.get("note") != null) {
                        dim(terminal, "  " + seg.get("note"));
                    }
                }
            }
        } catch (Exception e) {
            err(terminal, "覆盖查询失败：" + e.getMessage());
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
        if (!a.equals("on") && !a.equals("off")) { hint(terminal, "/web on | /web off | /web test [query]"); return; }
        try {
            postJson("/api/setup/search",
                Map.of("enabled", a.equals("on")));
            println(terminal, GREEN + "  ✓ 联网已" + (a.equals("on") ? "开启" : "关闭") + R);
            statusCommand(terminal);
        } catch (Exception e) {
            err(terminal, "切换失败：" + e.getMessage());
        }
    }

    /** `/web test [query]` — GET /api/setup/web-probe，打印 enabled/backend/detail/前几条结果。 */
    private void webProbe(Terminal terminal, String query) {
        String q = query == null || query.isBlank() ? "ping" : query.strip();
        try {
            var d = Json.parse(getRaw("/api/setup/web-probe?q="
                + java.net.URLEncoder.encode(q, StandardCharsets.UTF_8), 30));
            boolean enabled = Boolean.TRUE.equals(d.get("enabled"));
            boolean ok = Boolean.TRUE.equals(d.get("ok"));
            println(terminal, (ok ? GREEN + "  ✓ " : YELLOW + "  ! ")
                + "联网=" + (enabled ? "开" : "关")
                + " · 后端=" + (d.get("backend") != null ? d.get("backend") : "—")
                + " · " + d.get("detail") + R);
            if (d.get("results") instanceof List<?> rs) {
                for (Object o : rs.stream().limit(5).toList()) {
                    if (o instanceof Map<?, ?> r) {
                        dim(terminal, "    - " + r.get("title") + "　" + r.get("url"));
                    }
                }
            }
        } catch (Exception e) {
            err(terminal, "联网自检失败：" + e.getMessage());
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
        try { st = Json.parse(getRaw("/api/setup")); }
        catch (Exception e) { st = Map.of(); }
        Map<?, ?> llm = st.get("llm") instanceof Map<?, ?> m ? m : Map.of();
        boolean configured = Boolean.TRUE.equals(llm.get("configured"));
        String currentProvider = strMap(llm, "providerId");
        String currentBase = strMap(llm, "baseUrl");
        if (configured) {
            println(terminal, "  LLM    : " + currentProvider + " · "
                + strMap(llm, "masked") + " · " + strMap(llm, "fastModel")
                + " / " + strMap(llm, "deepModel"));
            String again = reader.readLine("  重新配置 LLM？(y/N): ");
            if (again == null || !again.strip().toLowerCase().startsWith("y")) return;
        }

        List<Map<String, Object>> providers = fetchProviders();
        if (providers.isEmpty()) { err(terminal, "provider 列表不可用（后端 /api/setup/providers 无响应）"); return; }
        println(terminal, "  选择供应商:");
        for (int i = 0; i < providers.size(); i++) {
            var p = providers.get(i);
            println(terminal, "   " + (i + 1) + ") " + str(p, "label")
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
        if (base.isBlank()) { err(terminal, "Base URL 不能为空"); return; }

        String key;
        try { key = readSecret(terminal, "  API Key（输入不回显，回车保留现值）: "); }
        catch (Exception e) { key = null; }
        boolean keyOptional = Boolean.TRUE.equals(provider.get("keyOptional"));
        boolean providerChanged = !pid.equals(currentProvider) || !base.equals(currentBase);
        if ((key == null || key.isBlank()) && !configured && !keyOptional) {
            dim(terminal, "  未输入 key，跳过 LLM 配置（可稍后 /setup 重来）");
            return;
        }
        if ((key == null || key.isBlank()) && configured && providerChanged && !keyOptional) {
            err(terminal, "切换供应商/网关需要输入新 API Key（避免把旧 key 发到新网关）");
            return;
        }

        List<String> models = probeModels(terminal, base, key);
        String fastDef = str(provider, "fastModel");
        String fast = chooseModel(terminal, models, fastDef, "fast");
        if (fast.isBlank()) { dim(terminal, "  未选择模型，跳过"); return; }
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
            postJson("/api/setup/llm", body);
        } catch (Exception e) {
            err(terminal, "LLM 配置保存失败：" + e.getMessage());
            return;
        }
        try {
            var check = postJson("/api/setup/test", Map.of("target", "llm"));
            if (Boolean.TRUE.equals(check.get("ok"))) {
                println(terminal, GREEN + "  ✓ LLM 已配置并通过真实 chat 校验（"
                    + check.get("detail") + "）" + R);
            } else {
                err(terminal, "LLM 已保存，但连通性校验失败：" + check.get("detail"));
                dim(terminal, "  可重新 /setup 覆盖；手工改 config.toml/config.json 约 1s 内自动生效");
            }
        } catch (Exception e) {
            dim(terminal, "  LLM 已保存；连通性校验请求失败：" + e.getMessage());
        }
    }

    private List<Map<String, Object>> fetchProviders() {
        try {
            var m = Json.parse(getRaw("/api/setup/providers"));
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
            var r = postJson("/api/setup/models", body);
            var out = new ArrayList<String>();
            if (r.get("models") instanceof List<?> list) {
                for (Object o : list) {
                    if (o != null && !String.valueOf(o).isBlank()) out.add(String.valueOf(o));
                }
            }
            String err = str(r, "error");
            if (!err.isBlank()) dim(terminal, "  模型列表探测失败（可手输）: " + err);
            return out;
        } catch (Exception e) {
            dim(terminal, "  模型列表探测失败（可手输）: " + e.getMessage());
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
                    dim(terminal, "  模型名不能为空");
                    continue;
                }
                return v.strip();
            }
            int show = Math.min(models.size(), 20);
            println(terminal, "  可选模型（" + label + "）:");
            for (int i = 0; i < show; i++) {
                println(terminal, "   " + (i + 1) + ") " + models.get(i));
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
                dim(terminal, "  序号超出范围");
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
            traceExpanded = arg.equals("on");
            try {
                postJson("/api/settings/tui", Map.of("traceExpanded", traceExpanded));
                println(terminal, GREEN + "  ✓ 工具调用实时展开："
                    + (traceExpanded ? "开" : "关（默认折叠）") + " · 已记住" + R);
            } catch (Exception e) {
                println(terminal, GREEN + "  ✓ 工具调用实时展开："
                    + (traceExpanded ? "开" : "关（默认折叠）") + R);
                dim(terminal, "  偏好保存失败（本次会话仍生效）: " + e.getMessage());
            }
            return;
        }
        if (!arg.isEmpty()) { hint(terminal, "/trace | /trace on|off"); return; }
        println(terminal, "  当前：工具轨迹" + (traceExpanded ? "实时展开" : "默认折叠"));
        if (lastToolTrace.isEmpty()) { dim(terminal, "  上一轮没有工具调用"); return; }
        header(terminal, "上一轮工具轨迹（" + turnToolCount + " 次）");
        for (String entry : lastToolTrace) {
            println(terminal, TuiTheme.BODY + "  " + entry.replace("\n", "\n  ") + R);
        }
        dim(terminal, "  提示: /trace on 可让之后的工具调用实时展开");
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
        try { st = Json.parse(getRaw(url)); }
        catch (Exception e) { err(terminal, "两融数据不可读：" + e.getMessage()); return; }
        if (st.get("error") != null) { err(terminal, "两融数据不可用：" + st.get("error")); return; }
        header(terminal, code == null ? "两融 · 沪深两市（T+1）" : "两融 · " + code);
        Map<?, ?> latest = st.get("latest") instanceof Map<?, ?> m ? m : Map.of();
        if (latest.isEmpty()) { dim(terminal, "  源端暂无两融数据"); return; }
        int W = terminalWidth(terminal);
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
            println(terminal, b1.toAnsi());
            var b2 = new AttributedStringBuilder();
            if (pct != null) {
                b2.append("  占流通 " + pct + " · ", TuiTheme.fg(TuiTheme.Role.MUTED));
            }
            b2.append("当日净买入 ", TuiTheme.fg(TuiTheme.Role.MUTED));
            b2.append(net, TuiTheme.bold(dbl(latest.get("financingNetYi")) >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR));
            b2.append(" 亿 · " + date, TuiTheme.fg(TuiTheme.Role.MUTED));
            println(terminal, b2.toAnsi());
        } else {
            println(terminal, metricLine("融资余额", balance, "亿", TuiTheme.Role.STRONG, true));
            println(terminal, metricLine("两融余额", total, "亿", TuiTheme.Role.TEXT, false));
            if (pct != null) println(terminal, metricLine("占流通", pct, null, TuiTheme.Role.TEXT, false));
            TuiTheme.Role netColor = dbl(latest.get("financingNetYi")) >= 0
            ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR;
            if (W >= 40) {
                println(terminal, metricLine("当日净买入", net, "亿 · " + date, netColor, true));
            } else {
                println(terminal, metricLine("当日净买入", net, "亿", netColor, true));
                println(terminal, metricLine("日期", date, null, TuiTheme.Role.MUTED, false));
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
                println(terminal, c.toAnsi());
            } else if (W >= 40) {
                println(terminal, new AttributedStringBuilder()
                    .append("  1日 " + d1 + " 亿 · 5日 " + d5 + " 亿",
                        TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                println(terminal, new AttributedStringBuilder()
                    .append("  10日 " + d10 + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
            } else {
                println(terminal, new AttributedStringBuilder()
                    .append("  1日 " + d1 + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                println(terminal, new AttributedStringBuilder()
                    .append("  5日 " + d5 + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                println(terminal, new AttributedStringBuilder()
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
            println(terminal, "");
            println(terminal, new AttributedStringBuilder()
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
                println(terminal, row.toAnsi());
            }
            if (points.size() >= 2) {
                var spark = new java.util.ArrayList<Double>();
                for (var p : points) spark.add(dbl(p.get("financingBalanceYi")));
                double min = spark.stream().mapToDouble(Double::doubleValue).min().orElse(0);
                double max = spark.stream().mapToDouble(Double::doubleValue).max().orElse(0);
                if (W >= 34) {
                    int maxSpark = Math.max(4, Math.min(spark.size(), W - 22));
                    var tail = spark.subList(spark.size() - maxSpark, spark.size());
                    println(terminal, new AttributedStringBuilder()
                        .append("  余额趋势 " + sparkline(tail) + "  ", TuiTheme.fg(TuiTheme.Role.TEXT))
                        .append(String.format("%.0f–%.0f 亿", min, max),
                            TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
                } else {
                    println(terminal, new AttributedStringBuilder()
                        .append(String.format("  余额 %.0f→%.0f 亿", spark.get(0), spark.get(spark.size() - 1)),
                            TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                }
            }
            for (String line : wrapStyledMarkdown(
                "口径：交易所 T+1 汇总；净买入=融资买入-融资偿还，余额变化含其他调整。",
                Math.max(16, W - 2), false)) {
                println(terminal, "  " + line);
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
        try { st = Json.parse(getRaw("/api/northbound?top=" + top)); }
        catch (Exception e) { err(terminal, "北向数据不可读：" + e.getMessage()); return; }
        if (st.get("error") != null) { err(terminal, "北向数据不可用：" + st.get("error")); return; }
        int W = terminalWidth(terminal);
        header(terminal, "北向 · 成交口径（沪股通+深股通）");
        String note = str(st, "note");
        var noteLines = wrapStyledMarkdown(note, Math.max(16, W - 6), false);
        for (int i = 0; i < noteLines.size(); i++) {
            println(terminal, i == 0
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
                println(terminal, b.toAnsi());
            } else if (W >= 50) {
                println(terminal, new AttributedStringBuilder()
                    .append("  " + date + " 成交 ", TuiTheme.fg(TuiTheme.Role.MUTED))
                    .append(total + " 亿", TuiTheme.bold(TuiTheme.Role.STRONG)).toAnsi());
                println(terminal, new AttributedStringBuilder()
                    .append("  沪 " + sh + " / 深 " + sz + " 亿 · " + deals + " 笔",
                        TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
            } else {
                println(terminal, new AttributedStringBuilder()
                    .append("  " + date + " 成交 " + total + " 亿",
                        TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                println(terminal, new AttributedStringBuilder()
                    .append("  沪 " + sh + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                println(terminal, new AttributedStringBuilder()
                    .append("  深 " + sz + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                println(terminal, new AttributedStringBuilder()
                    .append("  " + deals + " 笔", TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
            }
        }
        @SuppressWarnings("unchecked")
        var rows = st.get("top") instanceof List<?> l ? l : List.of();
        if (!rows.isEmpty()) {
            println(terminal, "");
            println(terminal, new AttributedStringBuilder()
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
                    println(terminal, b.toAnsi());
                } else if (W >= 40) {
                    var b1 = new AttributedStringBuilder();
                    b1.append(String.format("  %2d ", i++), TuiTheme.fg(TuiTheme.Role.MUTED));
                    b1.append(name, TuiTheme.fg(TuiTheme.Role.TEXT));
                    b1.append("  " + channel + "  " + String.format("%.2f", amt) + " 亿",
                        TuiTheme.fg(TuiTheme.Role.MUTED));
                    b1.append(String.format("  %+.2f%%", ch),
                        TuiTheme.fg(ch >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR));
                    println(terminal, b1.toAnsi());
                    int barWidth = Math.max(4, Math.min(16, W - 24));
                    var b2 = new AttributedStringBuilder();
                    int len = max <= 0 ? 0 : (int) Math.round(amt / max * barWidth);
                    b2.append("      " + "█".repeat(Math.max(amt > 0 ? 1 : 0, len)),
                        TuiTheme.fg(TuiTheme.Role.PRIMARY));
                    if (m.get("mutualRatio") != null) {
                        b2.append(String.format("  占比 %.1f%%", dbl(m.get("mutualRatio"))),
                            TuiTheme.fg(TuiTheme.Role.MUTED));
                    }
                    println(terminal, b2.toAnsi());
                } else {
                    println(terminal, new AttributedStringBuilder()
                        .append(String.format("  %2d ", i++) + name + " " + channel,
                            TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                    println(terminal, new AttributedStringBuilder()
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
                    println(terminal, b3.toAnsi());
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
        int w = displayWidth(s);
        return w >= width ? s : s + " ".repeat(width - w);
    }

    private void statusCommand(Terminal terminal) throws Exception {
        Map<String, Object> st;
        try {
            st = Json.parse(getRaw("/api/setup"));
        } catch (Exception e) {
            err(terminal, "设置状态不可读：" + e.getMessage());
            return;
        }
        header(terminal, "配置状态");
        Map<?, ?> llm = st.get("llm") instanceof Map<?, ?> m ? m : Map.of();
        println(terminal, "  LLM    : " + (Boolean.TRUE.equals(llm.get("configured"))
            ? "已配置 " + llm.get("masked") + " · provider " + llm.get("providerId")
                + " · " + llm.get("fastModel") + " / " + llm.get("deepModel")
                + " · 网关 " + llm.get("baseUrl")
            : "未配置（对话/诊断会提示，其它功能照常）"));

        Map<?, ?> search = st.get("search") instanceof Map<?, ?> m ? m : Map.of();
        Map<?, ?> web = st.get("webTools") instanceof Map<?, ?> m ? m : Map.of();
        Object effective = search.get("effective");
        println(terminal, "  联网   : " + (Boolean.TRUE.equals(web.get("enabled")) ? "开" : "关")
            + " · 后端链 " + search.get("backends")
            + " · 生效 " + effective
            + (Boolean.TRUE.equals(search.get("configured"))
                ? " · 搜索 key " + search.get("masked") : " · 未配置搜索密钥（只走 DDG 兜底）"));

        try {
            var boot = Json.parse(getRaw("/api/boot/status"));
            println(terminal, "  数据   : " + statusLine(boot, barWidth(terminal, 8), ""));
            printReadinessIssues(terminal, boot);
        } catch (Exception e) {
            println(terminal, "  数据   : 状态不可读（" + e.getMessage() + "）");
        }
    }

    /**
     * 拉取诊断完成事件（游标增量），有则打印一行提示——异步 {@code run_diagnosis} 的
     * 完成通知在 TUI 侧就靠这个，不阻塞输入。
     */
    private void pollDiagnosisEvents(Terminal terminal) {
        try {
            var d = Json.parse(getRaw("/api/diagnosis/events?after=" + diagnosisEventCursor, 3));
            if (d.get("events") instanceof List<?> evs) {
                for (Object o : evs) {
                    if (!(o instanceof Map<?, ?> e)) continue;
                    String code = String.valueOf(e.get("code"));
                    boolean failed = "diagnosis.failed".equals(String.valueOf(e.get("type")));
                    if (failed) {
                        err(terminal, "✗ " + code + " 诊断失败"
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
            if (d.get("cursor") instanceof Number n) diagnosisEventCursor = n.longValue();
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
            postJson("/api/boot/defer", Map.of());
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

    private String getRaw(String path) throws Exception {
        return getRaw(path, 60);
    }

    /** 带超时的 GET（秒）——首屏装饰性请求不该把进 prompt 拖住。 */
    private String getRaw(String path, int timeoutSeconds) throws Exception {
        var resp = http.send(auth(HttpRequest.newBuilder(URI.create(baseUrl + path)))
                .timeout(Duration.ofSeconds(timeoutSeconds)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200)
            throw new IllegalStateException("HTTP " + resp.statusCode());
        return resp.body();
    }

    /** POST 但保留原始响应（补数端点会把 400 的地板拒绝文案回给用户，不能吞成异常）。 */
    private HttpResponse<String> postJsonRaw(String path) throws Exception {
        var req = auth(HttpRequest.newBuilder(URI.create(baseUrl + path)))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> postJson(String path, Object body) throws Exception {
        var req = auth(HttpRequest.newBuilder(URI.create(baseUrl + path)))
            .timeout(Duration.ofMinutes(10))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400)
            throw new IllegalStateException("HTTP " + resp.statusCode() + ": " + resp.body());
        return Json.parse(resp.body());
    }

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

    private static String str(Map<String, Object> m, String k) {
        Object v = m != null ? m.get(k) : null;
        return v != null ? String.valueOf(v) : "";
    }
}
