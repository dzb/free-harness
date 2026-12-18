package com.jujin.harness.strategy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 因子面板存储：round-trip、版本/修订/滞后隔离、损坏回退。 */
class FactorPanelStoreTest {

    private static final LocalDate DATE = LocalDate.of(2025, 1, 2);

    @TempDir
    Path tmp;

    private static FactorPanel.Row row(String code, double momentum, double profit,
                                       boolean liquid, boolean valueGate, boolean momGate) {
        var f = new EnumMap<Factor, Double>(Factor.class);
        f.put(Factor.MOMENTUM, momentum);
        f.put(Factor.CHIP_PROFIT, profit);
        return new FactorPanel.Row(code, Map.copyOf(f), liquid, false, false,
            valueGate, momGate, true, 0.123);
    }

    private static FactorPanel panel(String revision) {
        var rows = new LinkedHashMap<String, FactorPanel.Row>();
        rows.put("600519", row("600519", 62.5, 97.0, true, true, true));
        rows.put("000001", row("000001", 41.0, 12.0, false, false, true));
        return new FactorPanel(FactorPanelStore.PANEL_VERSION, 90, DATE, revision, rows);
    }

    @Test
    void roundTripPreservesFactorsAndGates() {
        var store = new FactorPanelStore(tmp, "r1", true);
        store.save(panel("r1"));

        assertTrue(store.exists(DATE, 90, ""), "保存后完成标记应允许轻量命中");
        var loaded = store.load(DATE, 90, "").orElseThrow();
        assertEquals(2, loaded.size());
        var a = loaded.rows().get("600519");
        assertNotNull(a);
        assertEquals(62.5, a.factors().get(Factor.MOMENTUM), 1e-9);
        assertEquals(97.0, a.factors().get(Factor.CHIP_PROFIT), 1e-9);
        assertTrue(a.liquid());
        assertTrue(a.valueGatePass());
        assertTrue(a.momentumGatePass());
        assertTrue(a.hasStockChg20());
        assertEquals(0.123, a.stockChg20(), 1e-9);

        var b = loaded.rows().get("000001");
        assertFalse(b.liquid());
        assertFalse(b.valueGatePass());
    }

    @Test
    void lightweightExistsRejectsMissingOrStaleMarker() throws Exception {
        var store = new FactorPanelStore(tmp, "r1", true);
        store.save(panel("r1"));
        assertTrue(store.exists(DATE, 90, ""));

        Path f = store.file(DATE, 90);
        Path marker = f.resolveSibling(f.getFileName() + ".ok");
        Files.delete(marker);
        assertFalse(store.exists(DATE, 90, ""), "缺少完成标记不能算命中");

        store.save(panel("r1"));
        Files.writeString(f, "x", java.nio.file.StandardOpenOption.APPEND);
        assertFalse(store.exists(DATE, 90, ""), "文件大小变化应视为未命中");

        store.save(panel("r1"));
        byte[] bytes = Files.readAllBytes(f);
        bytes[0] ^= 1; // 同尺寸内容损坏
        Files.write(f, bytes);
        assertFalse(store.exists(DATE, 90, ""), "同尺寸损坏必须由摘要识别");
    }

    @Test
    void growthReasonRoundTripsInPanel() {
        var rows = new LinkedHashMap<String, FactorPanel.Row>();
        rows.put("600519", new FactorPanel.Row("600519",
            Map.of(Factor.MOMENTUM, 50.0), true, false, false, true, true,
            true, 0.1, DATE.minusDays(20), "缺少上年同一报告期"));
        var store = new FactorPanelStore(tmp, "r1", true);
        store.save(new FactorPanel(FactorPanelStore.PANEL_VERSION, 90, DATE, "r1", rows));
        assertEquals("缺少上年同一报告期",
            store.load(DATE, 90, "").orElseThrow().rows().get("600519").growthReason());
    }

    @Test
    void revisionMismatchIsMiss() {
        new FactorPanelStore(tmp, "r1", true).save(panel("r1"));
        var other = new FactorPanelStore(tmp, "r2", true);
        assertTrue(other.load(DATE, 90, "").isEmpty());
    }

    @Test
    void lagMismatchIsMiss() {
        new FactorPanelStore(tmp, "r1", true).save(panel("r1"));
        var store = new FactorPanelStore(tmp, "r1", true);
        assertTrue(store.load(DATE, 91, "").isEmpty());
    }

