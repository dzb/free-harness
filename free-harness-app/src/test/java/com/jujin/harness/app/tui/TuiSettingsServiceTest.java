package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** TUI 偏好持久化：默认折叠、写回 pretty JSON / TOML、跨实例记住。 */
class TuiSettingsServiceTest {

    @Test
    void defaultsToCollapsedWhenNoConfig(@TempDir Path dir) {
        assertFalse(new TuiSettingsService(dir).traceExpanded());
    }

    @Test
    void themeDefaultsToOpencodeAndPersists(@TempDir Path dir) throws Exception {
        var settings = new TuiSettingsService(dir);
        assertEquals("opencode", settings.theme());
        settings.setTheme("classic");
        assertEquals("classic", new TuiSettingsService(dir).theme());
        settings.setTheme("midnight");
        assertEquals("midnight", new TuiSettingsService(dir).theme());
        assertTrue(Files.readString(dir.resolve("config.json")).contains("TUI_THEME"));
        assertThrows(IllegalArgumentException.class, () -> settings.setTheme("unknown"));
    }

    @Test
    void activeAccountDefaultsToDefaultAndPersists(@TempDir Path dir) throws Exception {
        var settings = new TuiSettingsService(dir);
        assertEquals("default", settings.activeAccount());
        settings.setActiveAccount("B");
        assertEquals("B", new TuiSettingsService(dir).activeAccount());
        assertTrue(Files.readString(dir.resolve("config.json")).contains("TUI_ACTIVE_ACCOUNT"));
    }

    @Test
    void persistsInPrettyJsonAndIsRemembered(@TempDir Path dir) throws Exception {
        var settings = new TuiSettingsService(dir);
        settings.setTraceExpanded(true);

        String body = Files.readString(dir.resolve("config.json"));
        assertTrue(body.contains("\"TUI_TRACE_EXPANDED\""), body);
        assertTrue(body.contains("\n  "), "配置必须 pretty: " + body);
        assertTrue(new TuiSettingsService(dir).traceExpanded(), "新实例应记住");

        settings.setTraceExpanded(false);
        assertFalse(new TuiSettingsService(dir).traceExpanded());
    }

    @Test
    void followsActiveTomlFormat(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("config.toml"), "LLM_API_KEY = \"sk-x\"\n");
        var settings = new TuiSettingsService(dir);
        settings.setTraceExpanded(true);

        String body = Files.readString(dir.resolve("config.toml"));
        assertTrue(body.contains("TUI_TRACE_EXPANDED = true"), body);
        assertTrue(body.contains("LLM_API_KEY"), "合并写回保留其它键");
        assertTrue(new TuiSettingsService(dir).traceExpanded());
    }
}
