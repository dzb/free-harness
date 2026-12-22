package com.jujin.harness.app.ops;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 分析层导出器的 Python 运行时自举。
 *
 * <p>目标：用户只需要安装 Python。导出需要 {@code duckdb} 包时，自动在应用数据目录建
 * venv（{@code <appDataDir>/analytics/venv}）并 pip install；已经装好 duckdb 的系统 Python
 * 则直接用。所有失败落为 {@link AnalyticsExportService.ExporterUnavailableException}，
 * 不写用户全局环境、不要求管理员权限。
 */
final class AnalyticsPythonRuntime {

    private static final Logger LOG = LoggerFactory.getLogger(AnalyticsPythonRuntime.class);

    static final String REQUIREMENT = "duckdb>=2.0,<3";
    static final String PROBE_CODE = "import duckdb; print('duckdb-ok')";
    static final String WHEELHOUSE_PROP = "analytics.export.wheelhouse";
    static final String WHEELHOUSE_ENV = "ANALYTICS_EXPORT_WHEELHOUSE";

    private static final long PROBE_TIMEOUT_MS = 15_000;
    private static final long VENV_TIMEOUT_MS = 180_000;
    private static final long INSTALL_TIMEOUT_MS = 600_000;

    private final Path analyticsDir;
    private final Path requirements;
    private final String configuredPython;
    private final AnalyticsExportService.Runner runner;
    private final Object lock = new Object();

    private volatile String python;
    private volatile String source;
    private volatile String lastError;
    private volatile String lastAttemptAt;
    private volatile boolean attempted;

    AnalyticsPythonRuntime(Path analyticsDir, Path requirements, String configuredPython,
                           AnalyticsExportService.Runner runner) {
        this.analyticsDir = analyticsDir;
        this.requirements = requirements;
        this.configuredPython = configuredPython == null ? "" : configuredPython.strip();
        this.runner = runner != null ? runner : new AnalyticsExportService.ProcessRunner();
    }

    /**
     * 返回一个能 {@code import duckdb} 的 Python 可执行文件路径。
     * 第一次调用可能耗时（建 venv / pip install）；成功后进程内缓存。
     */
    String ensure() {
        String ready = python;
        if (ready != null) return ready;
        synchronized (lock) {
            if (python != null) return python;
            attempted = true;
            lastAttemptAt = Instant.now().toString();
            try {
                return resolveLocked();
            } catch (AnalyticsExportService.ExporterUnavailableException e) {
                lastError = e.getMessage();
                throw e;
            } catch (Exception e) {
                lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                throw new AnalyticsExportService.ExporterUnavailableException(
                    "Python 运行时准备失败: " + lastError);
            }
        }
    }

    private String resolveLocked() throws Exception {
        Path venv = venvDir();
        Path venvPython = venvPython(venv);
        if (Files.isRegularFile(venvPython) && probe(venvPython.toString())) {
            return use(venvPython.toString(), "venv");
        }

        List<String> errors = new ArrayList<>();
        String missingDuckdb = null;
        String otherBase = null;
        for (String candidate : candidates()) {
            AnalyticsExportService.Result r;
            try {
                r = runner.run(List.of(candidate, "-c", PROBE_CODE), PROBE_TIMEOUT_MS);
            } catch (Exception e) {
                errors.add(candidate + ": " + shortMessage(e));
                continue;
            }
            if (r.timedOut()) {
                errors.add(candidate + ": probe timeout");
                continue;
            }
            if (r.exitCode() == 0) return use(candidate, "system");
            // 解释器起来了但 import duckdb 失败（或其它启动期错误）：以它为 base 创建 venv。
            if (r.output() != null && (r.output().contains("duckdb")
                    || r.output().contains("ModuleNotFoundError"))) {
                errors.add(candidate + ": duckdb missing");
                if (missingDuckdb == null) missingDuckdb = candidate;
                continue;
            }
            errors.add(candidate + ": " + oneLine(r.output()));
            if (otherBase == null) otherBase = candidate;
        }
        String base = missingDuckdb != null ? missingDuckdb : otherBase;
        if (base == null) {
            throw new AnalyticsExportService.ExporterUnavailableException(
                "未找到可用的 Python 解释器（已尝试 " + String.join(", ", candidates())
                    + "）。请安装 Python 3 后重试。 " + String.join("; ", errors));
        }

        if (!Files.isRegularFile(venvPython)) {
            var v = runChecked(List.of(base, "-m", "venv", venv.toString()),
                VENV_TIMEOUT_MS, "创建 Python venv 失败");
            if (!Files.isRegularFile(venvPython)) {
                throw new AnalyticsExportService.ExporterUnavailableException(
                    "创建 Python venv 后未找到解释器: " + venvPython + "；" + oneLine(v.output()));
            }
        }
        var install = runChecked(pipCommand(venvPython.toString()), INSTALL_TIMEOUT_MS,
            "安装 duckdb 失败");
        if (!probe(venvPython.toString())) {
            throw new AnalyticsExportService.ExporterUnavailableException(
                "duckdb 安装完成但仍无法 import；" + oneLine(install.output()));
        }
        return use(venvPython.toString(), "venv");
    }

