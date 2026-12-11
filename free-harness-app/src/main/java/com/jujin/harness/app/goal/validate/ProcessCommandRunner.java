package com.jujin.harness.app.goal.validate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * ProcessBuilder 命令执行器：参数列表、无 shell；cwd realpath 必须在 root 内；
 * 超时销毁整棵进程树；只保留输出尾 500 字符；环境过滤敏感变量。
 */
public final class ProcessCommandRunner implements CommandRunner {

    static final int MAX_OUTPUT = 500;
    private static final Set<String> ALLOWED = Set.of(
        "PATH", "HOME", "JAVA_HOME", "LANG", "LC_ALL", "TMPDIR", "TEMP", "TMP",
        "SYSTEMROOT", "COMSPEC", "USERPROFILE", "GRADLE_USER_HOME");

    @Override
    public Result run(List<String> command, Path cwd, Path root, Duration timeout)
            throws Exception {
        if (command == null || command.isEmpty()) throw new IllegalArgumentException("命令为空");
        Path realRoot = root.toRealPath();
        Path realCwd = cwd.toRealPath();
        if (!realCwd.startsWith(realRoot)) {
            throw new SecurityException("cwd 必须在验证根目录内: " + realCwd);
        }
        var pb = new ProcessBuilder(command);
        pb.directory(realCwd.toFile());
        pb.redirectErrorStream(true);
        var env = pb.environment();
        env.clear();
        for (var e : System.getenv().entrySet()) {
            if (keep(e.getKey())) env.put(e.getKey(), e.getValue());
        }
        Process process = pb.start();
        var buf = new TailBuffer(16 * 1024);
        Thread reader = Thread.ofVirtual().start(() -> drain(process.getInputStream(), buf));
        try {
            boolean finished = process.waitFor(Math.max(1, timeout.toMillis()),
                java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!finished) {
                killTree(process);
                process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
                reader.join(2_000);
                return new Result(-1, true, tail(buf.text()));
            }
            reader.join(2_000);
            return new Result(process.exitValue(), false, tail(buf.text()));
        } finally {
            if (process.isAlive()) killTree(process);
        }
    }

    /**
     * 只放行白名单：构建所需的 PATH/HOME/JAVA_HOME/LANG/TMPDIR 等。
     *
     * <p>不再“过滤敏感词后放行其余变量”——JAVA_TOOL_OPTIONS / NODE_OPTIONS /
     * LD_PRELOAD / DYLD_* 等行为注入变量会改变子进程执行语义，必须一并挡掉。
     */
    static boolean keep(String name) {
        if (name == null) return false;
        return ALLOWED.contains(name.toUpperCase(Locale.ROOT));
    }

    private static void drain(InputStream in, TailBuffer buf) {
        byte[] chunk = new byte[4096];
        try (in) {
            int n;
            while ((n = in.read(chunk)) >= 0) buf.append(chunk, n);
        } catch (IOException ignored) {
            // 进程被销毁时读端关闭属正常
        }
    }

    private static void killTree(Process process) {
        killDescendants(process);
        process.destroyForcibly();
        try {
            process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // 进程退出后再补一刀：销毁快照之后 fork 的孙进程。
        killDescendants(process);
    }

    private static void killDescendants(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (RuntimeException ignored) {
            // 进程已退出/句柄不可用
        }
    }

    static String tail(String s) {
        if (s == null) return "";
        return s.length() <= MAX_OUTPUT ? s : s.substring(s.length() - MAX_OUTPUT);
    }

    /** 只保留尾部 N 字节，避免大输出撑爆内存。 */
    static final class TailBuffer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final int cap;

        TailBuffer(int cap) { this.cap = cap; }

        synchronized void append(byte[] data, int len) {
            out.write(data, 0, len);
            if (out.size() > cap) {
                byte[] all = out.toByteArray();
                out.reset();
                out.write(all, all.length - cap, cap);
            }
        }

        synchronized String text() {
            return out.toString(StandardCharsets.UTF_8);
        }
    }
}
