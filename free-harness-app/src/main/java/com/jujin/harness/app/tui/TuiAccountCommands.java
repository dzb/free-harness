package com.jujin.harness.app.tui;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jline.reader.LineReader;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedStringBuilder;

import com.jujin.harness.app.chat.ChatAgent;

/** 命令组：ACCOUNT（B5d 分区路由）。 */
final class TuiAccountCommands implements TuiCommandGroup {

    private final TuiApiClient api;
    private final TuiSessionState state;
    private final TuiChatView chatView;
    private final TuiApprovalView approvals;

    /** /account 切换后恢复该账户的会话（与聊天组共用）。 */
    private TuiChatCommands chat;

    void setChat(TuiChatCommands chat) {
        this.chat = chat;
    }

    TuiAccountCommands(TuiApiClient api, TuiSessionState state, TuiChatView chatView,
            TuiApprovalView approvals) {
        this.api = api;
        this.state = state;
        this.chatView = chatView;
        this.approvals = approvals;
    }

    @Override public Set<String> commands() {
        return Set.of("/account", "/accounts", "/approvals", "/mode");
    }

    @Override public void handle(String[] parts, Terminal terminal) throws Exception {
        switch (parts[0]) {
            case "/accounts" -> accountsCommand(terminal);
            case "/approvals" -> approvalsCommand(terminal);
            case "/mode" -> approvalModeCommand(parts, terminal);
            case "/account" -> {
                if (parts.length < 2) { accountsCommand(terminal); break; }
                switchAccount(parts[1], terminal);
            }
            default -> { }
        }
    }

    private void accountsCommand(Terminal terminal) throws Exception {
        var data = TuiJson.Json.parse(api.getRaw("/api/accounts"));
        @SuppressWarnings("unchecked")
        var list = (List<Map<String, Object>>) data.get("accounts");
        TuiTerminal.header(terminal, "账号（当前 " + state.activeAccountId() + "）");
        if (list == null || list.isEmpty()) {
            TuiTerminal.dim(terminal, "  暂无账号");
            return;
        }
        for (var a : list) {
            String id = TuiJson.str(a, "id");
            var b = new AttributedStringBuilder();
            b.append(id.equals(state.activeAccountId()) ? "  * " : "    ", TuiTheme.fg(TuiTheme.Role.PRIMARY));
            b.append(TuiJson.str(a, "id"), TuiTheme.fg(TuiTheme.Role.INFO));
            b.append("  ").append(TuiJson.str(a, "name"), TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append("  风格=").append(TuiJson.str(a, "investStyle"));
            b.append("  现金=").append(TuiJson.str(a, "cash"));
            b.append("  初始=").append(TuiJson.str(a, "initialCash"));
            terminal.writer().println(b.toAnsi());
        }
        TuiTerminal.dim(terminal, "  切换：/account <id>");
    }
    private void approvalsCommand(Terminal terminal) throws Exception {
        if (state.activeSessionId() == null || state.activeSessionId().isEmpty()) {
            TuiTerminal.dim(terminal, "  当前没有活动会话");
            return;
        }
        var data = TuiJson.Json.parse(api.getRaw("/api/chat/hitl/pending?sessionId="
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
                String tool = TuiJson.str(c, "toolName");
                card.put("callId", TuiJson.str(c, "toolCallId"));
                card.put("toolCallId", TuiJson.str(c, "toolCallId"));
                card.put("toolName", tool);
                card.put("title", ChatAgent.approvalTitle(tool));
                card.put("summary", ChatAgent.approvalSummary(TuiJson.str(c, "toolArgsJson")));
                card.put("argsJson", TuiJson.str(c, "toolArgsJson"));
                card.put("reason", TuiJson.str(c, "reason"));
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
        approvals.renderApproval(Map.of("type", "APPROVAL_REQUEST", "sessionId", state.activeSessionId(),
            "cards", cards), terminal);
    }
    private void approvalModeCommand(String[] parts, Terminal terminal) throws Exception {
        if (state.activeSessionId() == null || state.activeSessionId().isEmpty()) {
            TuiTerminal.dim(terminal, "  当前没有活动会话");
            return;
        }
        if (parts.length < 2) {
            var data = TuiJson.Json.parse(api.getRaw("/api/chat/approval/mode?sessionId="
                + java.net.URLEncoder.encode(state.activeSessionId(), StandardCharsets.UTF_8)
                + "&userId=" + java.net.URLEncoder.encode(ChatAgent.DEFAULT_USER_ID, StandardCharsets.UTF_8)
                + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)));
            TuiTerminal.header(terminal, "会话审批");
            TuiTerminal.metric(terminal, "模式", TuiJson.str(data, "mode"));
            TuiTerminal.metric(terminal, "已记住的批准", TuiJson.str(data, "remembered"));
            TuiTerminal.dim(terminal, "  切换：/mode ask|auto|readonly");
            TuiTerminal.dim(terminal, "  ask=写操作询问 · auto=自动放行可逆写 · readonly=拒绝一切写");
            return;
        }
        var data = api.postJson("/api/chat/approval/mode",
            Map.of("sessionId", state.activeSessionId(), "mode", parts[1],
                "userId", ChatAgent.DEFAULT_USER_ID, "accountId", state.activeAccountId()));
        TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 会话审批模式: " + TuiJson.str(data, "mode")
            + "（已记住 " + TuiJson.str(data, "remembered") + " 条）" + TuiMain.R);
    }
    private void switchAccount(String id, Terminal terminal) throws Exception {
        try {
            TuiJson.Json.parse(api.getRaw("/api/accounts/"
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
        TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 当前账号: " + id + TuiMain.R);
        if (changed) chat.restoreSession(terminal);
    }
}
