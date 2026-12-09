package com.jujin.harness.app.profile;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 画像能力：读取 + 对话式保存（get_profile / update_profile）。 */
class ProfileAbilityTest {

    private static ToolDef tool(ProfileAbility a, String name) {
        return a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void absentSaysSetItUpWithoutGuidance() throws Exception {
        var a = ProfileAbility.withSource(u -> Optional.empty());
        var m = JsonUtils.parseObject(tool(a, "get_profile")
            .execute(JsonUtils.parseObject("{}")));
        assertEquals("none", m.getString("state"));
        assertTrue(m.getString("hint").contains("update_profile"));
        assertFalse(m.getString("hint").contains("guidance"), "不得自己发起旧画像引导写流程");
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
        var m = JsonUtils.parseObject(tool(a, "get_profile").execute(JsonUtils.parseObject("{}")));
        assertEquals("VALUE", m.getString("style"));
        assertEquals("稳健型", m.getString("riskTolerance"));
        assertEquals("长期", m.getString("horizon"));
        assertEquals(0, new BigDecimal("100").compareTo(m.getBigDecimal("totalCapitalWan")));
    }

    @Test
    void updateProfileSavesStructuredProfile() throws Exception {
        var saved = new AtomicReference<InvestorProfile>();
        var a = ProfileAbility.withSink(u -> Optional.empty(), new ProfileAbility.ProfileSink() {
            @Override public Optional<InvestorProfile> load(String userId) {
                return Optional.ofNullable(saved.get());
            }
            @Override public void save(InvestorProfile profile) { saved.set(profile); }
        });
        var args = JsonUtils.parseObject("""
            {"risk_tolerance":"稳健型","horizon":"中期","style":"趋势",
             "total_capital_wan":38,"max_single_position_wan":12.66}""");
        var out = JsonUtils.parseObject(tool(a, "update_profile").execute(args));
        assertEquals("投资画像已保存", out.getString("message"));
        assertNotNull(saved.get());
        assertEquals(InvestorProfile.RiskTolerance.BALANCED, saved.get().riskTolerance());
        assertEquals(InvestorProfile.InvestmentHorizon.MEDIUM_TERM, saved.get().horizon());
        assertEquals(InvestorProfile.InvestmentStyle.TREND, saved.get().style());
        assertEquals(0, new BigDecimal("38").compareTo(saved.get().totalCapital()));
        assertEquals(0, new BigDecimal("12.66").compareTo(saved.get().maxSinglePosition()));
    }

    @Test
    void updateProfileRejectsMissingAndInvalidValues() throws Exception {
        var a = ProfileAbility.withSink(u -> Optional.empty(), new ProfileAbility.ProfileSink() {
            @Override public Optional<InvestorProfile> load(String userId) { return Optional.empty(); }
            @Override public void save(InvestorProfile profile) { fail("invalid profile must not save"); }
        });
        var missing = tool(a, "update_profile").executeReply(JsonUtils.parseObject("""
            {"risk_tolerance":"稳健型","horizon":"中期","style":"趋势",
             "total_capital_wan":38}"""));
        assertFalse(missing.ok());
        assertTrue(missing.text().contains("五项必填"));

        var tooLarge = tool(a, "update_profile").executeReply(JsonUtils.parseObject("""
            {"risk_tolerance":"稳健型","horizon":"中期","style":"趋势",
             "total_capital_wan":38,"max_single_position_wan":50}"""));
        assertFalse(tooLarge.ok());
        assertTrue(tooLarge.text().contains("不得超过总资金"));
    }

    @Test
    void updateProfileIsAutoAllowedButReadOnlyModeStillWinsAtRuntime() {
        var a = ProfileAbility.withSource(u -> Optional.empty());
        assertTrue(a.autoAllow("update_profile", false));
        assertFalse(a.autoAllow("other_write", false));
    }
}
