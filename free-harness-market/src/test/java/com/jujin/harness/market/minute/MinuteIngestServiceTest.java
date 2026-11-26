package com.jujin.harness.market.minute;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MinuteIngestServiceTest {

    @TempDir
    Path tmp;

    private static MinuteBar bar(String date) {
        var c = new BigDecimal("10");
        return new MinuteBar(LocalDate.parse(date), LocalTime.of(9, 35),
            c, c, c, c, 100, 0);
    }

    @Test
    void ingestStoresFetchedWindow() throws Exception {
        MinuteSource src = (code, period, count) -> List.of(bar("2026-11-24"), bar("2026-11-25"));
        var svc = new MinuteIngestService(src, new MinuteStore(tmp));

        var r = svc.ingest("600519", MinutePeriod.M5, 640);

        assertEquals("600519", r.code());
        assertEquals("m5", r.period());
        assertEquals(2, r.bars());
        assertEquals(2, r.days());
        assertEquals(LocalDate.of(2026, 11, 24), r.first());
        assertEquals(LocalDate.of(2026, 11, 25), r.last());
        assertTrue(r.stored());
        assertEquals(2, svc.dates("600519", MinutePeriod.M5).size());
    }

    @Test
    void sourceFailurePropagatesAndStoresNothing() {
        MinuteSource src = (code, period, count) -> {
            throw new IOException("腾讯不可用");
        };
        var svc = new MinuteIngestService(src, new MinuteStore(tmp));
        assertThrows(IOException.class, () -> svc.ingest("600519", MinutePeriod.M5, 640));
        assertTrue(svc.dates("600519", MinutePeriod.M5).isEmpty());
    }

    @Test
    void emptySourceIsSuccessWithNoDays() throws Exception {
        MinuteSource src = (code, period, count) -> List.of();
        var svc = new MinuteIngestService(src, new MinuteStore(tmp));
        var r = svc.ingest("920001", MinutePeriod.M5, 640);
        assertEquals(0, r.bars());
        assertEquals(0, r.days());
        assertFalse(r.stored());
    }

    @Test
    void disabledStoreKeepsFetchedBarsUnstored() throws Exception {
        MinuteSource src = (code, period, count) -> List.of(bar("2026-11-25"));
        var svc = new MinuteIngestService(src, new MinuteStore(tmp, false));
        var r = svc.ingest("600519", MinutePeriod.M5, 640);
        assertEquals(1, r.bars());
        assertFalse(r.stored());
    }
}
