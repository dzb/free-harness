package com.jujin.harness.app.tui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** 启动面（B5e）：端口发现、dumb 判定、后端等待超时、致命错误退出码。 */
class TuiStartupTest {

    @TempDir
    Path dir;

    private String prevHome;

    /** 布局沙箱：HOME=dir（runtime/logs 固定在 HOME 下）。 */
    private void sandboxHome() {
        prevHome = System.getProperty("harness.home");
        System.setProperty("harness.home", dir.toString());
    }

    @AfterEach
    void restore() {
        if (prevHome == null) System.clearProperty("harness.home");
        else System.setProperty("harness.home", prevHome);
    }

    @Test
    void discoverBaseUrlReadsPortFile() throws Exception {
        sandboxHome();
        Path runtime = Files.createDirectories(dir.resolve("runtime"));
        Files.writeString(runtime.resolve("http.port"), "12345\n");

        assertEquals("http://127.0.0.1:12345", TuiStartup.discoverBaseUrl());

        Files.deleteIfExists(runtime.resolve("http.port"));
        assertEquals("http://127.0.0.1:8080", TuiStartup.discoverBaseUrl(), "无端口文件回落默认 8080");
    }

    @Test
    void isDumbTracksTerminalType() throws Exception {
        try (Terminal dumb = new DumbTerminal("t", "dumb",
                new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(),
                StandardCharsets.UTF_8)) {
            assertTrue(TuiStartup.isDumb(dumb));
            assertTrue(TuiStartup.isDumb(null), "null 终端按不可交互（dumb）处理");
        }
        assumeFalse("dumb".equalsIgnoreCase(System.getenv("TERM")), "宿主 TERM=dumb 时跳过");
        try (Terminal xterm = new DumbTerminal("t", "xterm-256color",
                new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(),
                StandardCharsets.UTF_8)) {
            assertFalse(TuiStartup.isDumb(xterm));
        }
    }

    @Test
    void waitForBackendTimesOutQuickly() throws Exception {
        var api = new TuiApiClient("http://127.0.0.1:1");
        try (Terminal term = new DumbTerminal("t", "xterm-256color",
                new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(),
                StandardCharsets.UTF_8)) {
            long start = System.currentTimeMillis();
            assertFalse(TuiStartup.waitForBackend(api, term, 300));
            long elapsed = System.currentTimeMillis() - start;
            assertTrue(elapsed < 5_000, "短超时必须快速返回，实际 " + elapsed + "ms");
        }
    }

    @Test
    void reportFatalExitCodes() {
        sandboxHome();
        assertEquals(1, TuiStartup.reportFatal(new RuntimeException("boom")), "普通致命错误 exit 1");
        assertEquals(2, TuiStartup.reportFatal(
            new TuiStartup.TerminalUnavailable("no terminal", null)), "终端不可用 exit 2");
        assertTrue(Files.exists(dir.resolve("logs").resolve("tui-error.log")), "完整栈落盘");
    }
}
