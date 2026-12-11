package com.jujin.harness.app.tui;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jline.terminal.Terminal;

import com.jujin.harness.app.chat.ChatAgent;

/** /notices — 程序通知列表 / 已读 / 清除（TUI 面，不自动已读）。 */
final class TuiProgramCommands implements TuiCommandGroup {

    private final TuiApiClient api;
    private final TuiSessionState state;

    TuiProgramCommands(TuiApiClient api, TuiSessionState state) {
        this.api = api;
        this.state = state;
    }

    @Override public Set<String> commands() { return Set.of("/notices"); }

    @Override public void handle(String[] parts, Terminal terminal) throws Exception {
        String sub = parts.length > 1 ? parts[1] : "";
        switch (sub) {
            case "read" -> markRead(parts.length > 2 ? parts[2] : "", terminal);
            case "clear" -> clear(terminal);
            default -> list(terminal);
        }
    }

    private String sessionPath() {
        return "/api/program/notices?sessionId="
            + URLEncoder.encode(state.activeSessionId(), StandardCharsets.UTF_8)
            + "&userId=" + ChatAgent.DEFAULT_USER_ID
            + "&accountId=" + URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8);
    }

    private void list(Terminal terminal) {
        if (state.activeSessionId() == null || state.activeSessionId().isBlank()) {
            TuiTerminal.hint(terminal, "尚未建立会话");
            return;
        }
        try {
            var root = TuiJson.Json.parse(api.getRaw(sessionPath() + "&unreadOnly=false", 5));
            int unread = TuiJson.intOf(root.get("unread"));
            if (!(root.get("notices") instanceof List<?> notices) || notices.isEmpty()) {
                TuiTerminal.println(terminal, TuiMain.DIM + "  没有程序通知" + TuiMain.R);
                return;
            }
            TuiTerminal.println(terminal, "  " + TuiMain.CYAN + "📥 程序通知"
                + TuiMain.R + TuiMain.DIM + " · 未读 " + unread + " / 共 "
                + notices.size() + TuiMain.R);
            for (Object o : notices) {
                if (!(o instanceof Map<?, ?> n)) continue;
                String status = String.valueOf(n.get("status"));
                String icon;
                String color;
                switch (status) {
                    case "success" -> { icon = "✓"; color = TuiMain.GREEN; }
                    case "failed" -> { icon = "✗"; color = TuiMain.RED; }
                    case "cancelled" -> { icon = "⏹"; color = TuiMain.DIM; }
                    case "waiting" -> { icon = "⏳"; color = TuiMain.YELLOW; }
                    case "blocked" -> { icon = "⛔"; color = TuiMain.RED; }
                    default -> { icon = "·"; color = TuiMain.DIM; }
                }
                boolean read = n.get("readAt") instanceof Number r && r.longValue() > 0;
                String title = String.valueOf(n.get("title"));
                String summary = String.valueOf(n.get("summary"));
                String firstLine = summary.lines().findFirst().orElse("").strip();
                if (firstLine.length() > 120) firstLine = firstLine.substring(0, 120) + "…";
                long createdAt = n.get("createdAt") instanceof Number c ? c.longValue() : 0L;
                TuiTerminal.println(terminal, "  " + color + icon + " " + TuiMain.R
                    + (read ? TuiMain.DIM : "") + title + TuiMain.R
                    + TuiMain.DIM + " · " + relative(createdAt) + " · #" + n.get("id")
                    + TuiMain.R);
                if (!firstLine.isEmpty()) {
                    TuiTerminal.println(terminal, TuiMain.DIM + "    " + firstLine + TuiMain.R);
                }
            }
        } catch (Exception e) {
            TuiTerminal.err(terminal, e.getMessage() == null ? "读取通知失败" : e.getMessage());
        }
    }

    private void markRead(String noticeId, Terminal terminal) {
        if (state.activeSessionId() == null || state.activeSessionId().isBlank()) {
            TuiTerminal.hint(terminal, "尚未建立会话");
            return;
        }
        try {
            var body = new java.util.LinkedHashMap<String, Object>();
            body.put("sessionId", state.activeSessionId());
            body.put("userId", ChatAgent.DEFAULT_USER_ID);
            body.put("accountId", state.activeAccountId());
            if (noticeId != null && !noticeId.isBlank()) body.put("noticeId", noticeId);
            var resp = api.postJson("/api/program/notices/read", body);
            TuiTerminal.println(terminal, "  " + TuiMain.GREEN + "✓ 已读 "
                + TuiJson.intOf(resp.get("updated")) + " 条" + TuiMain.R);
        } catch (Exception e) {
            TuiTerminal.err(terminal, e.getMessage() == null ? "标记已读失败" : e.getMessage());
        }
    }

    private void clear(Terminal terminal) {
        if (state.activeSessionId() == null || state.activeSessionId().isBlank()) {
            TuiTerminal.hint(terminal, "尚未建立会话");
            return;
        }
        try {
            var resp = TuiJson.Json.parse(api.deleteRaw(sessionPath(), 5));
            TuiTerminal.println(terminal, "  " + TuiMain.GREEN + "✓ 已清除（cleared="
                + resp.get("cleared") + "）" + TuiMain.R);
        } catch (Exception e) {
            TuiTerminal.err(terminal, e.getMessage() == null ? "清除通知失败" : e.getMessage());
        }
    }

    static String relative(long createdAt) {
        if (createdAt <= 0) return "未知时间";
        long delta = Math.max(0, System.currentTimeMillis() - createdAt);
        long minutes = delta / 60_000;
        if (minutes < 1) return "刚刚";
        if (minutes < 60) return minutes + " 分钟前";
        long hours = minutes / 60;
        if (hours < 24) return hours + " 小时前";
        return (hours / 24) + " 天前";
    }
}
