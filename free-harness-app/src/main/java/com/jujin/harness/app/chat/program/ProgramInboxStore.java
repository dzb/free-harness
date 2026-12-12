package com.jujin.harness.app.chat.program;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.AtomicWrite;
import com.jujin.harness.kernel.DataLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 会话级程序通知收件箱（{@code sessions/inbox/{sessionId}.json}）。
 *
 * <p>每会话最多 {@value #MAX_PER_SESSION} 条、保留 {@value #TTL_DAYS} 天；list 倒序。
 * 同一 (source,taskId) 合并，完全相同的重复通知保留已读，内容/状态变化重置未读。
 * 写入走 {@link AtomicWrite}；失败回滚缓存并返回错误。无持久化（测试/内存模式）时只驻内存。
 */
public final class ProgramInboxStore implements ProgramNoticeSink {

    private static final Logger LOG = LoggerFactory.getLogger(ProgramInboxStore.class);

    public static final int MAX_PER_SESSION = 50;
    public static final int TTL_DAYS = 7;
    public static final long TTL_MS = TTL_DAYS * 24L * 60 * 60_000L;

    /** 写入结果；error 为中文原因，null 表示成功。 */
    public record Outcome(ProgramNotice notice, String error) {
        public boolean ok() { return error == null; }
    }

    private final Path dir;
    private final Map<String, List<ProgramNotice>> cache = new ConcurrentHashMap<>();
    /** closeSession 与 emit 共用：避免 check-then-record 之间被 clear 插入。 */
    private final Object sessionGate = new Object();
    /** 已关闭（删除中/删除后）的会话：迟到的 emit 直接丢弃，避免复活文件。 */
    private final java.util.Set<String> closedSessions = ConcurrentHashMap.newKeySet();

    public ProgramInboxStore() {
        this.dir = null;
    }

    /** 测试/嵌入用：显式目录。 */
    ProgramInboxStore(Path dir) {
        this.dir = dir;
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public ProgramInboxStore(
        @com.jujin.freeway.ioc.annotation.Symbol("${chat.session.persist:true}") boolean persist) {
        this.dir = persist ? DataLayout.sessionsDir().resolve("inbox") : null;
    }

    /** 通知列表（倒序：createdAt desc, id desc）；unreadOnly 只返回未读。 */
    public synchronized List<ProgramNotice> list(String sessionId, boolean unreadOnly) {
        List<ProgramNotice> all = load(sessionId);
        if (all.isEmpty()) return List.of();
        long now = System.currentTimeMillis();
        var out = new ArrayList<ProgramNotice>();
        for (ProgramNotice n : all) {
            if (now - n.createdAt() > TTL_MS) continue;
            if (unreadOnly && !n.unread()) continue;
            out.add(n);
        }
        out.sort(Comparator.comparingLong(ProgramNotice::createdAt)
            .thenComparing(ProgramNotice::id).reversed());
        return List.copyOf(out);
    }

    /** 会话关闭（clearSession）：此后迟到的 emit 一律丢弃；文件由 clear 删除。 */
    public void closeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        synchronized (sessionGate) {
            closedSessions.add(sessionId);
        }
    }

    /** 会话重新建立（createSession）：恢复接收通知。 */
    public void openSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        synchronized (sessionGate) {
            closedSessions.remove(sessionId);
        }
    }

    /** ProgramNoticeSink：写失败只告警，绝不影响生产者；closed 会话直接丢弃。 */
    @Override
    public void emit(ProgramNotice notice) {
        if (notice == null) return;
        synchronized (sessionGate) {
            // 与 closeSession 串行：关闭后（以及 clear 前）到达的通知不得再写。
            if (closedSessions.contains(notice.sessionId())) return;
            try {
                var out = record(notice.sessionId(), notice);
                if (!out.ok()) {
                    LOG.warn("[program-inbox] {} 通知落盘失败: {}", notice.sessionId(),
                        out.error());
                }
            } catch (RuntimeException e) {
                LOG.warn("[program-inbox] {} 通知写入异常（忽略）: {}", notice.sessionId(),
                    e.getMessage());
            }
        }
    }

    public synchronized int unread(String sessionId) {
        return (int) list(sessionId, true).stream().filter(ProgramNotice::unread).count();
    }

    /** 记录/合并一条通知；成功返回合并后的那条。 */
    public synchronized Outcome record(String sessionId, ProgramNotice notice) {
        if (notice == null) return new Outcome(null, "通知不能为空");
        if (sessionId == null || !sessionId.matches("[A-Za-z0-9._-]{1,64}")) {
            return new Outcome(null, "非法 sessionId");
        }
        if (!sessionId.equals(notice.sessionId())) {
            return new Outcome(null, "通知 sessionId 与目标会话不一致");
        }
        List<ProgramNotice> all = new ArrayList<>(load(sessionId));
        pruneExpired(all);

        ProgramNotice merged = notice;
        int index = -1;
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).mergeKey().equals(notice.mergeKey())) {
                index = i;
                break;
            }
        }
        if (index >= 0) {
            ProgramNotice old = all.get(index);
            long readAt = old.sameContent(notice) ? old.readAt() : 0L;
            merged = new ProgramNotice(old.id(), sessionId, notice.source(), notice.taskId(),
                notice.status(), notice.title(), notice.summary(), old.createdAt(), readAt);
            all.set(index, merged);
        } else {
            all.add(merged);
        }
        all.sort(Comparator.comparingLong(ProgramNotice::createdAt)
            .thenComparing(ProgramNotice::id));
        while (all.size() > MAX_PER_SESSION) all.remove(0);

        String error = save(sessionId, all);
        if (error != null) return new Outcome(null, "落盘失败: " + error);
        cache.put(sessionId, all);
        return new Outcome(merged, null);
    }

    /** 标记单条已读；返回是否更新（已读/不存在 = false）。 */
    public synchronized boolean markRead(String sessionId, String noticeId) {
        if (noticeId == null || noticeId.isBlank()) return false;
        List<ProgramNotice> all = new ArrayList<>(load(sessionId));
        boolean changed = false;
        long now = System.currentTimeMillis();
        for (int i = 0; i < all.size(); i++) {
            ProgramNotice n = all.get(i);
            if (n.id().equals(noticeId) && n.unread()) {
                all.set(i, new ProgramNotice(n.id(), n.sessionId(), n.source(), n.taskId(),
                    n.status(), n.title(), n.summary(), n.createdAt(), now));
                changed = true;
            }
        }
        if (!changed) return false;
        String error = save(sessionId, all);
        if (error != null) {
            LOG.warn("inbox {} 标记已读落盘失败: {}", sessionId, error);
            return false;
        }
        cache.put(sessionId, all);
        return true;
    }

    /** 全部标记已读；返回更新条数。 */
    public synchronized int markAllRead(String sessionId) {
        List<ProgramNotice> all = new ArrayList<>(load(sessionId));
        long now = System.currentTimeMillis();
        int changed = 0;
        for (int i = 0; i < all.size(); i++) {
            ProgramNotice n = all.get(i);
            if (n.unread()) {
                all.set(i, new ProgramNotice(n.id(), n.sessionId(), n.source(), n.taskId(),
                    n.status(), n.title(), n.summary(), n.createdAt(), now));
                changed++;
            }
        }
        if (changed == 0) return 0;
        String error = save(sessionId, all);
        if (error != null) {
            LOG.warn("inbox {} 全部已读落盘失败: {}", sessionId, error);
            return 0;
        }
        cache.put(sessionId, all);
        return changed;
    }

    /** 清除会话收件箱；返回是否原本存在（兼容旧调用）。 */
    public synchronized boolean clear(String sessionId) {
        return clearCount(sessionId) > 0;
    }

    /** 清除会话收件箱并返回清除条数（HTTP DELETE 契约）。 */
    public synchronized int clearCount(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return 0;
        List<ProgramNotice> removed = cache.remove(sessionId);
        int count = removed == null ? 0 : removed.size();
        Path f = file(sessionId);
        if (f != null && Files.exists(f)) {
            try {
                var root = JsonUtils.parseObject(Files.readString(f, StandardCharsets.UTF_8));
                if (root.getArray("notices") != null) {
                    count = Math.max(count, root.getArray("notices").size());
                }
            } catch (Exception e) {
                LOG.warn("inbox {} 清理前读取失败（按删除成功处理）: {}", sessionId, e.getMessage());
            }
        }
        if (f != null) {
            try {
                Files.deleteIfExists(f);
            } catch (IOException e) {
                LOG.warn("inbox {} 删除失败: {}", sessionId, e.getMessage());
            }
        }
        return count;
    }

    // ── 内部 ──────────────────────────────────────────────

    private List<ProgramNotice> load(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return List.of();
        List<ProgramNotice> cached = cache.get(sessionId);
        if (cached != null) return cached;
        Path f = file(sessionId);
        if (f == null || !Files.exists(f)) {
            cache.put(sessionId, List.of());
            return List.of();
        }
        try {
            var root = JsonUtils.parseObject(Files.readString(f, StandardCharsets.UTF_8));
            var out = new ArrayList<ProgramNotice>();
            if (root.getArray("notices") != null) {
                for (Object o : root.getArray("notices").toList()) {
                    if (o instanceof JsonObject jo) {
                        ProgramNotice n = ProgramNotice.fromJson(jo);
                        if (n != null && sessionId.equals(n.sessionId())) out.add(n);
                    } else if (o instanceof Map<?, ?> m) {
                        ProgramNotice n = ProgramNotice.fromJson(mapToJson(m));
                        if (n != null && sessionId.equals(n.sessionId())) out.add(n);
                    }
                }
            }
            prune(out);
            cache.put(sessionId, out);
            return out;
        } catch (Exception e) {
            LOG.warn("inbox {} 读取失败（回落空）: {}", sessionId, e.getMessage());
            cache.put(sessionId, List.of());
            return List.of();
        }
    }

    private static JsonObject mapToJson(Map<?, ?> m) {
        try {
            return JsonUtils.parseObject(JsonUtils.toJson(m));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void prune(List<ProgramNotice> all) {
        pruneExpired(all);
        all.sort(Comparator.comparingLong(ProgramNotice::createdAt)
            .thenComparing(ProgramNotice::id));
        while (all.size() > MAX_PER_SESSION) all.remove(0);
    }

    private void pruneExpired(List<ProgramNotice> all) {
        long now = System.currentTimeMillis();
        all.removeIf(n -> now - n.createdAt() > TTL_MS);
    }

    private String save(String sessionId, List<ProgramNotice> notices) {
        if (dir == null) return null;
        Path f = file(sessionId);
        if (f == null) return "非法 sessionId";
        try {
            var m = new LinkedHashMap<String, Object>();
            var items = new ArrayList<Object>();
            for (ProgramNotice n : notices) items.add(n.toMap());
            m.put("sessionId", sessionId);
            m.put("notices", items);
            AtomicWrite.write(f, JsonUtils.toJson(m));
            return null;
        } catch (IOException e) {
            LOG.warn("inbox {} 落盘失败: {}", sessionId, e.getMessage());
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
    }

    private Path file(String sessionId) {
        if (dir == null || sessionId == null || !sessionId.matches("[A-Za-z0-9._-]{1,64}")) {
            return null;
        }
        return dir.resolve(sessionId + ".json");
    }
}
