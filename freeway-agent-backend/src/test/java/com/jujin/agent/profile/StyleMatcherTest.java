package com.jujin.agent.profile;

import com.jujin.agent.analysis.InvestStyleProfile;
import com.jujin.agent.profile.InvestorProfile.*;
import com.jujin.agent.profile.StyleMatcher.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * StyleMatcher单元测试
 */
class StyleMatcherTest {

    private StyleMatcher matcher;

    @BeforeEach
    void setUp() {
        matcher = new StyleMatcher();
    }

    @Test
    void testMatchStyleValue() {
        InvestorProfile profile = createProfile(
            RiskTolerance.CONSERVATIVE,
            InvestmentHorizon.LONG_TERM,
            InvestmentStyle.VALUE
        );

        InvestStyleProfile styleProfile = matcher.matchStyle(profile);

        assertEquals("valueContrarian", styleProfile.id());
    }

    @Test
    void testMatchStyleGrowth() {
        InvestorProfile profile = createProfile(
            RiskTolerance.AGGRESSIVE,
            InvestmentHorizon.SHORT_TERM,
            InvestmentStyle.GROWTH
        );

        InvestStyleProfile styleProfile = matcher.matchStyle(profile);

        assertEquals("garp", styleProfile.id());
    }

    @Test
    void testMatchStyleBalanced() {
        InvestorProfile profile = createProfile(
            RiskTolerance.BALANCED,
            InvestmentHorizon.MEDIUM_TERM,
            InvestmentStyle.BALANCED
        );

        InvestStyleProfile styleProfile = matcher.matchStyle(profile);

        assertEquals("momentum", styleProfile.id());
    }

    @Test
    void testMatchStyleNullProfile() {
        InvestStyleProfile styleProfile = matcher.matchStyle(null);

        // 默认返回价值投资
        assertEquals("valueContrarian", styleProfile.id());
    }

    @Test
    void testGenerateDiagnosisParamsConservative() {
        InvestorProfile profile = createProfile(
            RiskTolerance.CONSERVATIVE,
            InvestmentHorizon.LONG_TERM,
            InvestmentStyle.VALUE
        );

        DiagnosisParams params = matcher.generateDiagnosisParams(profile);

        assertEquals("valueContrarian", params.styleId());
        assertEquals(30, params.riskTolerance());
        assertTrue(params.maxPosition() >= 0.10);
        assertTrue(params.maxPosition() <= 0.40);
        assertFalse(params.conservativeMode()); // 长期不是保守模式
        assertEquals(InvestmentHorizon.LONG_TERM, params.horizon());
    }

    @Test
    void testGenerateDiagnosisParamsAggressive() {
        InvestorProfile profile = createProfile(
            RiskTolerance.AGGRESSIVE,
            InvestmentHorizon.SHORT_TERM,
            InvestmentStyle.GROWTH
        );

        DiagnosisParams params = matcher.generateDiagnosisParams(profile);

        assertEquals("garp", params.styleId());
        assertEquals(90, params.riskTolerance());
        assertTrue(params.maxPosition() > 0.10);
        assertFalse(params.conservativeMode()); // 进取型不是保守模式
    }

    @Test
    void testGenerateDiagnosisParamsConservativeMode() {
        InvestorProfile profile = createProfile(
            RiskTolerance.CONSERVATIVE,
            InvestmentHorizon.SHORT_TERM,
            InvestmentStyle.VALUE
        );

        DiagnosisParams params = matcher.generateDiagnosisParams(profile);

        assertTrue(params.conservativeMode()); // 保守+短期 = 保守模式
    }

    @Test
    void testGenerateDiagnosisParamsNullProfile() {
        DiagnosisParams params = matcher.generateDiagnosisParams(null);

        assertEquals("valueContrarian", params.styleId());
        assertEquals(30, params.riskTolerance());
        assertEquals(0.15, params.maxPosition());
        assertTrue(params.conservativeMode());
    }

