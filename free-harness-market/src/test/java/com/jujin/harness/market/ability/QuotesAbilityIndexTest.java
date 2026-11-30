package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.store.IndexKLineStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 指数行情归位 quotes 后的行为（指数命名空间/涨跌幅）。 */
class QuotesAbilityIndexTest {

    private static ToolDef tool(QuotesAbility a, String name) {
        return a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void indexQuoteSummarizesChanges() throws Exception {
        List<KLineBar> bars = List.of(
            new IndexKLineStore.Bar(LocalDate.parse("2025-06-27"), new BigDecimal("3900"),
                new BigDecimal("3950"), new BigDecimal("3890"), new BigDecimal("3900"), 100),
            new IndexKLineStore.Bar(LocalDate.parse("2025-06-30"), new BigDecimal("3900"),
                new BigDecimal("4000"), new BigDecimal("3895"), new BigDecimal("3990"), 120));
        var a = QuotesAbility.withIndexSource((code, from, to) -> bars);
        var m = JsonUtils.parseObject(tool(a, "get_index_quote")
            .execute(JsonUtils.parseObject("{\"code\":\"000300\"}")));
        assertEquals("SH000300", m.getString("code"));
        assertEquals(3990.0, m.getDouble("close"), 1e-9);
        assertEquals(2.31, m.getDouble("changePct"), 0.01);
    }

    @Test
    void quotesFaceOwnsIndexQuote() {
        var names = QuotesAbility.withIndexSource((c, f, t) -> List.of())
            .tools(Ability.Bindings.NONE).stream().map(ToolDef::name).toList();
        assertTrue(names.contains("get_index_quote"));
        assertTrue(names.contains("get_quote"));
        assertTrue(names.contains("get_valuation_history"));
    }
}
