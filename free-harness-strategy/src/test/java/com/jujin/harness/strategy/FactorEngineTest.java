package com.jujin.harness.strategy;

import com.jujin.harness.market.KLineBar;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FactorEngineTest {

    /** 最小 K 线桩（roadmap 只用 date/open/high/low/close/volume）。 */
    record Bar(LocalDate date, BigDecimal open, BigDecimal high,
               BigDecimal low, BigDecimal close, long volume) implements KLineBar {}

    /** n 根线性上涨 K 线，末 spikeBars 根放量（其余 baseVol）。 */
    private static List<KLineBar> risingBars(int n, double from, double to,
                                             long baseVol, long spikeVol, int spikeBars) {
        var bars = new ArrayList<KLineBar>();
        for (int i = 0; i < n; i++) {
            double c = from + (to - from) * i / (n - 1);
            long v = i >= n - spikeBars ? spikeVol : baseVol;
            bars.add(new Bar(LocalDate.of(2025, 1, 1).plusDays(i),
                BigDecimal.valueOf(c), BigDecimal.valueOf(c * 1.01),
                BigDecimal.valueOf(c * 0.99), BigDecimal.valueOf(c), v));
        }
        return bars;
    }

    @Test
    void latestLossUsesNewestReportDate() {
        var oldLoss = "{\"reportDate\":\"2024-09-30\",\"netProfit\":-1}";
        var latestProfit = "{\"reportDate\":\"2024-12-31\",\"netProfit\":1}";
        assertFalse(FactorEngine.latestHasLoss(List.of(oldLoss, latestProfit)));
        var latestLoss = "{\"reportDate\":\"2024-12-31\",\"netProfit\":-1}";
        var oldProfit = "{\"reportDate\":\"2024-09-30\",\"netProfit\":1}";
        assertTrue(FactorEngine.latestHasLoss(List.of(latestLoss, oldProfit)));
    }

    @Test
    void growthRequiresExactPriorYearQuarter() {
        var engine = new FactorEngine(null, null, null, null, null, null);
        var stock = com.jujin.harness.market.StockIdentity.of("600519",
            com.jujin.harness.market.Market.CN);
        var bars = risingBars(120, 10, 12, 1000, 1000, 0);
        var asOf = LocalDate.of(2025, 6, 1);
        String q1_2025 = "{\"reportDate\":\"2025-03-31\",\"eps\":121,\"revenue\":121}";
        String q1_2024 = "{\"reportDate\":\"2024-03-31\",\"eps\":100,\"revenue\":100}";
        String q1_2023 = "{\"reportDate\":\"2023-03-31\",\"eps\":80,\"revenue\":80}";

        var withPrior = engine.computeStable(stock, asOf, bars, List.of(q1_2024, q1_2025));
        assertTrue(withPrior.containsKey(Factor.EPS_GROWTH), "有上年同期应计算 EPS 同比");
        assertTrue(withPrior.containsKey(Factor.REV_GROWTH), "有上年同期应计算营收同比");

        var missingPrior = engine.computeStable(stock, asOf, bars, List.of(q1_2023, q1_2025));
        assertFalse(missingPrior.containsKey(Factor.EPS_GROWTH),
            "缺 2024Q1 时不能用 2023Q1 冒充一年同比");
        assertFalse(missingPrior.containsKey(Factor.REV_GROWTH),
            "缺 2024Q1 时不能用 2023Q1 冒充一年同比");
        var diag = engine.growthDiagnostic(List.of(q1_2023, q1_2025));
        assertFalse(diag.computed());
        assertEquals("缺少上年同一报告期", diag.reason());
    }

    @Test
    void dividendEventCacheCanBeInvalidatedAfterImport(@TempDir java.nio.file.Path dir) {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("events2.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var events = new com.jujin.harness.market.store.CorporateEventStore(db);
            var engine = new FactorEngine(null, null, null, null, null, null, events);
            var stock = com.jujin.harness.market.StockIdentity.of("600519",
                com.jujin.harness.market.Market.CN);
            var bars = risingBars(120, 30, 40, 1000, 1000, 0);
            String fy = fund("2024-12-31", 40e8, 4e8, 4);
            var before = engine.computeStable(stock, LocalDate.of(2025, 8, 1), bars, List.of(fy));
            assertEquals(60.0, before.get(Factor.DIVIDEND), 1e-9,
                "无事件源时仍用 TTM EPS×30% 代理");

            events.upsertEvents("600519", com.jujin.harness.market.Market.CN,
                List.of(new com.jujin.harness.market.store.CorporateEventStore.CorporateEvent(
                    LocalDate.of(2025, 6, 1), new BigDecimal("4"), BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, "test")));
            engine.invalidateDividendCache();
            var after = engine.computeStable(stock, LocalDate.of(2025, 8, 1), bars, List.of(fy));
            assertEquals(100.0, after.get(Factor.DIVIDEND), 1e-9,
                "事件导入并失效缓存后应改用实际分红");
        } finally {
            db.close();
        }
    }

    @Test
    void valueClassRejectReasonSeparatesMissingAndOutOfRange() {
        var missing = new java.util.EnumMap<Factor, Double>(Factor.class);
        assertEquals(GateRules.ValueClassReject.MISSING_VALUATION,
            GateRules.valueClassRejectReason(StockFactors.of(missing)));

        var expensive = new java.util.EnumMap<Factor, Double>(Factor.class);
        expensive.put(Factor.PE, 80.0);
        expensive.put(Factor.PB, 80.0);
        expensive.put(Factor.DIVIDEND, 60.0);
        assertEquals(GateRules.ValueClassReject.NOT_CHEAP,
            GateRules.valueClassRejectReason(StockFactors.of(expensive)));

        var noDividend = new java.util.EnumMap<Factor, Double>(Factor.class);
        noDividend.put(Factor.PE, 10.0);
        noDividend.put(Factor.PB, 10.0);
        assertEquals(GateRules.ValueClassReject.MISSING_DIVIDEND,
            GateRules.valueClassRejectReason(StockFactors.of(noDividend)));
    }

    @Test
    void actualCashDividendOverridesEpsProxy(@TempDir java.nio.file.Path dir) {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("events.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var events = new com.jujin.harness.market.store.CorporateEventStore(db);
            events.upsertEvents("600519", com.jujin.harness.market.Market.CN,
                List.of(new com.jujin.harness.market.store.CorporateEventStore.CorporateEvent(
                    LocalDate.of(2025, 6, 1), new BigDecimal("4"), BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, "test")));
            var engine = new FactorEngine(null, null, null, null, null, null, events);
            var stock = com.jujin.harness.market.StockIdentity.of("600519",
                com.jujin.harness.market.Market.CN);
            var bars = risingBars(120, 30, 40, 1000, 1000, 0);
            String fy = fund("2024-12-31", 40e8, 4e8, 4);
            var f = engine.computeStable(stock, LocalDate.of(2025, 8, 1), bars, List.of(fy));
            // 实际每股派息 4 元 / 股价 40 = 10% → 股息强度满分
            assertEquals(100.0, f.get(Factor.DIVIDEND), 1e-9);
        } finally {
            db.close();
        }
    }

    @Test
    void psAndDividendUseTrailingTwelveMonthsAcrossReportPeriods() {
        var engine = new FactorEngine(null, null, null, null, null, null);
        var stock = com.jujin.harness.market.StockIdentity.of("600519",
            com.jujin.harness.market.Market.CN);
        // 稳定公司：年营收 40 亿、年净利 4 亿、年 EPS 4；季报分别为 10 亿/1 亿/1
        var bars = risingBars(120, 30, 40, 1000, 1000, 0);
        String fy2023 = fund("2023-12-31", 40e8, 4e8, 4);
        String q1_2024 = fund("2024-03-31", 10e8, 1e8, 1);
        String fy2024 = fund("2024-12-31", 40e8, 4e8, 4);
        String q1_2025 = fund("2025-03-31", 10e8, 1e8, 1);
        var asOf = LocalDate.of(2025, 6, 1);

        var annual = engine.computeStable(stock, asOf, bars,
            List.of(fy2023, q1_2024, fy2024));
        var quarter = engine.computeStable(stock, asOf, bars,
            List.of(fy2023, q1_2024, fy2024, q1_2025));

        assertTrue(annual.containsKey(Factor.PS));
        assertTrue(quarter.containsKey(Factor.PS));
        assertEquals(annual.get(Factor.PS), quarter.get(Factor.PS), 1e-9,
            "换季报不应改变 TTM 市销率强度");
        assertEquals(annual.get(Factor.DIVIDEND), quarter.get(Factor.DIVIDEND), 1e-9,
            "换季报不应改变 TTM 股息代理强度");
    }

    private static String fund(String reportDate, double revenue, double netProfit, double eps) {
        return "{\"reportDate\":\"" + reportDate + "\","
            + "\"revenue\":" + revenue + ",\"netProfit\":" + netProfit
            + ",\"eps\":" + eps + ",\"bps\":20,\"roe\":20,"
            + "\"totalEquity\":4000000000}";
    }

    @Test
    void assetScaleUsesMarketPriceNotBookEquity() {
        var engine = new FactorEngine(null, null, null, null, null, null);
        var stock = com.jujin.harness.market.StockIdentity.of("600519",
            com.jujin.harness.market.Market.CN);
        String fy = fund("2024-12-31", 40e8, 4e8, 4); // 估算股本 1 亿股
        var asOf = LocalDate.of(2025, 6, 1);
        var low = engine.computeStable(stock, asOf, risingBars(120, 10, 10, 1000, 1000, 0),
            List.of(fy));
        var high = engine.computeStable(stock, asOf, risingBars(120, 100, 100, 1000, 1000, 0),
            List.of(fy));
        assertTrue(high.get(Factor.ASSET_SCALE) > low.get(Factor.ASSET_SCALE),
            "同样股本/BPS 下，股价十倍应得到更大的市值规模因子");
    }

    @Test
    void distributionTopBeatsMainRally() {
        // 极高位(position≈0.99)+巨量(volRatio≈1.8)+60日大涨 → 出货 0, 不能是主升 80
        // （主升条件是出货条件的子集，放后则出货分支永不可达）
        var bars = risingBars(100, 10, 30, 1000, 3000, 20);
        assertEquals(0, FactorEngine.roadmapStage(bars, 0.95), 1e-9);
    }

    @Test
    void mainRallyStillDetected() {
        // 高位+温和放量(volRatio≈1.46<1.5)+上涨 → 主升 80 不变
        var bars = risingBars(100, 10, 30, 1000, 1900, 20);
        assertEquals(80, FactorEngine.roadmapStage(bars, 0.90), 1e-9);
    }

    @Test
    void aiguStructureFactorsMirrorProfitAndOverhead() {
        // 单边上涨：人人获利（P 高），头顶没有套牢盘
        var up = FactorEngine.aiguStructure(risingBars(140, 10, 20, 1000, 1000, 0));
        assertTrue(up.get(Factor.CHIP_PROFIT) > 85,
            "上涨末端 P 应接近 1，实际 " + up.get(Factor.CHIP_PROFIT));
        assertTrue(up.get(Factor.OVERHEAD_PRESSURE) < 20,
            "上涨末端上方套牢压力应很小，实际 " + up.get(Factor.OVERHEAD_PRESSURE));

        // 近期小幅回落：套牢盘就在头顶 10% 内 → 压力高
        var near = new ArrayList<KLineBar>();
        for (int i = 0; i < 120; i++) near.add(new Bar(
            LocalDate.of(2025, 1, 1).plusDays(i), BigDecimal.valueOf(11),
            BigDecimal.valueOf(11.1), BigDecimal.valueOf(10.9), BigDecimal.valueOf(11), 1000));
        for (int i = 0; i < 20; i++) near.add(new Bar(
            LocalDate.of(2025, 5, 2).plusDays(i), BigDecimal.valueOf(10),
            BigDecimal.valueOf(10.1), BigDecimal.valueOf(9.9), BigDecimal.valueOf(10), 1000));
        var nearF = FactorEngine.aiguStructure(near);
        assertTrue(nearF.get(Factor.CHIP_PROFIT) < 20,
            "回落末端 P 应接近 0，实际 " + nearF.get(Factor.CHIP_PROFIT));
        assertTrue(nearF.get(Factor.OVERHEAD_PRESSURE) > 40,
            "头顶 10% 内的套牢盘应形成高压力，实际 " + nearF.get(Factor.OVERHEAD_PRESSURE));

        // 从 20 跌到 10：套牢盘在 100% 之外 → 近距离压力应显著更低（证明两因子不共线）
        var far = FactorEngine.aiguStructure(risingBars(140, 20, 10, 1000, 1000, 0));
        assertTrue(far.get(Factor.OVERHEAD_PRESSURE) < 20,
            "远处套牢盘不应算近距离压力，实际 " + far.get(Factor.OVERHEAD_PRESSURE));
    }
}