    @Test
    void testRiskToleranceMapping() {
        // 保守型 -> 30
        InvestorProfile conservative = createProfile(
            RiskTolerance.CONSERVATIVE, InvestmentHorizon.LONG_TERM, InvestmentStyle.VALUE
        );
        assertEquals(30, matcher.generateDiagnosisParams(conservative).riskTolerance());

        // 稳健型 -> 60
        InvestorProfile balanced = createProfile(
            RiskTolerance.BALANCED, InvestmentHorizon.MEDIUM_TERM, InvestmentStyle.BALANCED
        );
        assertEquals(60, matcher.generateDiagnosisParams(balanced).riskTolerance());

        // 进取型 -> 90
        InvestorProfile aggressive = createProfile(
            RiskTolerance.AGGRESSIVE, InvestmentHorizon.SHORT_TERM, InvestmentStyle.GROWTH
        );
        assertEquals(90, matcher.generateDiagnosisParams(aggressive).riskTolerance());
    }

    @Test
    void testMaxPositionWithHorizon() {
        // 短期：降低20%
        InvestorProfile shortTerm = createProfile(
            RiskTolerance.BALANCED, InvestmentHorizon.SHORT_TERM, InvestmentStyle.BALANCED
        );
        double shortTermPosition = matcher.generateDiagnosisParams(shortTerm).maxPosition();

        // 中期：保持
        InvestorProfile mediumTerm = createProfile(
            RiskTolerance.BALANCED, InvestmentHorizon.MEDIUM_TERM, InvestmentStyle.BALANCED
        );
        double mediumTermPosition = matcher.generateDiagnosisParams(mediumTerm).maxPosition();

        // 长期：提高20%
        InvestorProfile longTerm = createProfile(
            RiskTolerance.BALANCED, InvestmentHorizon.LONG_TERM, InvestmentStyle.BALANCED
        );
        double longTermPosition = matcher.generateDiagnosisParams(longTerm).maxPosition();

        // 短期 < 中期 < 长期
        assertTrue(shortTermPosition < mediumTermPosition);
        assertTrue(mediumTermPosition < longTermPosition);
    }

    @Test
    void testMaxPositionBounds() {
        // 所有组合的最大仓位应该在10%-40%之间
        for (RiskTolerance risk : RiskTolerance.values()) {
            for (InvestmentHorizon horizon : InvestmentHorizon.values()) {
                for (InvestmentStyle style : InvestmentStyle.values()) {
                    InvestorProfile profile = createProfile(risk, horizon, style);
                    DiagnosisParams params = matcher.generateDiagnosisParams(profile);

                    assertTrue(params.maxPosition() >= 0.10,
                        "Min position violated for " + risk + "/" + horizon + "/" + style);
                    assertTrue(params.maxPosition() <= 0.40,
                        "Max position violated for " + risk + "/" + horizon + "/" + style);
                }
            }
        }
    }

    @Test
    void testDescribeStyleValue() {
        InvestorProfile profile = createProfile(
            RiskTolerance.CONSERVATIVE,
            InvestmentHorizon.LONG_TERM,
            InvestmentStyle.VALUE
        );

        StyleDescription desc = matcher.describeStyle(profile);

        assertEquals("valueContrarian", desc.styleId());
        assertEquals("价值投资", desc.styleName());
        assertTrue(desc.description().contains("价值投资"));
        assertTrue(desc.strengths().length > 0);
        assertTrue(desc.risks().length > 0);
        assertTrue(desc.suitableStocks().length > 0);
    }

    @Test
    void testDescribeStyleGrowth() {
        InvestorProfile profile = createProfile(
            RiskTolerance.AGGRESSIVE,
            InvestmentHorizon.SHORT_TERM,
            InvestmentStyle.GROWTH
        );

        StyleDescription desc = matcher.describeStyle(profile);

        assertEquals("garp", desc.styleId());
        assertEquals("成长投资", desc.styleName());
        assertTrue(desc.description().contains("成长投资"));
    }

