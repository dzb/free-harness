package com.jujin.agent.profile;

import com.jujin.agent.analyst.InvestStyleProfile;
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

        assertEquals("value", styleProfile.id());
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
    void testMatchStyleTrend() {
        InvestorProfile profile = createProfile(
            RiskTolerance.BALANCED,
            InvestmentHorizon.MEDIUM_TERM,
            InvestmentStyle.TREND
        );

        InvestStyleProfile styleProfile = matcher.matchStyle(profile);

        assertEquals("momentum", styleProfile.id());
    }

    @Test
    void testMatchStyleNullProfile() {
        InvestStyleProfile styleProfile = matcher.matchStyle(null);

        // 默认返回价值投资
        assertEquals("value", styleProfile.id());
    }

    @Test
    void testDescribeStyleValue() {
        InvestorProfile profile = createProfile(
            RiskTolerance.CONSERVATIVE,
            InvestmentHorizon.LONG_TERM,
            InvestmentStyle.VALUE
        );

        StyleDescription desc = matcher.describeStyle(profile);

        assertEquals("value", desc.styleId());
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
    void testDescribeStyleTrend() {
        InvestorProfile profile = createProfile(
            RiskTolerance.BALANCED,
            InvestmentHorizon.MEDIUM_TERM,
            InvestmentStyle.TREND
        );

        StyleDescription desc = matcher.describeStyle(profile);

        assertEquals("momentum", desc.styleId());
        assertEquals("趋势", desc.styleName());
        assertTrue(desc.description().contains("趋势"));
    }

    @Test
    void testDescribeStyleNullProfile() {
        StyleDescription desc = matcher.describeStyle(null);

        assertEquals("value", desc.styleId());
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
