package com.jujin.harness.app.boot;

import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 后台全量补数的配置与关闭语义（docs/first-run.md §6）。 */
class BackgroundBackfillServiceTest {

    private static SymbolSource symbols(Map<String, String> values) {
        return new SymbolSource() {
            @Override public String resolve(String name) { return values.get(name); }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) { return null; }
            @Override public String expand(String input) { return input; }
        };
    }

    private static BackgroundBackfillService service(SymbolSource symbols, Path stateFile) {
        return new BackgroundBackfillService(null, null, null, null, symbols, stateFile);
    }

    @Test
    void defaultsWhenUnconfigured(@TempDir Path dir) {
        var svc = service(null, dir.resolve("boot.json"));
        assertTrue(svc.enabled());
        assertEquals(90, svc.delaySeconds());
        assertEquals(5, svc.depthYears());
        assertEquals(15, svc.cooldownSeconds());
    }

    @Test
    void configOverridesAndClamps(@TempDir Path dir) {
        var svc = service(symbols(Map.of(
            BackgroundBackfillService.DELAY_KEY, "10",
            BackgroundBackfillService.DEPTH_KEY, "99",
            BackgroundBackfillService.COOLDOWN_KEY, "0")), dir.resolve("boot.json"));
        assertEquals(10, svc.delaySeconds());
        assertEquals(20, svc.depthYears(), "越界钳制到上限");
        assertEquals(1, svc.cooldownSeconds(), "越界钳制到下限");
    }

    @Test
    void disabledScheduleIsNoOp(@TempDir Path dir) {
        Path file = dir.resolve("boot.json");
        var svc = service(symbols(Map.of(BackgroundBackfillService.ENABLED_KEY, "false")), file);
        assertFalse(svc.enabled());
        svc.schedule();
        assertFalse(Files.exists(file), "关闭时不得写状态或起线程");
    }

    @Test
    void clampIntParsing() {
        assertEquals(5, BackgroundBackfillService.clampInt(null, 5, 1, 10));
        assertEquals(5, BackgroundBackfillService.clampInt(" ", 5, 1, 10));
        assertEquals(5, BackgroundBackfillService.clampInt("abc", 5, 1, 10));
        assertEquals(1, BackgroundBackfillService.clampInt("0", 5, 1, 10));
        assertEquals(10, BackgroundBackfillService.clampInt("11", 5, 1, 10));
        assertEquals(7, BackgroundBackfillService.clampInt("7", 5, 1, 10));
    }
}
