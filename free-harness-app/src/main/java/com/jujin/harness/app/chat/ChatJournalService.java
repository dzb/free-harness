package com.jujin.harness.app.chat;

import java.nio.file.Path;

/**
 * 运行旁路 journal 的生命周期（B3b）：开启/包裹 listener/收尾/恢复/封存/清理。
 *
 * <p>从 {@link ChatAgent} 抽出的 journal 侧状态；不改变 {@link ChatRunJournal}
 * 的文件格式与恢复语义。{@code sessionsDir == null} 时全部安全 no-op（测试/无盘）。
 */
public final class ChatJournalService {

    private final Path sessionsDir;
    private final AbandonedJournalSeal abandoned = new AbandonedJournalSeal();

    public ChatJournalService(Path sessionsDir) {
        this.sessionsDir = sessionsDir;
    }

    /** 开启一轮旁路日志；目录不可写/参数非法返回 null（对话继续）。 */
    public ChatRunJournal start(String sessionId, String userId, String message) {
        return ChatRunJournal.start(sessionsDir, sessionId, userId, message);
    }

    /** 用 journal 包裹 listener（null journal 原样返回 listener）。 */
    public ChatAgent.ChatListener wrap(ChatRunJournal journal, ChatAgent.ChatListener listener) {
        if (journal == null) return listener;
        return journal.wrap(listener);
    }

    /**
     * 收尾：最终消息已落盘则正常结束；未落盘则登记 abandon（保留无 end 的 journal，
     * 等下次进程恢复），并写 abandon 标记。
     */
    public void finish(ChatRunJournal journal, String sessionId, boolean persisted) {
        finish(journal, sessionId, persisted, false);
    }

    public void finish(ChatRunJournal journal, String sessionId, boolean persisted,
                       boolean suspended) {
        if (journal == null || sessionId == null || sessionId.isBlank()) return;
        if (suspended) {
            // D10：HITL 挂起 run 明确记 end:suspended；审批态由 hitl-pending 恢复。
            journal.finish("suspended");
            return;
        }
        if (persisted) {
            journal.finish("closed");
            return;
        }
        abandoned.register(sessionId, journal.runId(), journal.file());
        journal.abandon("final message not persisted");
    }

    /** 恢复未收尾运行；已被 abandon 的 run 不再恢复（由 sink 过滤）。 */
    public void recover(String sessionId, ChatRunJournal.RecoverySink sink) {
        if (sessionsDir == null || sessionId == null || sessionId.isBlank() || sink == null) return;
        ChatRunJournal.recover(sessionsDir, sessionId,
            r -> !abandoned.skipped(sessionId, r.runId()) && sink.persist(r));
    }

    /** 会话快照已代表当前状态（或用户丢弃了那段回答）：删除遗留 journal。 */
    public void seal(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        abandoned.seal(sessionId);
    }

    /** 会话已删除：只丢 abandon 登记（journal 目录由 {@link #clear} 处理）。 */
    public void drop(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        abandoned.drop(sessionId);
    }

    /** 清空/删除会话：删除全部运行日志并丢登记。 */
    public void clear(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        ChatRunJournal.clear(sessionsDir, sessionId);
        abandoned.drop(sessionId);
    }

    /** 本进程内该 run 是否已 abandon（恢复时跳过）。 */
    public boolean skipped(String sessionId, String runId) {
        if (sessionId == null || sessionId.isBlank() || runId == null || runId.isBlank()) {
            return false;
        }
        return abandoned.skipped(sessionId, runId);
    }

    /** 测试用：本进程 abandon 登记（seal/skipped 直连）。 */
    AbandonedJournalSeal abandoned() {
        return abandoned;
    }
}
