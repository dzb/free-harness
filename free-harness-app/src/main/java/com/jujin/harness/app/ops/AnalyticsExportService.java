package com.jujin.harness.app.ops;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.analytics.AnalyticsSourceRevision;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 分析层导出触发/状态服务 —— 包装 {@code scripts/analytics_export.py}（Python + DuckDB）。
 *
 * <p>运维闭环：
 * <ul>
 *   <li>异步单飞任务（同一时间只允许一个导出），后台虚拟线程执行，不阻塞 HTTP；</li>
 *   <li>导出外包 {@link MaintenanceGuard#withLease}：DataPack 维护窗口会等待导出结束，
 *       维护中触发则直接拒绝（503）；</li>
 *   <li>脚本/解释器可用路径解析：{@code analytics.export.script} → 环境变量 →
 *       工作目录/发行包相对路径；{@code analytics.export.python} → 环境变量 → python3/python；</li>
 *   <li>{@link #status()} 汇总 manifest、各数据集源指纹新鲜度、维护状态与最近一次任务。</li>
 * </ul>
 *
 * <p>导出失败不会破坏旧 manifest/Parquet（脚本侧原子替换 + 前置校验）。
 */
public final class AnalyticsExportService {

    private static final Logger LOG = LoggerFactory.getLogger(AnalyticsExportService.class);

    public static final String SCRIPT_PROP = "analytics.export.script";
    public static final String PYTHON_PROP = "analytics.export.python";
    public static final String TIMEOUT_PROP = "analytics.export.timeoutSeconds";
    /** 按需预热开关（默认开启；false/0/off 时 AnalyticsWarmup.request 只做 no-op 检查）。 */
    public static final String AUTOMATION_PROP = "analytics.automation.enabled";
    public static final String CHECK_TTL_PROP = "analytics.automation.checkTtlSeconds";
    public static final String FAILURE_BACKOFF_PROP = "analytics.automation.failureBackoffSeconds";
    private static final long DEFAULT_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(30);

    /** 导出器不可用（脚本缺失/解释器启动失败）。 */
    public static final class ExporterUnavailableException extends RuntimeException {
        public ExporterUnavailableException(String message) { super(message); }
    }

    /** 外部命令执行器（默认真实 ProcessBuilder；测试可注入桩）。 */
    @FunctionalInterface
    public interface Runner {
        Result run(List<String> command, long timeoutMs) throws Exception;
    }

    public record Result(int exitCode, String output, boolean timedOut) {}

    /** 单次导出任务状态。 */
    public static final class Job {
        private final String id;
        private final List<String> datasets;
        private final Instant startedAt;
        private volatile String state = "running";
        private volatile Instant finishedAt;
        private volatile Integer exitCode;
        private volatile String output = "";
        private volatile String error;

        Job(String id, List<String> datasets) {
            this.id = id;
            this.datasets = datasets == null ? List.of() : List.copyOf(datasets);
            this.startedAt = Instant.now();
        }

        public String id() { return id; }
        public String state() { return state; }
        public boolean running() { return "running".equals(state); }

        void succeed(int code, String out) {
            exitCode = code;
            output = tail(out, 4000);
            state = "succeeded";
        }

        void fail(String message, Integer code, String out) {
            error = message;
            exitCode = code;
            output = tail(out, 4000);
            state = "failed";
        }

        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("state", state);
            m.put("datasets", datasets.isEmpty() ? "all" : datasets);
            m.put("startedAt", startedAt.toString());
            m.put("finishedAt", finishedAt != null ? finishedAt.toString() : null);
            m.put("exitCode", exitCode);
            if (error != null) m.put("error", error);
            if (output != null && !output.isBlank()) m.put("outputTail", output);
            return m;
        }

        void markFinished() {
            finishedAt = Instant.now();
        }
    }

    private final Path analyticsDir;
    private final Path marketDb;
    private final Path outputsDir;
    private final Path script;
    private final String pythonExe;
    private final long timeoutMs;
    private final Database db;
    private final Runner runner;
    /** Python 运行时自举器；测试构造器显式传入的 pythonExe 直通时为 null。 */
    private final AnalyticsPythonRuntime pythonRuntime;

    private final Object lock = new Object();
    private volatile Job active;
    private volatile Job last;
    /** 按需预热的节流/状态（只用于 status 观测；不参与导出正确性）。 */
    private volatile long lastEnsureNanos;
    private volatile long lastFailureNanos;
    private volatile String lastEnsureAt;
    private volatile String lastEnsureReason;
    private volatile String lastEnsureOutcome;
    private volatile String lastTriggerAt;
    private volatile String lastTriggerReason;
    private volatile String lastSuccessAt;
    private volatile String lastFailureAt;

    @Inject
    public AnalyticsExportService(Database db) {
        this(DuckDbAnalyticsReader.configuredRoot(), DataLayout.marketDb(), DataLayout.outputsDir(),
            resolveScript(), resolvePython(), timeoutMs(), db, null,
            defaultPythonRuntime(DuckDbAnalyticsReader.configuredRoot(), resolveScript()));
    }

    /** 测试用：显式路径/命令执行器。 */
    AnalyticsExportService(Path analyticsDir, Path marketDb, Path outputsDir, Path script,
                           String pythonExe, long timeoutMs, Database db, Runner runner) {
        this(analyticsDir, marketDb, outputsDir, script, pythonExe, timeoutMs, db, runner, null);
    }

    /** 测试用：可注入 Python 运行时自举器（基于同一个 Runner 桩）。 */
    AnalyticsExportService(Path analyticsDir, Path marketDb, Path outputsDir, Path script,
                           String pythonExe, long timeoutMs, Database db, Runner runner,
                           AnalyticsPythonRuntime pythonRuntime) {
        this.analyticsDir = analyticsDir;
        this.marketDb = marketDb;
        this.outputsDir = outputsDir;
        this.script = script;
        this.pythonExe = pythonExe;
        this.timeoutMs = timeoutMs;
        this.db = db;
        this.runner = runner != null ? runner : new ProcessRunner();
        this.pythonRuntime = pythonRuntime;
    }

    private static AnalyticsPythonRuntime defaultPythonRuntime(Path analyticsDir, Path script) {
        Path requirements = script.resolveSibling("requirements-analytics.txt");
        return new AnalyticsPythonRuntime(analyticsDir,
            Files.isRegularFile(requirements) ? requirements : null,
            resolvePython(), new ProcessRunner());
    }

    private static long timeoutMs() {
        String raw = System.getProperty(TIMEOUT_PROP);
        if (raw != null && !raw.isBlank()) {
            try {
                long sec = Long.parseLong(raw.strip());
                if (sec > 0) return TimeUnit.SECONDS.toMillis(sec);
            } catch (NumberFormatException ignored) { }
        }
        return DEFAULT_TIMEOUT_MS;
    }

    static Path resolveScript() {
        String prop = System.getProperty(SCRIPT_PROP);
        if (prop == null || prop.isBlank()) prop = System.getenv("ANALYTICS_EXPORT_SCRIPT");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop.strip()).toAbsolutePath().normalize();
        }
        var candidates = new ArrayList<Path>();
        candidates.add(Path.of("scripts", "analytics_export.py").toAbsolutePath().normalize());
        try {
            Path src = Path.of(AnalyticsExportService.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());
            Path dir = Files.isDirectory(src) ? src : src.getParent();
            if (dir != null) {
                for (int i = 0; i < 6 && dir != null; i++) {
                    candidates.add(dir.resolve("scripts").resolve("analytics_export.py")
                        .toAbsolutePath().normalize());
                    candidates.add(dir.resolve("free-harness").resolve("scripts")
                        .resolve("analytics_export.py").toAbsolutePath().normalize());
                    dir = dir.getParent();
                }
            }
        } catch (Exception ignored) { }
        for (Path p : candidates) {
            if (Files.isRegularFile(p)) return p;
        }
        return candidates.get(0);
    }

    static String resolvePython() {
        String prop = System.getProperty(PYTHON_PROP);
        if (prop == null || prop.isBlank()) prop = System.getenv("ANALYTICS_EXPORT_PYTHON");
        if (prop != null && !prop.isBlank()) return prop.strip();
        String os = System.getProperty("os.name", "").toLowerCase();
        return os.contains("win") ? "python" : "python3";
    }

    /** 触发导出（异步单飞）。datasets 为空 = 全量。 */
    public Job trigger(List<String> datasets) {
        if (MaintenanceGuard.active()) {
            throw new MaintenanceGuard.MaintenanceRejectedException(
                "系统维护中（" + MaintenanceGuard.reason() + "），暂不能触发分析层导出");
        }
        if (!Files.isRegularFile(script)) {
            throw new ExporterUnavailableException(
                "未找到分析层导出脚本: " + script
                    + "（配置 -D" + SCRIPT_PROP + "=<path>，安装 scripts/requirements-analytics.txt 依赖）");
        }
        synchronized (lock) {
            if (active != null && active.running()) {
                throw new IllegalStateException("已有分析层导出任务运行中: " + active.id());
            }
            var job = new Job("ae-" + UUID.randomUUID().toString().substring(0, 8),
                datasets);
            active = job;
            last = job;
            Thread.ofVirtual().name("analytics-export-" + job.id).start(() -> runJob(job));
            return job;
        }
    }

    /**
     * 按需预热：只在重计算入口（回测/批量评分/因子运行/全市场筛选）被调用。
     *
     * <p>检查分析层 manifest：缺失/无效 → 触发一次全量导出；存在但有数据集 stale →
     * 只导出 stale 清单。导出完全异步，本方法快速返回、不抛异常；本次计算继续走
     * SQLite，导出完成后 reader 会自动 reload manifest。
     *
     * <p>节流/退避：检查结果短 TTL 缓存；失败后一段退避期内不重复启动。不是定时任务。
     */
    public void ensureAnalyticsReady(String reason) {
        if (!automationEnabled()) return;
        long now = System.nanoTime();
        synchronized (lock) {
            if (active != null && active.running()) return;
            long ttl = secondsToNanos(System.getProperty(CHECK_TTL_PROP), 30);
            if (lastEnsureNanos != 0 && now - lastEnsureNanos < ttl) return;
            long backoff = secondsToNanos(System.getProperty(FAILURE_BACKOFF_PROP), 300);
            if (lastFailureNanos != 0 && now - lastFailureNanos < backoff) return;
            lastEnsureNanos = now;
            lastEnsureAt = Instant.now().toString();
            lastEnsureReason = reason == null ? "unknown" : reason;
            lastEnsureOutcome = "checking";
            try {
                if (MaintenanceGuard.active()) {
                    lastEnsureOutcome = "maintenance";
                    return;
                }
                // 源表修订触发器（发现聚合指纹看不出的 in-place 写入）幂等安装。
                if (db != null) AnalyticsSourceRevision.ensure(db);
                var reader = DuckDbAnalyticsReader.fromEnvironment(db);
                if (reader == null) {
                    lastEnsureOutcome = "analytics-disabled";
                    return;
                }
                List<String> targets;
                if (!reader.manifestReady()) {
                    targets = List.of();
                    lastEnsureOutcome = "manifest-missing";
                } else {
                    var report = reader.freshnessReport();
                    var stale = new ArrayList<String>();
                    for (var e : report.entrySet()) {
                        if (e.getValue() instanceof Map<?, ?> m && needsWarmupRepair(m)) {
                            stale.add(e.getKey());
                        }
                    }
                    if (stale.isEmpty()) {
                        lastEnsureOutcome = "fresh";
                        return;
                    }
                    targets = stale;
                    lastEnsureOutcome = "stale:" + String.join(",", stale);
                }
                try {
                    trigger(targets);
                    lastTriggerReason = lastEnsureReason;
                    lastTriggerAt = Instant.now().toString();
                } catch (MaintenanceGuard.MaintenanceRejectedException ex) {
                    lastEnsureOutcome = "maintenance";
                } catch (IllegalStateException ex) {
                    // 单飞被其它触发抢先：无需重复导出，保留原 active 任务即可。
                    LOG.debug("analytics on-demand warmup skipped ({}): {}", reason, ex.getMessage());
                }
            } catch (Exception e) {
                lastFailureNanos = now;
                lastFailureAt = Instant.now().toString();
                lastEnsureOutcome = "error: " + (e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage());
                LOG.debug("analytics on-demand readiness check failed ({}): {}",
                    reason, e.getMessage());
            }
        }
    }

    /** stale, or repairable unknown (bad/missing dataset manifest); source-less datasets are not retried. */
    static boolean needsWarmupRepair(Map<?, ?> item) {
        String state = String.valueOf(item.get("state"));
        if ("stale".equals(state)) return true;
        if (!"unknown".equals(state)) return false;
        String reason = String.valueOf(item.get("reason"));
        return !reason.contains("未绑定源数据库")
            && !reason.contains("源表缺失/无法计算指纹");
    }

    private static boolean automationEnabled() {
        String raw = System.getProperty(AUTOMATION_PROP, "true").trim().toLowerCase();
        return !(raw.equals("false") || raw.equals("0") || raw.equals("off") || raw.equals("no"));
    }

    private static long secondsToNanos(String raw, long defaultSeconds) {
        long sec = defaultSeconds;
        if (raw != null && !raw.isBlank()) {
            try { sec = Math.max(0, Long.parseLong(raw.strip())); }
            catch (NumberFormatException ignored) { }
        }
        return TimeUnit.SECONDS.toNanos(sec);
    }

    private void runJob(Job job) {
        try {
            MaintenanceGuard.withLease("analytics export", () -> {
                if (!Files.isRegularFile(script)) {
                    throw new ExporterUnavailableException("未找到分析层导出脚本: " + script);
                }
                List<String> cmd = new ArrayList<>();
                String python = pythonExe;
                if (pythonRuntime != null) python = pythonRuntime.ensure();
                cmd.add(python);
                cmd.add(script.toString());
                cmd.add("--db");
                cmd.add(marketDb.toString());
                cmd.add("--out");
                cmd.add(analyticsDir.toString());
                cmd.add("--outputs");
                cmd.add(outputsDir.toString());
                if (job.datasets != null && !job.datasets.isEmpty()) {
                    cmd.add("--datasets");
                    cmd.add(String.join(",", job.datasets));
                }
                LOG.info("分析层导出开始: {} ({})", job.id, String.join(" ", cmd));
                Result r = runner.run(cmd, timeoutMs);
                if (r.timedOut()) {
                    markFailed(job, "导出超时（>" + timeoutMs + "ms），进程已终止", r.exitCode(),
                        r.output());
                    return null;
                }
                if (r.exitCode() != 0) {
                    markFailed(job, "导出失败（exit=" + r.exitCode() + "）: "
                        + tail(r.output(), 1000), r.exitCode(), r.output());
                    return null;
                }
                markSucceeded(job, r.exitCode(), r.output());
                LOG.info("分析层导出完成: {} -> {}", job.id, analyticsDir);
                return null;
            });
        } catch (MaintenanceGuard.MaintenanceRejectedException e) {
            markFailed(job, e.getMessage(), null, "");
            LOG.warn("分析层导出被维护窗口拒绝: {} ({})", job.id, e.getMessage());
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            markFailed(job, msg, null, "");
            LOG.warn("分析层导出失败: {}: {}", job.id, msg);
        } finally {
            job.markFinished();
            synchronized (lock) {
                if (active == job) active = null;
            }
        }
    }

    /*
     * Publish the automation timestamps BEFORE exposing the terminal job state.
     * status() can be read concurrently: seeing state=succeeded while
     * lastSuccessAt is still null is a torn snapshot (and made CI flaky).
     */
    private void markSucceeded(Job job, int exitCode, String output) {
        lastFailureNanos = 0;
        lastSuccessAt = Instant.now().toString();
        job.succeed(exitCode, output);
    }

    private void markFailed(Job job, String message, Integer exitCode, String output) {
        lastFailureNanos = System.nanoTime();
        lastFailureAt = Instant.now().toString();
        job.fail(message, exitCode, output);
    }

    /** 运维状态快照：manifest / 源指纹新鲜度 / 导出器可用性 / 维护状态 / 最近任务。 */
    public Map<String, Object> status() {
        var out = new LinkedHashMap<String, Object>();
        out.put("enabled", System.getProperty(DuckDbAnalyticsReader.ENABLED_PROP, "auto"));
        out.put("analyticsDir", analyticsDir.toString());
        out.put("marketDb", marketDb.toString());
        out.put("outputsDir", outputsDir.toString());
        var maint = new LinkedHashMap<String, Object>();
        maint.put("active", MaintenanceGuard.active());
        maint.put("reason", MaintenanceGuard.reason());
        maint.put("inFlight", MaintenanceGuard.inFlight());
        out.put("maintenance", maint);
        var exp = new LinkedHashMap<String, Object>();
        exp.put("script", script.toString());
        exp.put("scriptExists", Files.isRegularFile(script));
        exp.put("python", pythonExe);
        exp.put("timeoutSeconds", timeoutMs / 1000);
        out.put("exporter", exp);
        if (pythonRuntime != null) out.put("pythonRuntime", pythonRuntime.snapshot());
        else {
            var py = new LinkedHashMap<String, Object>();
            py.put("ready", true);
            py.put("python", pythonExe);
            py.put("source", "explicit");
            out.put("pythonRuntime", py);
        }
        var automation = new LinkedHashMap<String, Object>();
        automation.put("enabled", automationEnabled());
        automation.put("checkTtlSeconds", secondsToNanos(System.getProperty(CHECK_TTL_PROP), 30)
            / 1_000_000_000L);
        automation.put("failureBackoffSeconds",
            secondsToNanos(System.getProperty(FAILURE_BACKOFF_PROP), 300) / 1_000_000_000L);
        automation.put("lastEnsureAt", lastEnsureAt);
        automation.put("lastEnsureReason", lastEnsureReason);
        automation.put("lastEnsureOutcome", lastEnsureOutcome);
        automation.put("lastTriggerAt", lastTriggerAt);
        automation.put("lastTriggerReason", lastTriggerReason);
        automation.put("lastSuccessAt", lastSuccessAt);
        automation.put("lastFailureAt", lastFailureAt);
        out.put("automation", automation);
        out.put("manifest", manifestStatus());
        Map<String, Object> freshness;
        try {
            var reader = DuckDbAnalyticsReader.fromEnvironment(db);
            if (reader == null || !reader.manifestReady()) {
                freshness = Map.of("available", false,
                    "reason", reader == null
                        ? "分析层未启用/duckdb_jdbc 不可用" : "manifest 不存在或无效");
            } else {
                freshness = new LinkedHashMap<>();
                freshness.put("available", true);
                freshness.put("datasets", reader.freshnessReport());
            }
        } catch (Exception e) {
            freshness = Map.of("available", false,
                "reason", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        out.put("freshness", freshness);
        var job = active != null ? active : last;
        out.put("job", job != null ? job.toMap() : null);
        return out;
    }

    private Map<String, Object> manifestStatus() {
        Path mf = analyticsDir.resolve("manifest.json");
        var out = new LinkedHashMap<String, Object>();
        out.put("path", mf.toString());
        if (!Files.isRegularFile(mf)) {
            out.put("exists", false);
            return out;
        }
        out.put("exists", true);
        try {
            JsonObject m = JsonUtils.parseObject(Files.readString(mf, StandardCharsets.UTF_8));
            if (m == null) {
                out.put("valid", false);
                out.put("error", "manifest.json 解析为空");
                return out;
            }
            out.put("valid", true);
            out.put("format", m.getString("format"));
            out.put("layerVersion", m.getLong("layerVersion"));
            out.put("generatorVersion", m.getString("generatorVersion"));
            out.put("generatedAt", m.getString("generatedAt"));
            out.put("source", m.getObject("source") != null ? m.getObject("source").toMap() : null);
            var datasets = new LinkedHashMap<String, Object>();
            var dsObj = m.getObject("datasets");
            if (dsObj != null) {
                for (String name : dsObj.keySet()) {
                    var e = dsObj.getObject(name);
                    if (e == null) continue;
                    var dm = new LinkedHashMap<String, Object>();
                    dm.put("status", e.getString("status"));
                    dm.put("rowCount", e.getLong("rowCount"));
                    dm.put("partitionCount", e.getLong("partitionCount"));
                    dm.put("watermark", e.getString("watermark"));
                    dm.put("generatedAt", e.getString("generatedAt"));
                    dm.put("manifest", e.getString("manifest"));
                    datasets.put(name, dm);
                }
            }
            out.put("datasets", datasets);
        } catch (Exception e) {
            out.put("valid", false);
            out.put("error", e.getMessage());
        }
        return out;
    }

    private static String tail(String s, int max) {
        if (s == null) return "";
        String t = s.strip();
        return t.length() <= max ? t : t.substring(t.length() - max);
    }

    /** 默认执行器：ProcessBuilder 输出重定向到临时文件后读取尾部。 */
    static final class ProcessRunner implements Runner {
        @Override
        public Result run(List<String> command, long timeoutMs) throws Exception {
            Path log = Files.createTempFile("analytics-export-", ".log");
            try {
                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);
                pb.redirectOutput(log.toFile());
                Process p;
                try {
                    p = pb.start();
                } catch (IOException e) {
                    throw new ExporterUnavailableException(
                        "无法启动导出进程（" + command.get(0) + "）: " + e.getMessage());
                }
                boolean finished;
                try {
                    finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    p.destroyForcibly();
                    throw new IllegalStateException("导出被中断");
                }
                if (!finished) {
                    p.destroyForcibly();
                    p.waitFor(5, TimeUnit.SECONDS);
                }
                String out = Files.exists(log)
                    ? Files.readString(log, StandardCharsets.UTF_8) : "";
                return new Result(finished ? p.exitValue() : -1, out, !finished);
            } finally {
                try { Files.deleteIfExists(log); } catch (Exception ignored) { }
            }
        }
    }
}
