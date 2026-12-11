package com.jujin.harness.app.goal.validate;

import com.jujin.harness.app.goal.Goal;
import com.jujin.harness.app.goal.GoalStatus;
import com.jujin.harness.app.goal.GoalStore;
import com.jujin.harness.app.goal.GoalValidation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 目标达成验证服务：全局开关 + 每目标开关双层默认关闭，只跑 test/build 预设。
 *
 * <p>单飞：全局 {@link Semaphore}（goal.validator.concurrency）+ 每会话防重入。
 * cwd 只允许相对路径且 realpath 必须落在 root 内；任何异常/超时/无法判定一律
 * fail-closed。验证结果（last*）写回 validation，写失败只告警、不放宽结果。
 */
public final class GoalValidationService {

    private static final Logger LOG = LoggerFactory.getLogger(GoalValidationService.class);
    /** 全局并发槽等待上限：避免“等 600s + 命令 600s”超出 goal_update 工具预算。 */
    static final int PERMIT_WAIT_SECONDS = 5;

    /** 验证结论：run=false 表示按配置跳过（passed=true）。 */
    public record Outcome(boolean run, boolean passed, String status, String detail,
                          long durationMs, String error) {
        public boolean ok() { return passed && error == null; }

        public static Outcome skipped(String why) {
            return new Outcome(false, true, GoalValidation.STATUS_SKIPPED, why, 0L, null);
        }

        public static Outcome failed(String why) {
            return new Outcome(true, false, GoalValidation.STATUS_FAILED, why, 0L, why);
        }
    }

    private final GoalStore goals;
    private final GoalValidator validator;
    private final boolean globalEnabled;
    private final String rootConfig;
    private final Semaphore permits;
    private final Set<String> running = ConcurrentHashMap.newKeySet();

    @com.jujin.freeway.ioc.annotation.Inject
    public GoalValidationService(
        GoalStore goals,
        GoalValidator validator,
        @com.jujin.freeway.ioc.annotation.Symbol("${goal.validator.enabled:false}")
        boolean globalEnabled,
        @com.jujin.freeway.ioc.annotation.Symbol("${goal.validator.root:}") String root,
        @com.jujin.freeway.ioc.annotation.Symbol("${goal.validator.concurrency:1}")
        int concurrency
    ) {
        this.goals = goals;
        this.validator = validator;
        this.globalEnabled = globalEnabled;
        this.rootConfig = root == null ? "" : root.strip();
        this.permits = new Semaphore(Math.max(1, concurrency));
    }

    public boolean globalEnabled() { return globalEnabled; }

    /** 验证根：配置为空用 user.dir；不存在/非法 → null（调用方 fail-closed）。 */
    public Path root() {
        try {
            Path p = rootConfig.isEmpty() ? Path.of(System.getProperty("user.dir")) : Path.of(rootConfig);
            return p.toRealPath();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 对目标执行一次达成验证；返回结论，并尽力写回 last*。
     *
     * <p>不会修改 goal 本身；调用方仅在 {@link Outcome#ok()} 时落 achieved。
     */
    public Outcome verify(String sessionId, Goal goal) {
        if (goal == null) return Outcome.failed("目标不存在，无法验证");
        if (goal.status() != GoalStatus.PURSUING) {
            return Outcome.skipped("目标不是 pursuing 状态，跳过验证");
        }
        if (!globalEnabled) return Outcome.skipped("全局验证器未启用");
        GoalValidation cfg = goals.getValidation(sessionId);
        if (!cfg.enabled()) return Outcome.skipped("该目标未启用验证器");

        if (!running.add(sessionId)) {
            return Outcome.failed("上一次验证仍在运行，请稍后重试");
        }
        boolean acquired = false;
        try {
            Path root = root();
            if (root == null) return record(sessionId, goal, cfg, Outcome.failed("验证根目录不存在或不可读"));
            Path cwd = resolveCwd(cfg.cwd(), root);
            if (cwd == null) {
                return record(sessionId, goal, cfg, Outcome.failed("cwd 必须是验证根内的相对路径: " + cfg.cwd()));
            }
            try {
                acquired = permits.tryAcquire(
                    Math.min(PERMIT_WAIT_SECONDS, Math.max(1, cfg.timeoutSeconds())),
                    TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return record(sessionId, goal, cfg, Outcome.failed("等待验证并发槽位被中断"));
            }
            if (!acquired) return record(sessionId, goal, cfg, Outcome.failed("验证并发已满，请稍后重试"));

            long start = System.currentTimeMillis();
            GoalValidator.Result r;
            try {
                r = validator.validate(cfg.kind(), cwd, root,
                    Duration.ofSeconds(cfg.timeoutSeconds()));
            } catch (RuntimeException e) {
                r = new GoalValidator.Result(false, false,
                    "验证器异常：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()),
                    System.currentTimeMillis() - start);
            }
            if (r == null) {
                r = new GoalValidator.Result(false, false, "验证器没有返回结果（不可判定）", 0);
            }
            long duration = r.durationMs() > 0 ? r.durationMs() : System.currentTimeMillis() - start;
            String status = r.timedOut() ? GoalValidation.STATUS_TIMEOUT
                : r.passed() ? GoalValidation.STATUS_PASSED : GoalValidation.STATUS_FAILED;
            var outcome = new Outcome(true, r.passed(), status, r.detail(), duration,
                r.passed() ? null : r.detail());
            return record(sessionId, goal, cfg, outcome);
        } finally {
            if (acquired) permits.release();
            running.remove(sessionId);
        }
    }

    /** 相对 cwd → root 内绝对路径（拒绝绝对路径、越界与符号链接逃逸）。 */
    private static Path resolveCwd(String cwd, Path root) {
        try {
            Path rel = Path.of(cwd);
            if (rel.isAbsolute()) return null;
            Path resolved = root.resolve(rel).normalize();
            if (!resolved.startsWith(root)) return null;
            if (!Files.isDirectory(resolved)) return null;
            Path real = resolved.toRealPath();
            return real.startsWith(root) ? real : null;
        } catch (Exception e) {
            return null;
        }
    }

    private Outcome record(String sessionId, Goal goal, GoalValidation cfg, Outcome outcome) {
        long now = System.currentTimeMillis();
        // 绑定验证开始时的目标身份+版本：clear+recreate 后旧结果不得落到新目标。
        var written = goals.updateValidationIfCurrent(sessionId, goal.id(), goal.version(),
            v -> v.withResult(outcome.status(), outcome.detail(), now, outcome.durationMs()));
        if (!written.ok()) {
            LOG.warn("[goal-validator] {} 结果写回失败（不影响判定）: {}", sessionId, written.error());
        }
        return outcome;
    }
}
