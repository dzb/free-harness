package com.jujin.harness.app.tui;

import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedStringBuilder;

import java.util.Map;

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
    /** 状态栏控制器（B5e 外移）。 */
    private final TuiStatusController status;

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
        var program = new TuiProgramCommands(api, state);
        this.status = new TuiStatusController(api, state);
        this.router = new TuiCommandRouter(
            java.util.List.of(chatCommands, research, account, systemCommands, settingsCommands,
                data, program),
            java.util.List.of("/diag", "/val", "/inv", "/bt", "/search", "/alerts", "/pf",
                "/memory", "/roles", "/metrics", "/health", "/tools", "/trace", "/margin",
                "/north", "/setup", "/key", "/web", "/status", "/theme", "/accounts",
                "/account", "/approvals", "/mode", "/backfill", "/coverage", "/new", "/sessions", "/switch",
                "/attach", "/notices", "/stop", "/help", "/quit"));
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
            int code = TuiStartup.reportFatal(t);
            System.exit(code);
        }
    }

    private static void run(String[] args) throws Exception {
        String url = null;
        for (int i = 0; i < args.length; i++)
            if ("--url".equals(args[i]) && i + 1 < args.length) url = args[++i];
        if (url == null) url = TuiStartup.discoverBaseUrl();

        var tui = new TuiMain(url);
        Terminal terminal = TuiStartup.buildTerminal();
        var reader0 = LineReaderBuilder.builder()
            .terminal(terminal)
            .completer(tui.completer())
            .variable(LineReader.HISTORY_FILE,
                DataLayout.homeDir().resolve("tui_history"))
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
        TuiStartup.banner(terminal);
        if (TuiStartup.isDumb(terminal)) {
            TuiTerminal.hint(terminal, "dumb 终端：无行编辑/补全；如需完整交互请用 TERM=xterm-256color");
        }
        // 后端不可达不再直接 return：等它（进度条 + 按秒重试），到点照样进交互循环
        try {
        // 上限可用 -Dharness.tui.waitBackendMs 覆盖（排障/自动化测试用）
        long waitMs = Long.getLong("harness.tui.waitBackendMs", TuiStartup.WAIT_BACKEND_MS);
        if (!TuiStartup.waitForBackend(tui.api, terminal, waitMs)) {
            TuiTerminal.hint(terminal, "后端仍未就绪 — 照常进入命令行（命令会报连接错误）；日志: "
                + DataLayout.logsDir().resolve("backend.log"));
        } else {
            tui.systemCommands.showStartupStatus(terminal);
        }
        var reader = reader0;
        tui.status.loadStatus(terminal);
        tui.loadPrefs();
        tui.chatCommands.restoreSession(terminal);
        tui.status.startPoller();
        tui.status.printStatusBar(terminal);

        while (true) {
            tui.status.pollDiagnosisEvents(terminal);   // 异步诊断完成通知（有则打印一行）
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
                    TuiTerminal.divider(terminal);
                    tui.status.markChatFinished();
                } else {
                    tui.chatCommands.chat(line, terminal);
                    tui.status.markChatFinished();
                }
                tui.status.printStatusBar(terminal);   // 每条命令/每轮对话后刷新状态行
            } catch (UserInterruptException ignored) {
            } catch (EndOfFileException e) { break;
            } catch (Exception e) {
                TuiTerminal.err(terminal, e.getMessage());
                tui.status.printStatusBar(terminal);
            }
        }
        TuiTerminal.println(terminal, DIM + "  再见" + R);
        } finally {
            tui.status.stopPoller();
            // JLine 自己管 raw mode；提前 enterRawMode 会让后续输入失灵（pty 实测）
        }
    }
    private Completer completer() {
        return (rdr, line, candidates) -> {
            String word = line.word().strip();
            if (word.startsWith("/"))
                for (String cmd : router.commands())
                    if (cmd.startsWith(word)) candidates.add(new Candidate(cmd));
        };
    }
    private void command(String line, Terminal terminal) throws Exception {
        String[] parts = line.split("\\s+", 4);
        if (parts.length == 0) return;
        router.route(parts[0], parts, terminal);
    }



    /** 提示符显示当前账号：local / local[A]。 */
    String promptLabel() {
        return "default".equals(state.activeAccountId()) ? "local" : "local[" + state.activeAccountId() + "]";
    }
}
