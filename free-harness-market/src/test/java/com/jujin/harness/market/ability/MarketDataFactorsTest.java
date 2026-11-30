package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** audit_price_factors 并入 market-data 后的行为（原 OpsAbilityTest 用例迁此）。 */
class MarketDataFactorsTest {

    private static ToolDef tool(MarketDataAbility a) {
        return a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("audit_price_factors")).findFirst().orElseThrow();
    }

    @Test
    void reportAndMissing() throws Exception {
        var summary = new LinkedHashMap<String, Object>();
        summary.put("code", "600519");
        summary.put("factorVersion", 3);
        summary.put("factorGap", true);
        var a = MarketDataAbility.withFactorSource(c ->
            "600519".equals(c) ? Optional.of(summary) : Optional.empty());
        var m = JsonUtils.parseObject(tool(a).execute(JsonUtils.parseObject("{\"code\":\"600519\"}")));
        assertEquals(3, m.getInt("factorVersion").intValue());
        assertEquals(true, m.getBoolean("factorGap"));
        assertTrue(tool(a).execute(JsonUtils.parseObject("{\"code\":\"000001\"}"))
            .contains("没有因子覆盖记录"));
    }

    @Test
    void signalsViaInjectedSource() throws Exception {
        var a = MarketDataAbility.withSignalSource((c, d) -> "龙虎榜: " + c + " 最近" + d + "日");
        var out = a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("get_signals")).findFirst().orElseThrow()
            .execute(JsonUtils.parseObject("{\"code\":\"600519\",\"days\":5}"));
        assertTrue(out.contains("600519"));
        assertTrue(out.contains("最近5日"));
    }
}
