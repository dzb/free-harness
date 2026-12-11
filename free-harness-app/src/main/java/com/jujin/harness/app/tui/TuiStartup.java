package com.jujin.harness.app.tui;

import java.nio.file.Files;
import java.nio.file.Path;

import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.utils.AttributedStringBuilder;

import com.jujin.harness.kernel.DataLayout;

/** TUI 启动面（B5e）：终端构建、致命错误诊断、端口发现、后端等待、banner、dumb 判定。 */
final class TuiStartup {

    private TuiStartup() {}

    /** 等待后端的上限（按秒重试；到点照样进 prompt，把退出权交给用户）。 */
    static final long WAIT_BACKEND_MS = 180_000L;

    static Terminal buildTerminal() {
        try {
            return TerminalBuilder.builder().system(true).build();
        } catch (Throwable first) {
            try {
                return TerminalBuilder.builder().system(false).build();
            } catch (Throwable second) {
                throw new TerminalUnavailable(
                    "无法创建终端（" + first.getMessage() + " / " + second.getMessage() + "）"
                        + "——请设置 TERM=xterm-256color 后重试，或改用 WebUI: bin/free.sh web",
                    second);
            }
        }
    }
    static int reportFatal(Throwable t) {
        String term = String.valueOf(System.getenv("TERM"));
        boolean hasConsole = System.console() != null;
        String size = "-";
        try {
            var tt = TerminalBuilder.builder().system(true).build();
            size = tt.getWidth() + "x" + tt.getHeight();
        } catch (Throwable ignored) {
            // 终端都建不出来时不追加上下文
        }
        String head = t instanceof TerminalUnavailable
            ? "✗ " + t.getMessage()
            : "✗ TUI 异常退出：" + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        System.err.println(head);
        System.err.println("  诊断: TERM=" + term + " · console=" + (hasConsole ? "有" : "null")
            + " · 终端=" + size);
        Path log = DataLayout.logsDir().resolve("tui-error.log");
        try {
            Files.createDirectories(log.getParent());
            var sw = new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(sw));
            Files.writeString(log, java.time.Instant.now() + " TERM=" + term
                + " console=" + hasConsole + " size=" + size + "\n" + sw,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
            System.err.println("  完整栈: " + log);
        } catch (Throwable writeFail) {
            System.err.println("  （栈写入失败: " + writeFail.getMessage() + "）");
        }
        return t instanceof TerminalUnavailable ? 2 : 1;
    }
    static String discoverBaseUrl() {
        try {
            Path f = DataLayout.ephemeralDir().resolve("http.port");
            if (Files.exists(f)) return "http://127.0.0.1:" + Files.readString(f).strip();
        } catch (Exception ignored) { }
        return "http://127.0.0.1:8080";
    }
    static boolean waitForBackend(TuiApiClient api, Terminal terminal, long timeoutMs) {
        long start = System.currentTimeMillis();
        if (api.healthCheck()) return true;
        TuiTerminal.println(terminal, TuiMain.DIM + "  ● 等待后端就绪: " + api.baseUrl() + TuiMain.R);
        while (true) {
            long elapsed = System.currentTimeMillis() - start;
            if (elapsed >= timeoutMs) {
                TuiTerminal.clearLine(terminal);
                return false;
            }
            int pct = (int) Math.min(99, elapsed * 100 / Math.max(1, timeoutMs));
            long left = Math.max(0, (timeoutMs - elapsed) / 1000);
            TuiTerminal.drawLine(terminal, "  等待后端就绪 " + TuiTerminal.hbar(pct, TuiTerminal.barWidth(terminal, 16))
                + " · 剩 " + left + "s（到点仍可进命令行）");
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                TuiTerminal.clearLine(terminal);
                return false;
            }
            if (api.healthCheck()) {
                TuiTerminal.clearLine(terminal);
                TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 后端就绪: " + api.baseUrl() + TuiMain.R);
                return true;
            }
        }
    }
    static void banner(Terminal t) {
        int width = Math.max(28, Math.min(52, TuiMarkdownRenderer.terminalWidth(t) - 4));
        TuiTerminal.println(t, "");
        var b = new AttributedStringBuilder();
        b.append("  free-harness", TuiTheme.bold(TuiTheme.Role.TEXT));
        b.append("  ·  agent terminal\n", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append("  " + "─".repeat(width), TuiTheme.fg(TuiTheme.Role.SUBTLE));
        t.writer().println(b.toAnsi());
    }
    static boolean isDumb(Terminal terminal) {
        // JLine 的 dumb 回退（system(false)）并不总把 type 报成 "dumb"，环境变量更可靠
        String env = System.getenv("TERM");
        if (env != null && env.equalsIgnoreCase("dumb")) return true;
        try {
            return "dumb".equalsIgnoreCase(String.valueOf(terminal.getType()));
        } catch (Exception e) {
            return true;
        }
    }
    /** 终端不可用（exit 2）；其余致命错误 exit 1。 */
    static final class TerminalUnavailable extends RuntimeException {
        TerminalUnavailable(String message, Throwable cause) { super(message, cause); }
    }
}
