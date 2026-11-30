package com.jujin.harness.backtest.report;

import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 收益归因 — 组合账本的已实现盈亏 + 归因视图。 */
class BacktestAttributionTest {

    @Test
    void portfolioTracksRealizedPnlPerCode() {
        var d0 = LocalDate.parse("2026-01-05");
        var cfg = new BacktestConfig(d0, d0.plusDays(5), 1_000_000, "SH000905", 0);
        var pf = new BacktestPortfolio(1_000_000);

        pf.beginDay();
        pf.apply(List.of(new Order.Enter("600519", "贵州茅台", 0, 10.0, "建仓", 80)),
            snap(d0, 10.0), cfg);
        pf.beginDay();
        pf.apply(List.of(new Order.Exit("600519", ExitReason.TAKE_PROFIT, "止盈")),
            snap(d0.plusDays(1), 12.0), cfg);

        double realized = pf.realizedPnlByCode().getOrDefault("600519", 0.0);
        assertEquals(200.0, realized, 1e-6, "100 股 × (12-10)");
        assertTrue(pf.positions().isEmpty());
    }

    @Test
    void attributionTextShowsIdentityAndResidualWarning() {
        var a = new BacktestAttribution(
            List.of(new BacktestAttribution.Entry("600519", "贵州茅台", 200, 50, 250, 1.25)),
            200, 50, 20, 250, 20);
        var text = a.toText(5);
        assertTrue(text.contains("已实现 200.0"), text);
        assertTrue(text.contains("未实现 50.0"), text);
        assertTrue(text.contains("费用 20.0"), text);
        assertTrue(text.contains("归因残差"), "残差明显时提示可信度复核: " + text);

        var json = a.toJson();
        assertEquals(1, ((List<?>) json.get("byCode")).size());
        assertEquals(20.0, (double) json.get("feesTotal"), 1e-9);
    }

    @Test
    void emptyAttributionIsSilent() {
        assertEquals("归因: 无持仓记录", BacktestAttribution.EMPTY.toText(5));
    }

    private static MarketSnapshot snap(LocalDate date, double price) {
        return new MarketSnapshot(date, Market.CN, Map.of("600519", price),
            Map.of(), Map.of("600519", false), 0.0, 0.0, 60, 0.0, 2,
            null, c -> List.of(), MarketSnapshot.PHASE_FULL);
    }
}