    @Test
    void disabledStoreNeverReadsOrWrites() {
        var store = new FactorPanelStore(tmp, "r1", false);
        store.save(panel("r1"));
        assertFalse(Files.exists(store.file(DATE, 90)));
        assertTrue(store.load(DATE, 90, "").isEmpty());
    }

    @Test
    void corruptFileFallsBackAndIsDeleted() throws Exception {
        var store = new FactorPanelStore(tmp, "r1", true);
        store.save(panel("r1"));
        Files.writeString(store.file(DATE, 90), "not-gzip");
        assertTrue(store.load(DATE, 90, "").isEmpty());
        assertFalse(Files.exists(store.file(DATE, 90)), "损坏文件应删除以便重建");
    }

    @Test
    void missingFileIsMiss() {
        assertTrue(new FactorPanelStore(tmp, "r1", true).load(DATE, 90, "").isEmpty());
    }

    // ── 清理（默认开启后的运维底线） ──

    @Test
    void cleanupRemovesOldVersionsAndRevisions() throws Exception {
        var store = new FactorPanelStore(tmp, "r2", true);
        Path oldVer = tmp.resolve("v0/lag90/r1/2025-01-02.jsonl.gz");
        Files.createDirectories(oldVer.getParent());
        Files.writeString(oldVer, "x");
        Path oldRev = tmp.resolve(FactorPanelStore.PANEL_VERSION + "/lag90/r1/2025-01-02.jsonl.gz");
        Files.createDirectories(oldRev.getParent());
        Files.writeString(oldRev, "x");
        store.save(panel("r2"));
        Path keep = store.file(DATE, 90);
        assertTrue(Files.exists(keep));

        var stats = store.cleanup(0);
        assertFalse(Files.exists(tmp.resolve("v0")), "旧公式版本应删除");
        assertFalse(Files.exists(tmp.resolve(FactorPanelStore.PANEL_VERSION + "/lag90/r1")), "旧修订应删除");
        assertTrue(Files.exists(keep), "当前修订必须保留");
        assertTrue(((Number) stats.get("removedDirs")).intValue() >= 2,
            "至少删除版本目录 + 修订目录: " + stats);
    }

    @Test
    void cleanupEnforcesMaxBytesOldestFirst() throws Exception {
        var store = new FactorPanelStore(tmp, "r1", true);
        for (int i = 1; i <= 5; i++) {
            Path f = store.file(LocalDate.of(2025, 1, i), 90);
            Files.createDirectories(f.getParent());
            Files.write(f, new byte[100]);
        }
        long budget = 250;
        var stats = store.cleanup(budget);
        long kept;
        try (var s = Files.list(tmp.resolve(FactorPanelStore.PANEL_VERSION + "/lag90/r1"))) {
            kept = s.mapToLong(p -> p.toFile().length()).sum();
        }
        assertTrue(kept <= budget, "应裁剪到上限内，实际 " + kept);
        assertFalse(Files.exists(store.file(LocalDate.of(2025, 1, 1), 90)), "最旧日期先删");
        assertTrue(Files.exists(store.file(LocalDate.of(2025, 1, 5), 90)), "最新日期保留");
        assertTrue(((Number) stats.get("prunedDates")).intValue() >= 3, stats.toString());
    }

    @Test
    void cleanupSkippedWhenBusy() throws Exception {
        var store = new FactorPanelStore(tmp, "r1", true);
        store.save(panel("r1"));
        Path f = store.file(DATE, 90);
        assertTrue(com.jujin.harness.kernel.DbActivityGuard.beginCollection());
        try {
            var stats = store.cleanup(0);
            assertEquals("回测/采集运行中", stats.get("skipped"));
            assertTrue(Files.exists(f), "忙碌时不得删除任何文件");
        } finally {
            com.jujin.harness.kernel.DbActivityGuard.endCollection();
        }
    }

    @Test
    void disabledStoreCleanupIsNoOp() throws Exception {
        var store = new FactorPanelStore(tmp, "r1", false);
        Path f = tmp.resolve(FactorPanelStore.PANEL_VERSION + "/lag90/r1/2025-01-02.jsonl.gz");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "x");
        var stats = store.cleanup(0);
        assertEquals(false, stats.get("enabled"));
        assertTrue(Files.exists(f));
    }
}
