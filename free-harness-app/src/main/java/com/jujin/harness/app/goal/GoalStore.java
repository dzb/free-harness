package com.jujin.harness.app.goal;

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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 会话目标存储（单会话单槽，sessions/goals/{sessionId}.json）。
 *
 * <p>目标与对话历史同根（用户级数据目录），随会话删除；没有独立数据库。
 * 写入走 {@link AtomicWrite}，读侧惰性加载；无持久化配置（测试）时只驻内存。
 *
 * <p>v2：同一 JSON 可选带 {@code auto} 策略（{@link GoalAutoState}）。goal 与 auto
 * 一起原子写；auto 写入失败会回滚缓存并返回错误，绝不假成功。
 */
public final class GoalStore {

    private static final Logger LOG = LoggerFactory.getLogger(GoalStore.class);

    /** 目标创建/更新结果；error 为中文原因，null 表示成功。 */
    public record Outcome(Goal goal, String error) {
        public boolean ok() { return error == null; }
    }

    /** auto 策略写入结果；失败时 auto=null。 */
    public record AutoOutcome(GoalAutoState auto, String error) {
        public boolean ok() { return error == null; }
    }

    /** validation 配置写入结果；失败时 validation=null。 */
    public record ValidationOutcome(GoalValidation validation, String error) {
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
    private final Map<String, GoalAutoState> autoCache = new ConcurrentHashMap<>();
    private final Map<String, GoalValidation> validationCache = new ConcurrentHashMap<>();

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
            if (goal != null) {
                cache.put(sessionId, goal);
                var auto = GoalAutoState.fromJson(root.getObject("auto"));
                if (auto != null) autoCache.put(sessionId, auto);
                validationCache.put(sessionId,
                    GoalValidation.fromJson(root.getObject("validation")));
            }
            return goal;
        } catch (Exception e) {
            LOG.warn("目标 {} 读取失败（忽略）: {}", sessionId, e.getMessage());
            return null;
        }
    }

    /** 当前目标的自动策略；没有 auto 或目标不存在时返回默认（disabled）。 */
    public synchronized GoalAutoState getAuto(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return GoalAutoState.disabled();
        get(sessionId);   // 惰性加载 goal 与 auto
        return autoCache.getOrDefault(sessionId, GoalAutoState.disabled());
    }

    /** 写入 auto（要求目标已存在）；落盘失败回滚并返回错误。 */
    public synchronized AutoOutcome setAuto(String sessionId, GoalAutoState auto) {
        if (auto == null) return new AutoOutcome(null, "auto 状态不能为空");
        Goal goal = get(sessionId);
        if (goal == null) return new AutoOutcome(null, "当前会话没有目标；请先创建目标");
        GoalAutoState previous = autoCache.put(sessionId, auto);
        String error = write(goal, auto, validationCache.get(sessionId));
        if (error != null) {
            if (previous != null) autoCache.put(sessionId, previous);
            else autoCache.remove(sessionId);
            return new AutoOutcome(null, "落盘失败: " + error);
        }
        return new AutoOutcome(auto, null);
    }

    /** 原子读改写 auto（读、算、写在 store 锁内完成）；失败不改缓存。 */
    public synchronized AutoOutcome updateAuto(String sessionId,
                                               UnaryOperator<GoalAutoState> mutator) {
        if (mutator == null) return new AutoOutcome(null, "缺少变更函数");
        Goal goal = get(sessionId);
        if (goal == null) return new AutoOutcome(null, "当前会话没有目标");
        GoalAutoState current = autoCache.getOrDefault(sessionId, GoalAutoState.disabled());
        GoalAutoState next;
        try {
            next = mutator.apply(current);
        } catch (RuntimeException e) {
            return new AutoOutcome(null, "auto 变更失败: " + (e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()));
        }
        if (next == null) return new AutoOutcome(null, "auto 变更返回空");
        return setAuto(sessionId, next);
    }

    /** 当前目标的验证器配置；没有/坏数据回落 disabled。 */
    public synchronized GoalValidation getValidation(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return GoalValidation.disabled();
        get(sessionId);   // 惰性加载 goal + auto + validation
        return validationCache.getOrDefault(sessionId, GoalValidation.disabled());
    }

    /** 写入验证器配置（要求目标已存在）；落盘失败回滚并返回错误。 */
    public synchronized ValidationOutcome setValidation(String sessionId,
                                                       GoalValidation validation) {
        if (validation == null) return new ValidationOutcome(null, "validation 不能为空");
        Goal goal = get(sessionId);
        if (goal == null) return new ValidationOutcome(null, "当前会话没有目标；请先创建目标");
        GoalValidation previous = validationCache.put(sessionId, validation);
        String error = write(goal, autoCache.get(sessionId), validation);
        if (error != null) {
            if (previous != null) validationCache.put(sessionId, previous);
            else validationCache.remove(sessionId);
            return new ValidationOutcome(null, "落盘失败: " + error);
        }
        return new ValidationOutcome(validation, null);
    }

    /**
     * CAS 读写 validation：仅当目标仍是 expectedGoalId/expectedVersion 时写入。
     *
     * <p>用于验证结果回写——验证期间 clear+recreate 会把旧结果误写到新目标，
     * 这里按目标身份+版本拒绝。
     */
    public synchronized ValidationOutcome updateValidationIfCurrent(
            String sessionId, String expectedGoalId, long expectedVersion,
            UnaryOperator<GoalValidation> mutator) {
        Goal current = get(sessionId);
        if (current == null) return new ValidationOutcome(null, "当前会话没有目标");
        if (!current.id().equals(expectedGoalId) || current.version() != expectedVersion) {
            return new ValidationOutcome(null, "目标已被修改或替换，验证结果不写入");
        }
        return updateValidation(sessionId, mutator);
    }

    /** 原子读改写 validation（读、算、写在 store 锁内完成）；失败不改缓存。 */
    public synchronized ValidationOutcome updateValidation(
            String sessionId, UnaryOperator<GoalValidation> mutator) {
        if (mutator == null) return new ValidationOutcome(null, "缺少变更函数");
        Goal goal = get(sessionId);
        if (goal == null) return new ValidationOutcome(null, "当前会话没有目标");
        GoalValidation current = validationCache.getOrDefault(
            sessionId, GoalValidation.disabled());
        GoalValidation next;
        try {
            next = mutator.apply(current);
        } catch (RuntimeException e) {
            return new ValidationOutcome(null, "validation 变更失败: "
                + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        if (next == null) return new ValidationOutcome(null, "validation 变更返回空");
        return setValidation(sessionId, next);
    }

    /** 全部会话的目标（启动扫描；按创建时间升序）。 */
    public synchronized List<Goal> all() {
        if (dir != null) {
            try (var files = Files.list(dir)) {
                var names = files.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .map(p -> p.getFileName().toString())
                    .toList();
                for (String name : names) {
                    get(name.substring(0, name.length() - ".json".length()));
                }
            } catch (IOException e) {
                LOG.warn("goals 目录扫描失败（忽略）: {}", e.getMessage());
            }
        }
        var out = new ArrayList<>(cache.values());
        out.sort(Comparator.comparingLong(Goal::createdAt).thenComparing(Goal::id));
        return List.copyOf(out);
    }

    /** 建档；已有目标（含终态）返回错误，需先清除。新目标不继承旧的 auto 策略。 */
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
        autoCache.remove(sessionId);   // create 清空 auto（不继承被清除目标的策略）
        validationCache.remove(sessionId);
        save(goal);
        cache.put(sessionId, goal);
        return new Outcome(goal, null);
    }

    /** 更新目标字段/状态；状态转移非法、终态修改或没有可改字段时返回错误。auto 原样保留。 */
    public synchronized Outcome update(String sessionId, Patch patch) {
        return update(sessionId, patch, null, -1L);
    }

    /**
     * CAS 更新：expectedGoalId 非空时必须与目标 id + version 完全一致，否则不写并返回错误。
     * 用于“读取 → 长验证 → 写入”之间被 clear+recreate/并发修改的 fail-closed。
     */
    public synchronized Outcome update(String sessionId, Patch patch,
                                       String expectedGoalId, long expectedVersion) {
        if (patch == null || patch.empty()) {
            return new Outcome(null, "没有要更新的字段");
        }
        Goal current = get(sessionId);
        if (current == null) {
            return new Outcome(null, "当前会话没有目标；请先创建目标");
        }
        if (expectedGoalId != null
                && (!current.id().equals(expectedGoalId)
                    || current.version() != expectedVersion)) {
            return new Outcome(null, "目标已被修改或替换（当前 id=" + current.id()
                + "，version=" + current.version() + "），请重新读取后再更新");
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
        save(updated);   // 合并当前 auto + validation
        cache.put(sessionId, updated);
        return new Outcome(updated, null);
    }

    /** 清除目标（任意状态，连同 auto）；返回是否原本存在。 */
    public synchronized boolean clear(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        Goal removed = cache.remove(sessionId);
        autoCache.remove(sessionId);
        validationCache.remove(sessionId);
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
        write(goal, autoCache.get(goal.sessionId()),
            validationCache.get(goal.sessionId()));
    }

    /**
     * 写目标 + auto（同一原子文件）。
     *
     * @return 错误原因；null = 成功（或纯内存模式）
     */
    private String write(Goal goal, GoalAutoState auto, GoalValidation validation) {
        if (dir == null) return null;
        Path f = file(goal.sessionId());
        if (f == null) return null;   // 非法会话 id：只驻内存（沿用 v1 语义）
        try {
            var m = new LinkedHashMap<String, Object>(goal.toMap());
            if (auto != null) m.put("auto", auto.toMap());
            if (validation != null) m.put("validation", validation.toMap());
            AtomicWrite.write(f, JsonUtils.toJson(m));
            return null;
        } catch (IOException e) {
            LOG.warn("目标 {} 落盘失败: {}", goal.sessionId(), e.getMessage());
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
