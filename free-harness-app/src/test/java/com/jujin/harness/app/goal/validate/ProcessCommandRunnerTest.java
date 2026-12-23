package com.jujin.harness.app.goal.validate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ProcessCommandRunner：参数化执行、cwd 越界拒绝、环境过滤。 */
class ProcessCommandRunnerTest {

    @TempDir
    Path dir;

    @Test
    void runsJavaVersionWithoutShell() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        var r = new ProcessCommandRunner().run(List.of(java.toString(), "-version"),
            dir, dir, Duration.ofSeconds(30));

        assertFalse(r.timedOut());
        assertTrue(r.exitCode() == 0, "java -version exit=" + r.exitCode());
        assertTrue(r.output().toLowerCase().contains("version"), r.output());
    }

    @Test
    void rejectsCwdOutsideRoot() throws Exception {
        Path root = dir.resolve("root");
        Path outside = dir.resolve("outside");
        java.nio.file.Files.createDirectories(root);
        java.nio.file.Files.createDirectories(outside);

        assertThrows(SecurityException.class, () -> new ProcessCommandRunner()
            .run(List.of("true"), outside, root, Duration.ofSeconds(5)));
    }

    @Test
    void envFilterDropsSecretsKeepsBasics() {
        assertTrue(ProcessCommandRunner.keep("PATH"));
        assertTrue(ProcessCommandRunner.keep("JAVA_HOME"));
        assertTrue(ProcessCommandRunner.keep("HOME"));
        assertFalse(ProcessCommandRunner.keep("OPENAI_API_KEY"));
        assertFalse(ProcessCommandRunner.keep("GITHUB_TOKEN"));
        assertFalse(ProcessCommandRunner.keep("DB_PASSWORD"));
        assertFalse(ProcessCommandRunner.keep("AWS_SECRET_ACCESS_KEY"));
        assertFalse(ProcessCommandRunner.keep("HTTP_AUTH"));
        assertFalse(ProcessCommandRunner.keep("JAVA_TOOL_OPTIONS"));
        assertFalse(ProcessCommandRunner.keep("NODE_OPTIONS"));
        assertFalse(ProcessCommandRunner.keep("LD_PRELOAD"));
        assertFalse(ProcessCommandRunner.keep("DYLD_INSERT_LIBRARIES"));
        assertFalse(ProcessCommandRunner.keep("MAVEN_OPTS"), "只放行白名单，不再放过任意变量");
    }

    @Test
    void timeoutDestroysProcess() throws Exception {
        // 跨平台长跑命令：Unix 用 sleep；Windows 无 sleep，用 cmd 内置 ping 回环（约 1s/次 × 30）
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        List<String> command = windows
            ? List.of("cmd.exe", "/c", "ping", "-n", "30", "127.0.0.1")
            : List.of("sleep", "30");
        long start = System.currentTimeMillis();
        var r = new ProcessCommandRunner().run(
            command, dir, dir, Duration.ofMillis(500));

        assertTrue(r.timedOut(), "必须超时");
        assertTrue(System.currentTimeMillis() - start < 10_000, "必须尽快销毁进程树");
    }
}
