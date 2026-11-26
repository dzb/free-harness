package com.jujin.harness.market.minute;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MinuteStoreTest {

    @TempDir
    Path tmp;

    private static MinuteBar bar(String date, int hour, int min, String close, long vol) {
        var c = new BigDecimal(close);
        return new MinuteBar(LocalDate.parse(date), LocalTime.of(hour, min),
            c, c.add(BigDecimal.ONE), c.subtract(BigDecimal.ONE), c, vol, 0.01);
    }

    @Test
    void saveThenLoadRoundTripsInTimeOrder() {
        var store = new MinuteStore(tmp);
        int days = store.save("600519", MinutePeriod.M5, List.of(
            bar("2026-11-25", 15, 0, "10.00", 200),
            bar("2026-11-25", 9, 35, "9.90", 100)));

        assertEquals(1, days);
        var loaded = store.load("600519", MinutePeriod.M5, LocalDate.of(2026, 11, 25));
        assertEquals(2, loaded.size());
        assertEquals(LocalTime.of(9, 35), loaded.get(0).time());
        assertEquals(LocalTime.of(15, 0), loaded.get(1).time());
        assertEquals(200L, loaded.get(1).volume());
    }

    @Test
    void resaveMergesByMinuteInsteadOfTruncating() {
        var store = new MinuteStore(tmp);
        store.save("600519", MinutePeriod.M5, List.of(
            bar("2026-11-25", 9, 35, "9.90", 100),
            bar("2026-11-25", 9, 40, "9.95", 120)));
        store.save("600519", MinutePeriod.M5, List.of(
            bar("2026-11-25", 9, 40, "9.97", 130),
            bar("2026-11-25", 9, 45, "10.00", 140)));

        var loaded = store.load("600519", MinutePeriod.M5, LocalDate.of(2026, 11, 25));
        assertEquals(3, loaded.size());
        // 同分钟：新数据覆盖旧数据
        assertEquals(0, loaded.get(1).close().compareTo(new BigDecimal("9.97")));
        assertEquals(130L, loaded.get(1).volume());
    }

    @Test
    void datesListsSavedTradingDaysAscending() {
        var store = new MinuteStore(tmp);
        store.save("000001", MinutePeriod.M15, List.of(
            bar("2026-11-24", 10, 0, "10.0", 1),
            bar("2026-11-25", 10, 0, "10.1", 1)));
        assertEquals(List.of(LocalDate.of(2026, 11, 24), LocalDate.of(2026, 11, 25)),
            store.dates("000001", MinutePeriod.M15));
    }

    @Test
    void corruptFileIsDeletedAndTreatedAsMissing() throws Exception {
        var store = new MinuteStore(tmp);
        store.save("600519", MinutePeriod.M5, List.of(bar("2026-11-25", 9, 35, "9.9", 1)));
        Path f = store.file("600519", MinutePeriod.M5, LocalDate.of(2026, 11, 25));
        Files.writeString(f, "not gzip");

        assertTrue(store.load("600519", MinutePeriod.M5, LocalDate.of(2026, 11, 25)).isEmpty());
        assertFalse(Files.exists(f), "坏文件应被删除，避免一直回退");
    }

    @Test
    void disabledStoreDoesNothing() {
        var store = new MinuteStore(tmp, false);
        assertEquals(0, store.save("600519", MinutePeriod.M5,
            List.of(bar("2026-11-25", 9, 35, "9.9", 1))));
        assertTrue(store.load("600519", MinutePeriod.M5, LocalDate.of(2026, 11, 25)).isEmpty());
        assertTrue(store.dates("600519", MinutePeriod.M5).isEmpty());
        assertFalse(Files.exists(tmp.resolve("m5")), "禁用时不应建目录");
    }

    @Test
    void periodAndCodeAreIsolated() {
        var store = new MinuteStore(tmp);
        store.save("600519", MinutePeriod.M5, List.of(bar("2026-11-25", 9, 35, "9.9", 1)));
        assertTrue(store.load("600519", MinutePeriod.M15, LocalDate.of(2026, 11, 25)).isEmpty());
        assertTrue(store.load("000001", MinutePeriod.M5, LocalDate.of(2026, 11, 25)).isEmpty());
    }
}
