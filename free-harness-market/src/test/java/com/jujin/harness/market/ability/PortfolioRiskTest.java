package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.IndexKLineStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** portfolio_risk：权重/集中度/行业暴露/波动与回撤（注入取数口，不联网）。 */
class PortfolioRiskTest {

    private static ToolDef tool(PortfolioAbility a) {
        return a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("portfolio_risk")).findFirst().orElseThrow();
    }

    private static KLineBar bar(String date, double close) {
        return new IndexKLineStore.Bar(LocalDate.parse(date), BigDecimal.valueOf(close),
            BigDecimal.valueOf(close), BigDecimal.valueOf(close), BigDecimal.valueOf(close), 100);
    }

    @Test
    void computesWeightsConcentrationAndIndustry() throws Exception {
        var lots = List.of(
            new AccountStore.Lot(1, "600519", "贵州茅台", 100, new BigDecimal("1000")),
            new AccountStore.Lot(2, "000858", "五粮液", 100, new BigDecimal("100")));
        var a = PortfolioAbility.withRiskSource(new PortfolioAbility.RiskSource() {
            @Override public List<AccountStore.Lot> holdings(String account) { return lots; }
            @Override public BigDecimal cash(String account) { return new BigDecimal("100000"); }
            @Override public List<KLineBar> bars(String code, LocalDate from, LocalDate to) {
                return "600519".equals(code)
                    ? List.of(bar("2026-01-05", 1000), bar("2026-01-06", 1100), bar("2026-01-07", 1050))
                    : List.of(bar("2026-01-05", 100), bar("2026-01-06", 98), bar("2026-01-07", 101));
            }
            @Override public String industry(String code) { return "白酒"; }
        });
        var m = JsonUtils.parseObject(tool(a).execute(JsonUtils.parseObject("{}")));
        var positions = m.getArray("positions");
        assertEquals(2, positions.size());
        double w0 = positions.getObject(0).getDouble("weightPct");
        double w1 = positions.getObject(1).getDouble("weightPct");
        assertTrue(w0 > w1, "茅台市值更高");
        assertEquals(100.0, m.getObject("concentration").getDouble("top3Pct"), 0.01);
        assertEquals(100.0, m.getObject("industryExposure").getDouble("白酒"), 0.01);
        assertTrue(m.getDouble("volatility60dPct") >= 0);
        assertTrue(m.getDouble("maxDrawdown60dPct") >= 0);
    }

    @Test
    void splittingOneStockIntoBatchesDoesNotChangeRisk() throws Exception {
        var single = List.of(
            new AccountStore.Lot(1, "600519", "贵州茅台", 100, new BigDecimal("1000")),
            new AccountStore.Lot(2, "000858", "五粮液", 1000, new BigDecimal("100")));
        var split = List.of(
            new AccountStore.Lot(1, "600519", "贵州茅台", 50, new BigDecimal("500")),
            new AccountStore.Lot(2, "600519", "贵州茅台", 50, new BigDecimal("1500")),
            new AccountStore.Lot(3, "000858", "五粮液", 1000, new BigDecimal("100")));

        var a = riskAbility(single);
        var b = riskAbility(split);
        var ma = JsonUtils.parseObject(tool(a).execute(JsonUtils.parseObject("{}")));
        var mb = JsonUtils.parseObject(tool(b).execute(JsonUtils.parseObject("{}")));
        assertEquals(0.50, ma.getObject("concentration").getDouble("hhi"), 1e-9);
        assertEquals(0.50, mb.getObject("concentration").getDouble("hhi"), 1e-9);
        assertEquals(ma.getDouble("volatility60dPct"), mb.getDouble("volatility60dPct"), 1e-9);
        assertEquals(ma.getDouble("maxDrawdown60dPct"), mb.getDouble("maxDrawdown60dPct"), 1e-9);
    }

    private static PortfolioAbility riskAbility(List<AccountStore.Lot> lots) {
        return PortfolioAbility.withRiskSource(new PortfolioAbility.RiskSource() {
            @Override public List<AccountStore.Lot> holdings(String account) { return lots; }
            @Override public BigDecimal cash(String account) { return BigDecimal.ZERO; }
            @Override public List<KLineBar> bars(String code, LocalDate from, LocalDate to) {
                return "600519".equals(code)
                    ? List.of(bar("2026-01-05", 1000), bar("2026-01-06", 1100))
                    : List.of(bar("2026-01-05", 100), bar("2026-01-06", 110));
            }
            @Override public String industry(String code) { return "白酒"; }
        });
    }

    @Test
    void emptyPortfolioReportsZero() throws Exception {
        var a = PortfolioAbility.withRiskSource(new PortfolioAbility.RiskSource() {
            @Override public List<AccountStore.Lot> holdings(String account) { return List.of(); }
            @Override public BigDecimal cash(String account) { return BigDecimal.TEN; }
            @Override public List<KLineBar> bars(String code, LocalDate from, LocalDate to) { return List.of(); }
            @Override public String industry(String code) { return null; }
        });
        var m = JsonUtils.parseObject(tool(a).execute(JsonUtils.parseObject("{}")));
        assertEquals(0, m.getArray("positions").size());
        assertEquals(10.0, m.getDouble("totalValue"), 1e-9);
    }
}
