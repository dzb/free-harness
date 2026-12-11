package com.jujin.harness.app.tui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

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
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class TuiStartupTest {

    @TempDir
    Path dir;

    private String prevRuntime;
    private String prevLog;

    @AfterEach
    void restore() {
        if (prevRuntime == null) System.clearProperty("harness.runtime.dir");
        else System.setProperty("harness.runtime.dir", prevRuntime);
        if (prevLog == null) System.clearProperty("harness.log.dir");
        else System.setProperty("harness.log.dir", prevLog);
    }

    @Test
    void discoverBaseUrlReadsPortFile() throws Exception {
        prevRuntime = System.getProperty("harness.runtime.dir");
        System.setProperty("harness.runtime.dir", dir.toString());
        Files.writeString(dir.resolve("http.port"), "12345\n");

        assertEquals("http://127.0.0.1:12345", TuiStartup.discoverBaseUrl());

        Files.deleteIfExists(dir.resolve("http.port"));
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
        prevLog = System.getProperty("harness.log.dir");
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());

        assertEquals(1, TuiStartup.reportFatal(new RuntimeException("boom")), "普通致命错误 exit 1");
        assertEquals(2, TuiStartup.reportFatal(
            new TuiStartup.TerminalUnavailable("no terminal", null)), "终端不可用 exit 2");
        assertTrue(Files.exists(dir.resolve("logs").resolve("tui-error.log")), "完整栈落盘");
    }
}
