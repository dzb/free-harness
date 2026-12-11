package com.jujin.harness.app.tui;

/**
 * TUI 底部状态行 — 把「连接 / 账号 / 会话 / 待审批 / 排队」压成一行。
 *
 * <p>与 jujin-local 的 {@code TuiCommands.printStatus} 吸收点一致：状态栏只在命令后
 * 打印一次，不占正文、不做固定底栏；原生 scrollback 保持完整。纯函数便于测试。
 */
final class TuiStatusLine {

    /**
     * @param online        /api/chat/status 是否可达
     * @param account       local 或具体账户 id
     * @param sessionId     当前会话（空 = 尚未建立）
     * @param busy          当前有运行中的 chat
     * @param pendingHitl   未决审批卡数
     * @param queuedChat    0/1：是否有排队消息
     * @param queuedSteers  运行中插话邮箱条数
     * @param queueState    queued/running/其他
     * @param unreadNotices 未读程序通知数（0 不显示）
     */
    record Snapshot(boolean online, String account, String sessionId, boolean busy,
                    int pendingHitl, int queuedChat, int queuedSteers, String queueState,
                    int unreadNotices) {}

    private TuiStatusLine() {}

    static String render(Snapshot s) {
        if (s == null || !s.online()) return "○ 离线 · /help";
        var sb = new StringBuilder("● ");
        String account = s.account() == null || s.account().isBlank()
            ? "local" : s.account().strip();
        sb.append(account);
        sb.append(" · 会话 ").append(shortSession(s.sessionId()));
        if (s.busy()) sb.append(" · 运行中");
        sb.append(" · 待审批 ").append(Math.max(0, s.pendingHitl()));
        sb.append(" · 排队 ").append(Math.max(0, s.queuedChat()));
        if ("running".equals(s.queueState())) sb.append("（执行中）");
        if (s.queuedSteers() > 0) sb.append(" · 插话 ").append(s.queuedSteers());
        if (s.unreadNotices() > 0) sb.append(" · 通知 ").append(s.unreadNotices());
        sb.append(" · /help");
        return sb.toString();
    }

    private static String shortSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return "未建立";
        String id = sessionId.strip();
        return id.length() <= 18 ? id : id.substring(0, 18) + "…";
    }
}
