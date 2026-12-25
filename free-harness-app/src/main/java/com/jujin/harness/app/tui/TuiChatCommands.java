package com.jujin.harness.app.tui;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jline.terminal.Terminal;
import org.jline.utils.AttributedStringBuilder;

import com.jujin.harness.app.chat.ChatAgent;

/** 命令组：CHAT（B5d 分区路由）。 */
final class TuiChatCommands implements TuiCommandGroup {

    private final TuiApiClient api;
    private final TuiSessionState state;
    private final TuiChatView chatView;
    private final TuiApprovalView approvals;

    TuiChatCommands(TuiApiClient api, TuiSessionState state, TuiChatView chatView,
            TuiApprovalView approvals) {
        this.api = api;
        this.state = state;
        this.chatView = chatView;
        this.approvals = approvals;
    }

    @Override public Set<String> commands() {
        return Set.of("/attach", "/new", "/sessions", "/stop", "/switch");
    }

    @Override public void handle(String[] parts, Terminal terminal) throws Exception {
        switch (parts[0]) {
            case "/new" -> {
                var resp = api.postJson("/api/chat/session/new?userId=" + ChatAgent.DEFAULT_USER_ID
                    + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8), Map.of());
                state.setActiveSessionId(TuiJson.str(resp, "sessionId"));
                TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 新会话 " + state.activeSessionId() + TuiMain.R);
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
                TuiTerminal.println(terminal, (stopped ? TuiMain.GREEN + "  ✓ 已请求停止当前运行" : TuiMain.DIM + "  · 当前没有运行中的对话")
                    + TuiMain.R + TuiMain.DIM + "  pendingHitl=" + TuiJson.str(st, "pendingHitl") + TuiMain.R);
            }
            case "/switch" -> {
                if (parts.length < 2) { TuiTerminal.hint(terminal, "/switch <序号|会话id前缀> — 先 /sessions 查看"); break; }
                switchSession(parts[1], terminal);
            }
            case "/attach" -> {
                if (parts.length < 2) { TuiTerminal.hint(terminal, "/attach <文件路径>（报告/截图 ≤4.5MB）"); break; }
                attachFile(parts[1], terminal);
            }
            default -> { }
        }
    }

    private void listSessions(Terminal terminal) throws Exception {
        var data = TuiJson.Json.parse(api.getRaw("/api/chat/history?userId=" + ChatAgent.DEFAULT_USER_ID
            + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)));
        @SuppressWarnings("unchecked")
        var sessions = (List<Map<String, Object>>) data.get("sessions");
        if (sessions == null || sessions.isEmpty()) { TuiTerminal.dim(terminal, "  （无会话——直接输入文字开始）"); return; }
        TuiTerminal.header(terminal, "会话 (" + sessions.size() + ")");
        int i = 1;
        for (var ssn : sessions) {
            String sid = TuiJson.str(ssn, "sessionId");
            boolean current = sid.equals(TuiJson.str(data, "current"));
            var b = new AttributedStringBuilder();
            b.append("  ").append(String.valueOf(i), TuiTheme.fg(TuiTheme.Role.SUBTLE));
            b.append(current ? " ● " : "   ", TuiTheme.fg(TuiTheme.Role.SUCCESS));
            b.append(TuiJson.str(ssn, "preview").isEmpty() ? "（新会话）" : TuiJson.str(ssn, "preview"),
                TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append(TuiMain.DIM + "  " + TuiJson.str(ssn, "messageCount") + "条 · " + sid.substring(0, Math.min(13, sid.length())) + TuiMain.R);
            terminal.writer().println(b.toAnsi());
            i++;
        }
        TuiTerminal.dim(terminal, "  /switch <序号> 切换 · /new 新建");
    }
    private void switchSession(String ref, Terminal terminal) throws Exception {
        var data = TuiJson.Json.parse(api.getRaw("/api/chat/history?userId=" + ChatAgent.DEFAULT_USER_ID
            + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)));
        @SuppressWarnings("unchecked")
        var sessions = (List<Map<String, Object>>) data.get("sessions");
        String target = null;
        if (sessions != null) {
            if (ref.matches("\\d+")) {
                int idx = Integer.parseInt(ref);
                if (idx >= 1 && idx <= sessions.size()) target = TuiJson.str(sessions.get(idx - 1), "sessionId");
            } else {
                for (var ssn : sessions)
                    if (TuiJson.str(ssn, "sessionId").startsWith(ref)) { target = TuiJson.str(ssn, "sessionId"); break; }
            }
        }
        if (target == null) { TuiTerminal.err(terminal, "会话不存在: " + ref); return; }
        var resp = api.postJson("/api/chat/session/switch?userId=" + ChatAgent.DEFAULT_USER_ID
            + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)
            + "&sessionId=" + java.net.URLEncoder.encode(target), Map.of());
        state.setActiveSessionId(TuiJson.str(resp, "sessionId"));
        @SuppressWarnings("unchecked")
        var messages = (List<Map<String, Object>>) resp.get("messages");
        TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 已切换 " + state.activeSessionId() + "（"
            + (messages != null ? messages.size() : 0) + " 条历史）" + TuiMain.R);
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
        state.pendingAttachments().add(Map.of("id", TuiJson.str(resp, "attachmentId"), "name", TuiJson.str(resp, "name")));
        var b = new AttributedStringBuilder();
        b.append("  📎 ", TuiTheme.fg(TuiTheme.Role.WARNING));
        b.append(TuiJson.str(resp, "name"), TuiTheme.fg(TuiTheme.Role.TEXT));
        b.append(TuiMain.DIM + "（" + TuiJson.str(resp, "kind") + "，待发 " + state.pendingAttachments().size() + " 个）" + TuiMain.R);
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
    void restoreSession(Terminal terminal) {
        try {
            var data = TuiJson.Json.parse(api.getRaw("/api/chat/history?userId=" + ChatAgent.DEFAULT_USER_ID
                + "&accountId=" + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)));
            String current = TuiJson.str(data, "current");
            state.setActiveSessionId(current);
            if (!current.isEmpty()) {
                TuiTerminal.dim(terminal, "  会话 " + current.substring(0, Math.min(13, current.length()))
                    + " · /sessions 查看 · /new 新建");
            }
        } catch (Exception ignored) { }
    }

    void chat(String message, Terminal terminal) throws Exception {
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
            // 与进入本轮前的 divider 对称：输出结束后也封闭边界，下一条 prompt 不会贴着答案。
            TuiTerminal.divider(terminal);
        }
    }
}
