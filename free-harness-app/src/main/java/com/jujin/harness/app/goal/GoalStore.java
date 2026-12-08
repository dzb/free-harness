package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.AtomicWrite;
import com.jujin.harness.kernel.DataLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 会话目标存储（单会话单槽，sessions/goals/{sessionId}.json）。
 *
 * <p>目标与对话历史同根（用户级数据目录），随会话删除；没有独立数据库。
 * 写入走 {@link AtomicWrite}，读侧惰性加载；无持久化配置（测试）时只驻内存。
 */
public final class GoalStore {

    private static final Logger LOG = LoggerFactory.getLogger(GoalStore.class);

    /** 目标创建/更新结果；error 为中文原因，null 表示成功。 */
    public record Outcome(Goal goal, String error) {
        public boolean ok() { return error == null; }
    }

    /**
     * 更新补丁；null = 不修改该字段，空串 = 清空该字段。
     *
     * @param status 目标状态，null = 不变
     */
    public record Patch(GoalStatus status, String progress, String nextStep,
                        String lastResult, String reason) {
        public boolean empty() {
            return status == null && progress == null && nextStep == null
                && lastResult == null && reason == null;
        }
    }

    private final Path dir;
    private final Map<String, Goal> cache = new ConcurrentHashMap<>();

    public GoalStore() {
        this.dir = null;
    }

    /** 测试/嵌入用：显式目录（仍走同一落盘格式）。 */
    GoalStore(Path dir) {
        this.dir = dir;
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public GoalStore(@com.jujin.freeway.ioc.annotation.Symbol("${chat.session.persist:true}")
                     boolean persist) {
        this.dir = persist ? DataLayout.sessionsDir().resolve("goals") : null;
    }

    /** 当前会话目标；没有返回 null。 */
    public Goal get(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        Goal cached = cache.get(sessionId);
        if (cached != null) return cached;
        if (dir == null) return null;
        Path f = file(sessionId);
        if (f == null || !Files.exists(f)) return null;
        try {
            var root = JsonUtils.parseObject(
                Files.readString(f, StandardCharsets.UTF_8));
            Goal goal = Goal.from(root, sessionId);
            if (goal != null) cache.put(sessionId, goal);
            return goal;
        } catch (Exception e) {
            LOG.warn("目标 {} 读取失败（忽略）: {}", sessionId, e.getMessage());
            return null;
        }
    }

    /** 建档；已有目标（含终态）返回错误，需先清除。 */
    public synchronized Outcome create(String sessionId, String objective, String successCriteria) {
        if (sessionId == null || sessionId.isBlank()) {
            return new Outcome(null, "缺少 sessionId");
        }
        if (objective == null || objective.isBlank()) {
            return new Outcome(null, "目标不能为空");
        }
        if (objective.strip().length() > 2000) {
            return new Outcome(null, "目标不能超过 2000 字符");
        }
        if (get(sessionId) != null) {
            return new Outcome(null, "当前会话已存在目标；请先清除再创建");
        }
        long now = System.currentTimeMillis();
        var goal = new Goal("g-" + UUID.randomUUID().toString().replace("-", ""),
            sessionId, objective, successCriteria, GoalStatus.PURSUING,
            "", "", "", "", now, now, 1L);
        save(goal);
        cache.put(sessionId, goal);
        return new Outcome(goal, null);
    }

    /** 更新目标字段/状态；状态转移非法、终态修改或没有可改字段时返回错误。 */
    public synchronized Outcome update(String sessionId, Patch patch) {
        if (patch == null || patch.empty()) {
            return new Outcome(null, "没有要更新的字段");
        }
        Goal current = get(sessionId);
        if (current == null) {
            return new Outcome(null, "当前会话没有目标；请先创建目标");
        }
        if (current.terminal()) {
            return new Outcome(null, "目标已结束（" + current.status().wire()
                + "），只能清除后重建");
        }
        GoalStatus next = patch.status() != null ? patch.status() : current.status();
        if (!current.status().canTransitionTo(next)) {
            return new Outcome(null, "目标状态不能从 " + current.status().wire()
                + " 变更为 " + next.wire());
        }
        String progress = pick(patch.progress(), current.progress());
        String nextStep = pick(patch.nextStep(), current.nextStep());
        String lastResult = pick(patch.lastResult(), current.lastResult());
        String reason = pick(patch.reason(), current.statusReason());
        if (next != current.status() && patch.reason() == null) {
            reason = next == GoalStatus.ACHIEVED
                ? (lastResult.isBlank() ? "模型声明目标达成" : lastResult)
                : next == GoalStatus.BLOCKED ? "目标受阻" : "";
        }
        var updated = new Goal(current.id(), current.sessionId(), current.objective(),
            current.successCriteria(), next, progress, nextStep, lastResult, reason,
            current.createdAt(), System.currentTimeMillis(), current.version() + 1);
        save(updated);
        cache.put(sessionId, updated);
        return new Outcome(updated, null);
    }

    /** 清除目标（任意状态）；返回是否原本存在。 */
    public synchronized boolean clear(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        Goal removed = cache.remove(sessionId);
        Path f = file(sessionId);
        boolean existed = removed != null || (f != null && Files.exists(f));
        if (f != null) {
            try {
                Files.deleteIfExists(f);
            } catch (IOException e) {
                LOG.warn("目标 {} 删除失败: {}", sessionId, e.getMessage());
            }
        }
        return existed;
    }

    private static String pick(String incoming, String current) {
        return incoming == null ? current : incoming.strip();
    }

    private void save(Goal goal) {
        if (dir == null) return;
        Path f = file(goal.sessionId());
        if (f == null) return;
        try {
            AtomicWrite.write(f, goal.toJson());
        } catch (IOException e) {
            LOG.warn("目标 {} 落盘失败: {}", goal.sessionId(), e.getMessage());
        }
    }

    private Path file(String sessionId) {
        if (dir == null || sessionId == null || !sessionId.matches("[A-Za-z0-9._-]{1,64}")) {
            return null;
        }
        return dir.resolve(sessionId + ".json");
    }
}
