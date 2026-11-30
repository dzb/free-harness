package com.jujin.harness.app.profile;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** get_profile 从 ops 拆出后的行为（原 OpsAbilityTest 用例迁此）。 */
class ProfileAbilityTest {

    private static ToolDef tool(ProfileAbility a) {
        return a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("get_profile")).findFirst().orElseThrow();
    }

    @Test
    void absentSaysSetItUpWithoutGuidance() throws Exception {
        var a = ProfileAbility.withSource(u -> Optional.empty());
        var m = JsonUtils.parseObject(tool(a)
            .execute(JsonUtils.parseObject("{}")));
        assertEquals("none", m.getString("state"));
        assertTrue(m.getString("hint").contains("/profile"));
        assertFalse(m.getString("hint").contains("guidance"), "不得自己发起画像引导写流程");
    }

    @Test
    void presentReturnsCompactFields() throws Exception {
        var now = LocalDateTime.of(2026, 11, 20, 9, 0);
        var p = new InvestorProfile("u1",
            InvestorProfile.RiskTolerance.BALANCED,
            InvestorProfile.InvestmentHorizon.LONG_TERM,
            InvestorProfile.InvestmentStyle.VALUE,
            new BigDecimal("100"), new BigDecimal("20"), now, now);
        var a = ProfileAbility.withSource(u -> Optional.of(ProfileAbility.profileMap(p)));
        var m = JsonUtils.parseObject(tool(a).execute(JsonUtils.parseObject("{}")));
        assertEquals("VALUE", m.getString("style"));
        assertEquals("稳健型", m.getString("riskTolerance"));
        assertEquals("长期", m.getString("horizon"));
        assertEquals(0, new BigDecimal("100").compareTo(m.getBigDecimal("totalCapitalWan")));
    }
}
