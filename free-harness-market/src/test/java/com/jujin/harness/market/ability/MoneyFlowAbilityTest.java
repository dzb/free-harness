package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.client.MarginClient.MarketPoint;
import com.jujin.harness.market.client.MarginClient.StockPoint;
import com.jujin.harness.market.client.NorthboundClient.ActiveStock;
import com.jujin.harness.market.client.NorthboundClient.Snapshot;
import com.jujin.harness.market.client.NorthboundClient.Turnover;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 资金面工具：两融余额/净买入、北向成交额与“净流入不可用”的口径。 */
class MoneyFlowAbilityTest {

    private static final LocalDate D1 = LocalDate.of(2026, 11, 28);
    private static final LocalDate D2 = LocalDate.of(2026, 12, 1);

    private static MarketPoint market(LocalDate d, double balance, double net) {
        return new MarketPoint(d, balance, net + 100, 100, net,
            balance * 0.014, balance * 1.014, 2.45, 9e12, "test");
    }

    @Test
    void marketMarginComputesChangesAndHistory() throws Exception {
        var margin = new MoneyFlowAbility.MarginSource() {
            @Override public List<MarketPoint> marketHistory(int limit) {
                return List.of(market(D2, 21870e8, 155e8), market(D1, 21715e8, 572e8));
            }
            @Override public List<StockPoint> stockHistory(String code, int limit) { return List.of(); }
        };
        var a = MoneyFlowAbility.withSources(margin, null);
        var tool = a.tools(Ability.Bindings.NONE).get(0);
        assertEquals("get_margin_data", tool.name());

        var m = JsonUtils.parseObject(tool.execute(JsonUtils.parseObject("{\"periods\":2}")));
        assertEquals("eastmoney-margin", m.getString("source"));
        var latest = m.getObject("latest");
        assertEquals("2026-12-01", latest.getString("date"));
        assertEquals(21870.0, latest.getDouble("financingBalanceYi"), 1e-6);
        assertEquals(155.0, latest.getDouble("financingNetYi"), 1e-6);
        assertEquals(155.0, m.getObject("change").getDouble("d1BalanceYi"), 1e-6);
        assertEquals(727.0, m.getObject("change").getDouble("d5NetYi"), 1e-6);
        assertEquals(2, m.getArray("history").size());
    }

    @Test
    void stockMarginReturnsPerCodeDetail() throws Exception {
        var margin = new MoneyFlowAbility.MarginSource() {
            @Override public List<MarketPoint> marketHistory(int limit) { return List.of(); }
            @Override public List<StockPoint> stockHistory(String code, int limit) {
                return List.of(new StockPoint(D2, 333.5e8, 4.9e8, 3.3e8, 1.6e8,
                    0.32e8, 333.8e8, "test"));
            }
        };
        var a = MoneyFlowAbility.withSources(margin, null);
        var m = JsonUtils.parseObject(a.tools(Ability.Bindings.NONE).get(0)
            .execute(JsonUtils.parseObject("{\"code\":\"601318\"}")));
        assertEquals("601318", m.getString("code"));
        assertEquals(333.5, m.getObject("latest").getDouble("financingBalanceYi"), 1e-6);
        assertEquals(1.6, m.getObject("latest").getDouble("financingNetYi"), 1e-6);
    }

    @Test
    void northboundIsTurnoverOnlyAndSaysNetUnavailable() throws Exception {
        var snap = new Snapshot(D2,
            new Turnover(D2, 2693.57, 1326.71, 1366.86, 14_186_424, "test"),
            List.of(new ActiveStock("600519", "贵州茅台", "沪股通", 17.44, 13.55, 1.2)),
            false, com.jujin.harness.market.client.NorthboundClient.NET_DISCLOSURE_NOTE, "test");
        var a = MoneyFlowAbility.withSources(null, top -> snap);
        var tool = a.tools(Ability.Bindings.NONE).get(1);
        assertEquals("get_northbound", tool.name());
        var m = JsonUtils.parseObject(tool.execute(JsonUtils.parseObject("{}")));
        assertEquals(Boolean.FALSE, m.getBoolean("netAvailable"));
        assertTrue(m.getString("note").contains("2024-08-19"));
        assertEquals(2693.57, m.getObject("turnover").getDouble("totalYi"), 1e-6);
        assertEquals(1, m.getArray("top").size());
        assertEquals("贵州茅台", m.getArray("top").getObject(0).getString("name"));
    }
}
