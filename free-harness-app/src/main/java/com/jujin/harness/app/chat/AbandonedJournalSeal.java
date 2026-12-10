package com.jujin.harness.app.chat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 本进程内已 abandon 的 journal 登记。
 *
 * <p>最终回答未落盘时 journal 保留无 end，等下次进程恢复；但若同一进程后续某次
 * 会话落盘成功（失败回答已随整份快照写入），或用户截断/重发丢弃了那段回答，就应
 * 删除遗留 journal，避免重启后重复恢复或复活已删除内容。
 */
final class AbandonedJournalSeal {

    private static final Logger LOG = LoggerFactory.getLogger(AbandonedJournalSeal.class);

    private final Map<String, Set<String>> runs = new ConcurrentHashMap<>();
    private final Map<String, Path> files = new ConcurrentHashMap<>();

    void register(String sessionId, String runId, Path file) {
        runs.computeIfAbsent(sessionId, k -> ConcurrentHashMap.newKeySet()).add(runId);
        files.put(runId, file);
    }

    boolean skipped(String sessionId, String runId) {
        var ids = runs.get(sessionId);
        return ids != null && ids.contains(runId);
    }

    /** 会话快照已能代表当前状态（或用户已丢弃那段回答）：删除遗留 journal。 */
    void seal(String sessionId) {
        var ids = runs.get(sessionId);
        if (ids == null) return;
        for (var it = ids.iterator(); it.hasNext(); ) {
            String runId = it.next();
            Path file = files.get(runId);
            if (file == null) {
                it.remove();
                continue;
            }
            try {
                Files.deleteIfExists(file);
                files.remove(runId);
                it.remove();
            } catch (IOException e) {
                LOG.warn("删除已封存 journal 失败 {}: {}", file, e.getMessage());
            }
        }
        if (ids.isEmpty()) runs.remove(sessionId);
    }

    /** 会话已删除：只丢登记，journal 目录由 ChatRunJournal.clear 处理。 */
    void drop(String sessionId) {
        var ids = runs.remove(sessionId);
        if (ids != null) ids.forEach(files::remove);
    }
}