    @Test
    void testDescribeStyleBalanced() {
        InvestorProfile profile = createProfile(
            RiskTolerance.BALANCED,
            InvestmentHorizon.MEDIUM_TERM,
            InvestmentStyle.BALANCED
        );

        StyleDescription desc = matcher.describeStyle(profile);

        assertEquals("momentum", desc.styleId());
        assertEquals("均衡配置", desc.styleName());
        assertTrue(desc.description().contains("均衡配置"));
    }

    @Test
    void testDescribeStyleNullProfile() {
        StyleDescription desc = matcher.describeStyle(null);

        assertEquals("valueContrarian", desc.styleId());
        assertEquals("价值投资", desc.styleName());
    }

    @Test
    void testStyleStrengths() {
        InvestorProfile valueProfile = createProfile(
            RiskTolerance.CONSERVATIVE, InvestmentHorizon.LONG_TERM, InvestmentStyle.VALUE
        );
        StyleDescription valueDesc = matcher.describeStyle(valueProfile);

        // 价值投资的优势
        String[] strengths = valueDesc.strengths();
        assertTrue(strengths.length >= 3);
        assertTrue(containsKeyword(strengths, "稳定") || containsKeyword(strengths, "风险"));

        InvestorProfile growthProfile = createProfile(
            RiskTolerance.AGGRESSIVE, InvestmentHorizon.SHORT_TERM, InvestmentStyle.GROWTH
        );
        StyleDescription growthDesc = matcher.describeStyle(growthProfile);

        // 成长投资的优势
        strengths = growthDesc.strengths();
        assertTrue(strengths.length >= 3);
        assertTrue(containsKeyword(strengths, "潜力") || containsKeyword(strengths, "趋势"));
    }

    @Test
    void testStyleRisks() {
        InvestorProfile profile = createProfile(
            RiskTolerance.AGGRESSIVE,
            InvestmentHorizon.SHORT_TERM,
            InvestmentStyle.GROWTH
        );
        StyleDescription desc = matcher.describeStyle(profile);

        String[] risks = desc.risks();
        assertTrue(risks.length >= 3);
        assertTrue(containsKeyword(risks, "波动") || containsKeyword(risks, "风险"));
    }

    @Test
    void testSuitableStockTypes() {
        // 价值投资
        InvestorProfile valueProfile = createProfile(
            RiskTolerance.CONSERVATIVE, InvestmentHorizon.LONG_TERM, InvestmentStyle.VALUE
        );
        StyleDescription valueDesc = matcher.describeStyle(valueProfile);
        assertTrue(containsKeyword(valueDesc.suitableStocks(), "PE")
            || containsKeyword(valueDesc.suitableStocks(), "分红"));

        // 成长投资
        InvestorProfile growthProfile = createProfile(
            RiskTolerance.AGGRESSIVE, InvestmentHorizon.SHORT_TERM, InvestmentStyle.GROWTH
        );
        StyleDescription growthDesc = matcher.describeStyle(growthProfile);
        assertTrue(containsKeyword(growthDesc.suitableStocks(), "成长")
            || containsKeyword(growthDesc.suitableStocks(), "科技"));
    }

    // ========== Helper Methods ==========

    private InvestorProfile createProfile(
        RiskTolerance risk,
        InvestmentHorizon horizon,
        InvestmentStyle style
    ) {
        LocalDateTime now = LocalDateTime.now();
        return new InvestorProfile(
            "test-user",
            risk,
            horizon,
            style,
            BigDecimal.valueOf(100),
            BigDecimal.valueOf(20),
            now,
            now
        );
    }

    private boolean containsKeyword(String[] array, String keyword) {
        for (String item : array) {
            if (item.contains(keyword)) {
                return true;
            }
        }
        return false;
    }
}
