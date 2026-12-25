package com.jujin.harness.app.tui;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.jline.terminal.Terminal;
import org.jline.utils.AttributedStringBuilder;

import com.jujin.harness.app.chat.ChatAgent;

/** TUI 状态栏（B5e）：启动首屏/1.5s poller/快照缓存/结束本地清 busy/诊断完成通知。 */
final class TuiStatusController {

    private final TuiApiClient api;
    private final TuiSessionState state;

    TuiStatusController(TuiApiClient api, TuiSessionState state) {
        this.api = api;
        this.state = state;
    }

    void loadStatus(Terminal terminal) {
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
            TuiTerminal.println(terminal, b.toAnsi());
        } catch (Exception ignored) { state.setToolCount(0); }
    }
    void printStatusBar(Terminal terminal) {
        var snap = state.statusSnapshot();
        if (snap == null) snap = fetchSnapshot();   // 仅启动/未 startPoller 的兜底
        if (snap == null) return;
        TuiTerminal.println(terminal, TuiMain.DIM + "  " + TuiStatusLine.render(snap) + TuiMain.R);
    }
    void startPoller() {
        if (state.statusPollerRunning()) return;
        fetchSnapshot();   // 启动首屏需要确定在线/审批，不放在每条命令路径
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
                fetchSnapshot();
            }
        });
        state.setStatusPoller(poller);
    }
    void stopPoller() {
        state.setStatusPollerRunning(false);
        var t = state.statusPoller();
        if (t != null) t.interrupt();
        state.setStatusPoller(null);
    }
    void markChatFinished() {
        var s = state.statusSnapshot();
        if (s == null) return;
        int pending = s.pendingHitl();
        if (state.pendingCallId() != null && pending == 0) pending = 1;
        if (state.pendingCallId() == null) pending = 0;
        state.setStatusSnapshot(new TuiStatusLine.Snapshot(s.online(), s.account(),
            state.activeSessionId(), false, pending, s.queuedChat(), s.queuedSteers(),
            s.queueState(), s.unreadNotices()));
    }
    TuiStatusLine.Snapshot fetchSnapshot() {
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
        var previous = state.statusSnapshot();
        int unreadNotices = previous == null ? 0 : previous.unreadNotices();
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

        if (state.activeSessionId() != null && !state.activeSessionId().isBlank()) {
            try {
                String path = "/api/program/notices?sessionId="
                    + java.net.URLEncoder.encode(state.activeSessionId(), StandardCharsets.UTF_8)
                    + "&userId=" + ChatAgent.DEFAULT_USER_ID
                    + "&accountId=" + java.net.URLEncoder.encode(
                        state.activeAccountId(), StandardCharsets.UTF_8)
                    + "&unreadOnly=true";
                var inbox = TuiJson.Json.parse(api.getRaw(path, 2));
                // TuiJson 会把非法 JSON 回落空 map；缺 unread 视为失败，保留旧值。
                if (!(inbox.get("unread") instanceof Number n)) {
                    throw new IllegalStateException("notices response missing unread");
                }
                unreadNotices = Math.max(0, n.intValue());
            } catch (Exception ignored) {
                // 通知接口失败/解析失败：保留上一快照值（首次 0），不打断状态行
            }
        }

        state.setStatusSnapshot(new TuiStatusLine.Snapshot(online,
            "default".equals(state.activeAccountId()) ? "local" : state.activeAccountId(),
            state.activeSessionId(), busy, pending, queued, steers, queueState,
            unreadNotices));
        state.setStatusFetchedAt(now);
        state.setStatusSession(state.activeSessionId());
        state.setStatusAccount(state.activeAccountId());
        return state.statusSnapshot();
    }
    void pollDiagnosisEvents(Terminal terminal) {
        try {
            var d = TuiJson.Json.parse(api.getRaw("/api/diagnosis/events?after=" + state.diagnosisEventCursor(), 3));
            boolean printed = false;
            if (d.get("events") instanceof List<?> evs) {
                for (Object o : evs) {
                    if (!(o instanceof Map<?, ?> e)) continue;
                    String code = String.valueOf(e.get("code"));
                    String name = e.get("name") != null ? String.valueOf(e.get("name")) : "";
                    String stock = name.isBlank() ? code : name + "（" + code + "）";
                    boolean failed = "diagnosis.failed".equals(String.valueOf(e.get("type")));
                    if (failed) {
                        TuiTerminal.err(terminal, "✗ " + stock + " 诊断失败"
                            + (e.get("error") != null ? "：" + e.get("error") : ""));
                        printed = true;
                        continue;
                    }
                    String decision = e.get("decision") != null ? String.valueOf(e.get("decision")) : "—";
                    String conf = TuiJson.percent(e.get("confidence"));
                    terminal.writer().println(new AttributedStringBuilder()
                        .append("  ✓ " + stock + " 诊断完成（" + decision
                            + (conf != null ? " · " + conf : "") + "）— 输入 \"" + code + "诊断结果\" 查看",
                            TuiTheme.fg(TuiTheme.Role.SUCCESS)).toAnsi());
                    terminal.flush();
                    printed = true;
                }
            }
            if (printed) TuiTerminal.divider(terminal);
            if (d.get("cursor") instanceof Number n) state.setDiagnosisEventCursor(n.longValue());
        } catch (Exception ignored) {
            // 事件拉取失败不影响输入（下次再试）
        }
    }
}
