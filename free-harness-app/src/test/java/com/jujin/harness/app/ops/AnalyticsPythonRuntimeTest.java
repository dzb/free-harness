package com.jujin.harness.app.ops;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Python 运行时自举（用 Runner 桩，不启动真实 Python/pip）。 */
class AnalyticsPythonRuntimeTest {

    @TempDir
    Path tmp;

    private Path analyticsDir() {
        return tmp.resolve("analytics").resolve("v1");
    }

    private static Path venvPython(Path analyticsDir) {
        boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
        return analyticsDir.resolveSibling("venv")
            .resolve(win ? "Scripts" : "bin")
            .resolve(win ? "python.exe" : "python");
    }

    @Test
    void systemPythonWithDuckdbIsUsedDirectly() {
        var rt = new AnalyticsPythonRuntime(analyticsDir(), null, "python3",
            (cmd, timeout) -> new AnalyticsExportService.Result(0, "duckdb-ok", false));
        assertEquals("python3", rt.ensure());
        @SuppressWarnings("unchecked")
        var snap = (java.util.Map<String, Object>) rt.snapshot();
        assertEquals(true, snap.get("ready"));
        assertEquals("system", snap.get("source"));
    }

    @Test
    void missingDuckdbCreatesVenvAndInstallsRequirement() throws Exception {
        Path venvPy = venvPython(analyticsDir());
        var commands = new ArrayList<List<String>>();
        AnalyticsExportService.Runner runner = (cmd, timeout) -> {
            commands.add(List.copyOf(cmd));
            String joined = String.join(" ", cmd);
            if (cmd.size() >= 2 && "-m".equals(cmd.get(1)) && "venv".equals(cmd.get(2))) {
                Files.createDirectories(venvPy.getParent());
                Files.writeString(venvPy, "");
                return new AnalyticsExportService.Result(0, "venv ok", false);
            }
            if (joined.contains("-m pip install")) {
                return new AnalyticsExportService.Result(0, "installed", false);
            }
            if (cmd.get(0).equals(venvPy.toString())) {
                return new AnalyticsExportService.Result(0, "duckdb-ok", false);
            }
            // system python 没有 duckdb
            return new AnalyticsExportService.Result(1,
                "ModuleNotFoundError: No module named 'duckdb'", false);
        };
        var rt = new AnalyticsPythonRuntime(analyticsDir(), null, "python3", runner);
        assertEquals(venvPy.toString(), rt.ensure());
        assertTrue(commands.stream().anyMatch(c -> c.contains("-m") && c.contains("venv")));
        assertTrue(commands.stream().anyMatch(c -> c.contains("-m") && c.contains("pip")
            && c.contains("install") && c.stream().anyMatch(s -> s.contains("duckdb>=2.0,<3"))));
        @SuppressWarnings("unchecked")
        var snap = (java.util.Map<String, Object>) rt.snapshot();
        assertEquals("venv", snap.get("source"));
        int calls = commands.size();
        assertEquals(venvPy.toString(), rt.ensure(), "成功后应进程内缓存，不再探测/安装");
        assertEquals(calls, commands.size());
    }

    @Test
    void existingVenvIsPreferred() throws Exception {
        Path venvPy = venvPython(analyticsDir());
        Files.createDirectories(venvPy.getParent());
        Files.writeString(venvPy, "");
        var commands = new ArrayList<List<String>>();
        var rt = new AnalyticsPythonRuntime(analyticsDir(), null, "python3", (cmd, timeout) -> {
            commands.add(List.copyOf(cmd));
            return new AnalyticsExportService.Result(0, "ok", false);
        });
        assertEquals(venvPy.toString(), rt.ensure());
        assertEquals(1, commands.size(), "已有可用 venv 时只需一次探测");
    }

    @Test
    void missingInterpreterFailsWithActionableMessage() {
        var rt = new AnalyticsPythonRuntime(analyticsDir(), null, "python3",
            (cmd, timeout) -> { throw new java.io.IOException("not found"); });
        var e = assertThrows(AnalyticsExportService.ExporterUnavailableException.class, rt::ensure);
        assertTrue(e.getMessage().contains("Python"), e.getMessage());
        @SuppressWarnings("unchecked")
        var snap = (java.util.Map<String, Object>) rt.snapshot();
        assertEquals(false, snap.get("ready"));
        assertNotNull(snap.get("lastError"));
    }
}