    private AnalyticsExportService.Result runChecked(List<String> cmd, long timeoutMs, String what)
            throws Exception {
        AnalyticsExportService.Result r;
        try {
            r = runner.run(cmd, timeoutMs);
        } catch (IOException e) {
            throw new AnalyticsExportService.ExporterUnavailableException(
                what + ": 无法启动 " + cmd.get(0) + " — " + shortMessage(e));
        }
        if (r.timedOut()) {
            throw new AnalyticsExportService.ExporterUnavailableException(
                what + "（超时 >" + timeoutMs + "ms）: " + tail(r.output(), 800));
        }
        if (r.exitCode() != 0) {
            throw new AnalyticsExportService.ExporterUnavailableException(
                what + "（exit=" + r.exitCode() + "）: " + tail(r.output(), 800));
        }
        return r;
    }

    private boolean probe(String pythonExe) {
        try {
            var r = runner.run(List.of(pythonExe, "-c", PROBE_CODE), PROBE_TIMEOUT_MS);
            return !r.timedOut() && r.exitCode() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private List<String> pipCommand(String pythonExe) {
        List<String> cmd = new ArrayList<>(List.of(pythonExe, "-m", "pip", "install",
            "--disable-pip-version-check", "--no-input"));
        Path wheelhouse = wheelhouse();
        if (wheelhouse != null) {
            cmd.add("--no-index");
            cmd.add("--find-links");
            cmd.add(wheelhouse.toString());
        }
        if (requirements != null && Files.isRegularFile(requirements)) {
            cmd.add("-r");
            cmd.add(requirements.toString());
        } else {
            cmd.add(REQUIREMENT);
        }
        return cmd;
    }

    /** 离线 wheel 目录（可选）：属性 > 环境变量 > requirements 同目录 wheels/ > analytics 同级 wheels/。 */
    private Path wheelhouse() {
        String prop = System.getProperty(WHEELHOUSE_PROP);
        if (prop == null || prop.isBlank()) prop = System.getenv(WHEELHOUSE_ENV);
        if (prop != null && !prop.isBlank()) {
            Path p = Path.of(prop.strip()).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) return p;
        }
        if (requirements != null) {
            Path p = requirements.resolveSibling("wheels");
            if (Files.isDirectory(p)) return p;
        }
        Path p = analyticsDir.resolveSibling("wheels");
        return Files.isDirectory(p) ? p : null;
    }

    private List<String> candidates() {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (!configuredPython.isBlank()) out.add(configuredPython);
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        if (windows) {
            out.add("python");
            out.add("py");
        } else {
            out.add("python3");
            out.add("python");
        }
        return new ArrayList<>(out);
    }

    private Path venvDir() {
        return analyticsDir.resolveSibling("venv");
    }

    private static Path venvPython(Path venv) {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        return windows ? venv.resolve("Scripts").resolve("python.exe")
            : venv.resolve("bin").resolve("python");
    }

    private String use(String exe, String how) {
        python = exe;
        source = how;
        lastError = null;
        LOG.info("analytics Python runtime ready: {} ({})", exe, how);
        return exe;
    }

    /** 状态摘要（/api/analytics/status；不触发探测/安装）。 */
    Map<String, Object> snapshot() {
        var m = new LinkedHashMap<String, Object>();
        m.put("ready", python != null);
        m.put("python", python);
        m.put("source", source);
        m.put("venvDir", venvDir().toString());
        m.put("attempted", attempted);
        m.put("lastAttemptAt", lastAttemptAt);
        m.put("lastError", lastError);
        return m;
    }

    private static String shortMessage(Throwable e) {
        String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m;
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        String t = s.strip().replace('\n', ' ').replace('\r', ' ');
        return t.length() <= 300 ? t : t.substring(t.length() - 300);
    }

    private static String tail(String s, int max) {
        if (s == null) return "";
        String t = s.strip();
        return t.length() <= max ? t : t.substring(t.length() - max);
    }
}
