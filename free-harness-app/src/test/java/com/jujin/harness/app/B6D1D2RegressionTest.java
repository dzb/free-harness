package com.jujin.harness.app;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** D1/D2 独立回归：无并行锁注解、各模块串行配置、clean-env 脚本静态/隔离输出与 CI 调用。 */
class B6D1D2RegressionTest {

    private static Path repoRoot() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.isRegularFile(p.resolve("scripts/test-clean-env.sh"))) {
            p = p.getParent();
        }
        assertNotNull(p, "未能从当前目录定位仓库根（scripts/test-clean-env.sh）");
        return p;
    }

    private static List<Path> moduleDirs(Path root) throws Exception {
        try (var s = Files.list(root)) {
            return s.filter(Files::isDirectory)
                .filter(p -> {
                    String n = p.getFileName().toString();
                    return n.startsWith("free-harness-") && !n.equals("free-harness-frontend");
                })
                .sorted().toList();
        }
    }

    @Test
    void noParallelResourceLockImportsAndAllModulesForceSameThread() throws Exception {
        Path root = repoRoot();
        String bannedAnnotation = "@Resource" + "Lock";
        String bannedPkgLock = "org.junit.jupiter.api.parallel." + "ResourceLock";
        String bannedPkgResources = "org.junit.jupiter.api.parallel." + "Resources";
        var modules = moduleDirs(root);
        assertTrue(modules.size() >= 8, "应发现全部测试模块: " + modules);
        int scannedJava = 0;
        for (Path module : modules) {
            Path testJava = module.resolve("src/test/java");
            if (Files.isDirectory(testJava)) {
                try (var walk = Files.walk(testJava)) {
                    for (Path f : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
                        String src = Files.readString(f, StandardCharsets.UTF_8);
                        scannedJava++;
                        assertFalse(src.contains(bannedAnnotation),
                            "不得使用 " + bannedAnnotation + ": " + f);
                        assertFalse(src.contains(bannedPkgLock),
                            "不得 import parallel 锁: " + f);
                        assertFalse(src.contains(bannedPkgResources),
                            "不得 import parallel Resources: " + f);
                    }
                }
            }
            Path props = module.resolve("src/test/resources/junit-platform.properties");
            assertTrue(Files.isRegularFile(props), "模块缺 junit-platform.properties: " + props);
            var kv = new LinkedHashMap<String, String>();
            for (String line : Files.readAllLines(props, StandardCharsets.UTF_8)) {
                String t = line.strip();
                if (t.isEmpty() || t.startsWith("#")) continue;
                int eq = t.indexOf('=');
                if (eq > 0) kv.put(t.substring(0, eq).strip(), t.substring(eq + 1).strip());
            }
            assertEquals("false", kv.get("junit.jupiter.execution.parallel.enabled"),
                "并行必须关闭: " + props);
            assertEquals("same_thread", kv.get("junit.jupiter.execution.parallel.mode.default"),
                "默认执行模式必须 same_thread: " + props);
            assertNotEquals("concurrent",
                kv.get("junit.jupiter.execution.parallel.mode.classes.default"),
                "classes 默认不得 concurrent: " + props);
        }
        assertTrue(scannedJava > 100, "应扫描到大量测试源码: " + scannedJava);

        // 当前 app 模块 classpath 上的 junit-platform.properties 与源码一致。
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("junit-platform.properties")) {
            assertNotNull(in, "classpath 缺少 junit-platform.properties");
            String cp = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(cp.contains("junit.jupiter.execution.parallel.enabled=false"), cp);
            assertTrue(cp.contains("junit.jupiter.execution.parallel.mode.default=same_thread"), cp);
        }
    }

    @Test
    void cleanEnvScriptIsExecutableCiInvokesItAndPrintOutputIsIsolated() throws Exception {
        Path root = repoRoot();
        Path script = root.resolve("scripts/test-clean-env.sh");
        assertTrue(Files.isExecutable(script), "脚本必须可执行: " + script);

        String ci = Files.readString(root.resolve(".github/workflows/ci.yml"),
            StandardCharsets.UTF_8);
        int backend = ci.indexOf("backend:");
        int research = ci.indexOf("\n  research:", backend);
        assertTrue(backend >= 0);
        assertTrue(research > backend, "应能定位 backend job 区块");
        String backendJob = ci.substring(backend, research);
        assertTrue(backendJob.contains("./scripts/test-clean-env.sh"),
            "CI backend job 必须调用 ./scripts/test-clean-env.sh");

        // 注意：Windows 上 env map 的 key 可能是混合大小写（"Path"），map.get("PATH") 会返回 null；
        // 用 System.getenv(String)（大小写不敏感）读取真实 PATH，否则 Git Bash 拿到 POSIX 兜底值会找不到 dirname/mktemp。
        String origPath = System.getenv("PATH");
        if (origPath == null || origPath.isBlank()) origPath = "/usr/bin:/bin";
        String pathMarker = "/tmp/fh-path-marker";
        String sep = origPath.contains(";") || origPath.contains("\\") ? ";" : ":";
        String expectedPath = origPath.contains(pathMarker) ? origPath : origPath + sep + pathMarker;
        var pb = new ProcessBuilder("bash", script.toString(), "--print-clean-env");
        var env = pb.environment();
        env.put("HARNESS_DATA_DIR", "/tmp/poison-data");
        env.put("HARNESS_APP_DIR", "/tmp/poison-app");
        env.put("HARNESS_CONFIG_DIR", "/tmp/poison-config");
        env.put("HARNESS_ADMIN_TOKEN", "poison-token");
        env.put("FREEWAY_HTTP_PORT", "9999");
        env.put("FREEWAY_DB_URL", "jdbc:sqlite:/tmp/poison.db");
        env.put("XDG_CONFIG_HOME", "/tmp/poison-xdg");
        env.put("JENO_HOME", "/tmp/poison-jeno");
        // Windows 下既有环境变量 key 可能是 "Path"（非 "PATH"）；env.put("PATH") 会并存一条，子进程拿到的是旧值。
        // 按继承来的实际 key 名写入（大小写不敏感匹配），保证 bash 拿到带 /usr/bin 的 PATH。
        String pathKey = env.keySet().stream()
            .filter(k -> k.equalsIgnoreCase("PATH"))
            .findFirst().orElse("PATH");
        env.put(pathKey, expectedPath);
        env.put("JAVA_HOME", "/tmp/fake-jdk");
        env.put("LANG", "C.UTF-8");
        env.put("CI", "true");
        env.put("GITHUB_ACTIONS", "true");
        env.put("GITHUB_WORKSPACE", "/ws/test");
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = p.waitFor();
        assertEquals(0, rc, "print-clean-env 应退出 0: " + output);

        var kv = new LinkedHashMap<String, String>();
        for (String line : output.split("\\R")) {
            int eq = line.indexOf('=');
            if (eq > 0) kv.put(line.substring(0, eq), line.substring(eq + 1));
        }
        for (String k : kv.keySet()) {
            assertFalse(k.startsWith("HARNESS_"), "注入 HARNESS_ 未清除: " + k + "=" + kv.get(k));
            assertFalse(k.startsWith("FREEWAY_"), "注入 FREEWAY_ 未清除: " + k);
            assertFalse(k.startsWith("JENO_"), "注入 JENO_HOME 未清除: " + k);
        }
        assertFalse(output.contains("poison"), "清理后的 env 不得残留 poison 值: " + output);

        String home = kv.get("HOME");
        String tmpdir = kv.get("TMPDIR");
        assertNotNull(home);
        assertNotNull(tmpdir);
        Path homePath = Path.of(home).normalize();
        Path base = homePath.getParent();
        assertNotNull(base);
        assertTrue(base.getFileName().toString().startsWith("fh-clean-env."),
            "HOME 应位于临时隔离目录: " + home);
        assertEquals(base.resolve("tmp"), Path.of(tmpdir).normalize(),
            "TMPDIR 应指向同临时根下 tmp");
        assertEquals(base.resolve("config"), Path.of(kv.get("XDG_CONFIG_HOME")).normalize());
        assertEquals(base.resolve("cache"), Path.of(kv.get("XDG_CACHE_HOME")).normalize());
        assertEquals(base.resolve("data"), Path.of(kv.get("XDG_DATA_HOME")).normalize());
        assertEquals(base.resolve("state"), Path.of(kv.get("XDG_STATE_HOME")).normalize());
        assertNotEquals(System.getenv("HOME"), home, "HOME 不得沿用原值");

        String cleanedPath = kv.get("PATH");
        assertNotNull(cleanedPath, "PATH 必须保留");
        // Git Bash/MSYS 会把 Windows PATH 转换为 POSIX 形式；只要标记项保留即可证明未被清理。
        assertTrue(cleanedPath.contains(pathMarker), "PATH 必须保留: " + cleanedPath);
        if (!cleanedPath.contains(";") && !cleanedPath.contains("\\")) {
            // 非 MSYS 转换场景（Linux/macOS 或已是 POSIX PATH）应原样保留
            if (!cleanedPath.contains("/c/") && !cleanedPath.contains("/ucrt64/")) {
                assertEquals(expectedPath, cleanedPath, "PATH 必须保留");
            }
        }
        assertEquals("/tmp/fake-jdk", kv.get("JAVA_HOME"), "JAVA_HOME 必须保留");
        assertEquals("C.UTF-8", kv.get("LANG"), "LANG 必须保留");
        assertEquals("true", kv.get("CI"), "CI 必须保留");
        assertEquals("true", kv.get("GITHUB_ACTIONS"), "GITHUB_ACTIONS 必须保留");
        assertEquals("/ws/test", kv.get("GITHUB_WORKSPACE"), "GITHUB_WORKSPACE 必须保留");
    }
}
