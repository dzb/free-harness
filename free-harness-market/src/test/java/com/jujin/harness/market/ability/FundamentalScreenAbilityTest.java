package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FundamentalScreenAbilityTest {

    @Test
    void toolIsExposedAndDegradesExplicitlyWithoutLocalStores() throws Exception {
        var a = new FundamentalScreenAbility(null, null, null);
        assertTrue(a.autoAllowHeavy("screen_fundamentals", true), "本地只读筛选不再逐次审批");
        ToolDef tool = a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("screen_fundamentals")).findFirst().orElseThrow();
        String out = String.valueOf(tool.execute(
            JsonUtils.parseObject("{\"peMax\":30,\"pbMax\":5}")));
        assertTrue(out.contains("不可用"), out);
    }
}
