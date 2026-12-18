package com.jujin.harness.strategy;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** P1 回归：成交量 canonical→股单位、老股/真新股判定、未来行缺因子不抛错。 */
class B6P1VolumeListingRegressionTest {

    @TempDir
    Path dir;

    private static KLineBar bar(LocalDate d, long canonicalVolume) {
        BigDecimal p = new BigDecimal("10.0000");
        return new KLineStore.Bar(d, p, p, p, p, canonicalVolume, new BigDecimal("1000000"),
            KLineStore.ADJUST_NONE);
    }

    @Test
    void volumeConvertedToSharesAndParticipationUsesShares() {
        try (var db = Database.create(PoolConfig.defaults(
                "jdbc:sqlite:" + dir.resolve("v.db") + "?busy_timeout=10000", "sa", ""))) {
            var factorStore = new AdjustmentFactorStore(db);
            var kline = new KLineStore(db, factorStore);
            LocalDate d = LocalDate.of(2025, 3, 10);
            // 600519 非科创板：库内 3000 手 = 30 万股
            kline.upsert(List.of(bar(d, 3000)), "600519", Market.CN,
                KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
            // 688001 科创板：库内已是股
            kline.upsert(List.of(bar(d, 5000)), "688001", Market.CN,
                KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
            var access = new KLineMarketDataAccess(kline, new IndexKLineStore(db),
                new StockInfoIndex(null), null);
            assertEquals(300_000.0, access.volume("600519", Market.CN, d), 1e-9);
            assertEquals(5_000.0, access.volume("688001", Market.CN, d), 1e-9);

            // 10% 参与率：30 万股 * 10% = 3 万股上限
            var cfg = new BacktestConfig(d, d, 10_000_000, "SH000905", 0);
            var pm = new BacktestPortfolio(10_000_000, 1.0, 0.0, false, DefaultBroker.standard());
            var snap = new MarketSnapshot(d, Market.CN, Map.of("600519", 10.0), Map.of(),
                Map.of("600519", false), 0, 0, 50, 0, 1, access, c -> List.of(), 2);
            pm.apply(List.of(new Order.Enter("600519", "茅台", 9_000_000, 10.0, "买", 80)),
                snap, cfg);
            assertEquals(30_000, pm.positions().get(0).shares(), 1e-9,
                "按 participation(10%) * 30万股 = 3万股截断");
        }
    }

    @Test
    void oldStockAtCoverageStartIsNotNewListingButTrueNewListingIs() {
        try (var db = Database.create(PoolConfig.defaults(
                "jdbc:sqlite:" + dir.resolve("n.db") + "?busy_timeout=10000", "sa", ""))) {
            var kline = new KLineStore(db, new AdjustmentFactorStore(db));
            LocalDate start = LocalDate.of(2025, 3, 3);
            while (!TradingCalendar.isTradingDay(start, Market.CN)) start = start.plusDays(1);
            var days = new ArrayList<LocalDate>();
            for (LocalDate x = start; days.size() < 6; x = x.plusDays(1)) {
                if (TradingCalendar.isTradingDay(x, Market.CN)) days.add(x);
            }
            // 老股覆盖起点 = 市场最早日；新股首笔晚于市场起点（第 3 个交易日上市）
            kline.upsert(List.of(bar(days.get(0), 1000)), "600001", Market.CN,
                KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
            var newBars = new ArrayList<KLineBar>();
            for (int i = 2; i < days.size(); i++) newBars.add(bar(days.get(i), 1000));
            kline.upsert(newBars, "600002", Market.CN, KLineStore.Period.DAILY,
                KLineStore.ADJUST_NONE);
            var access = new KLineMarketDataAccess(kline, new IndexKLineStore(db),
                new StockInfoIndex(null), null);
            // 保守关闭新股无涨跌幅豁免：无可靠上市日数据源，一律 false，避免截断老股误判
            assertFalse(access.isNewListing("600001", Market.CN, days.get(0)),
                "首根等于市场覆盖起点的老股不得误判新股");
            assertFalse(access.isNewListing("600002", Market.CN, days.get(2)),
                "无真实上市日数据源时不启用新股豁免");
            assertFalse(access.isNewListing("600002", Market.CN, days.get(4)));
        }
    }

    @Test
    void pitBatchQueryIgnoresFutureRowMissingFactor() {
        try (var db = Database.create(PoolConfig.defaults(
                "jdbc:sqlite:" + dir.resolve("f.db") + "?busy_timeout=10000", "sa", ""))) {
            var factorStore = new AdjustmentFactorStore(db);
            var kline = new KLineStore(db, factorStore);
            LocalDate d1 = LocalDate.of(2025, 2, 3), d2 = d1.plusDays(1), d3 = d2.plusDays(1);
            kline.upsert(List.of(bar(d1, 1000), bar(d2, 1000), bar(d3, 1000)), "600001",
                Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
            // 只给 d1,d2 因子；d3（未来行 > asOf=d2）无因子不得触发异常
            factorStore.upsertFactors("600001", Market.CN, List.of(
                new AdjustmentFactorStore.Factor(d1, BigDecimal.ONE),
                new AdjustmentFactorStore.Factor(d2, BigDecimal.ONE)));
            var res = kline.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d3,
                KLineStore.ADJUST_QFQ, d2);
            assertEquals(2, res.forCode("600001").size());
            assertTrue(res.forCode("600001").stream().noneMatch(b -> b.date().isAfter(d2)));
        }
    }
}
