package com.jujin.harness.market.collector;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KLineStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** qfq→raw 切换必须先生成因子、后删三周期；失败时不得删除存量。 */
class KLineIngestServiceTest {

    private static Database db;
    private static KLineStore store;

    @BeforeAll
    static void setUp() {
        String url = "jdbc:sqlite:" + Path.of(System.getProperty("java.io.tmpdir"),
            "ingest-" + System.nanoTime() + ".db") + "?busy_timeout=10000";
        db = Database.create(PoolConfig.defaults(url, "sa", ""));
        store = new KLineStore(db, new AdjustmentFactorStore(db));
    }

    @AfterAll
    static void tearDown() {
        db.close();
    }

    private static KLineStore.Bar bar(LocalDate d, double price, String adjust) {
        var p = BigDecimal.valueOf(price);
        // 600519 canonical volume 单位是手：1000 手 = 100,000 股，成交额按股数×价格。
        return new KLineStore.Bar(d, p, p, p, p, 1000L,
            p.multiply(BigDecimal.valueOf(100_000)), adjust);
    }

    private static List<KLineBar> series(LocalDate start, int days, double price, String adjust) {
        var out = new ArrayList<KLineBar>(days);
        for (int i = 0; i < days; i++) out.add(bar(start.plusDays(i), price + i * 0.01, adjust));
        return out;
    }

    private static final class Sink implements KLineIngestService.FactorSink {
        List<AdjustmentFactorStore.Factor> ratios = List.of();
        List<KLineBar> synced = List.of();

        @Override public void upsertRatioFactors(String code, List<AdjustmentFactorStore.Factor> factors) {
            ratios = factors;
        }

        @Override public void syncMissing(String code, List<KLineBar> rawBars) {
            synced = rawBars;
        }
    }

    @Test
    void qfqSwitchGeneratesFactorsAndRebuildsPeriods() {
        String code = "600519";
        var qfq = series(LocalDate.of(2024, 1, 1), 40, 20, KLineStore.ADJUST_QFQ);
        store.upsert(qfq, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        store.upsert(List.of(bar(LocalDate.of(2024, 1, 5), 20, KLineStore.ADJUST_QFQ)),
            code, Market.CN, KLineStore.Period.WEEKLY);
        store.upsert(List.of(bar(LocalDate.of(2024, 1, 1), 20, KLineStore.ADJUST_QFQ)),
            code, Market.CN, KLineStore.Period.MONTHLY);

        var raw = series(LocalDate.of(2024, 1, 1), 40, 10, KLineStore.ADJUST_NONE);
        var sink = new Sink();
        int written = new KLineIngestService(store, sink)
            .ingestRaw(code, raw, KLineIngestService.Options.backfill());

        assertEquals(40, written);
        assertFalse(sink.ratios.isEmpty(), "切换必须先写入全史比值因子");
        assertFalse(sink.synced.isEmpty(), "提交后仍应走一次因子同步");
        assertTrue(store.count(code, Market.CN, KLineStore.Period.WEEKLY) > 0,
            "切换删除三周期后必须立即重建周线");
        assertTrue(store.count(code, Market.CN, KLineStore.Period.MONTHLY) > 0,
            "切换删除三周期后必须立即重建月线");
        var daily = store.query(code, Market.CN, LocalDate.of(2024, 1, 1),
            LocalDate.of(2024, 3, 1));
        assertEquals(KLineStore.ADJUST_NONE, daily.get(0).adjust(), "日线应为 raw");
    }

    @Test
    void factorGenerationFailureLeavesQfqRowsIntact() {
        String code = "000001";
        var qfq = series(LocalDate.of(2024, 1, 1), 20, 20, KLineStore.ADJUST_QFQ);
        store.upsert(qfq, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        // 无重叠日期 → factorsFromRatio 为空；不得先删 QFQ
        var nonOverlapping = series(LocalDate.of(2025, 1, 1), 20, 10, KLineStore.ADJUST_NONE);
        var sink = new Sink();

        assertThrows(IllegalStateException.class, () -> new KLineIngestService(store, sink)
            .ingestRaw(code, nonOverlapping, KLineIngestService.Options.backfill()));
        assertEquals(20, store.count(code, Market.CN, KLineStore.Period.DAILY),
            "因子生成失败时原 QFQ 日线必须保留");
        assertTrue(sink.ratios.isEmpty());
    }
}
