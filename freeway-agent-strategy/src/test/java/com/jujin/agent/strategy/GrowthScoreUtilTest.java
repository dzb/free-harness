package com.jujin.agent.strategy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GrowthScoreUtil 的纯函数测试 — 给定可解析的述职字符串, 断言评分区间正确。
 */
class GrowthScoreUtilTest {

    private static final String Q1 = "营收:1000亿 净利:200亿 ROE:18.5% EPS:2.50";
    private static final String Q2 = "营收:1150亿 净利:230亿 ROE:19.2% EPS:3.00";

    @Test
    void scoreRevenueGrowth_highGrowth() {
        double s = GrowthScoreUtil.scoreRevenueGrowth(Q2, Q1);
        // (1150-1000)/1000 = 15% → >10 分档, 50+10=60
        assertTrue(s >= 55 && s <= 65, () -> "expected ~60 but got " + s);
    }

    @Test
    void scoreRevenueGrowth_negative() {
        double s = GrowthScoreUtil.scoreRevenueGrowth(Q1, Q2);
        // (1000-1150)/1150 ≈ -13% → < -10 分档, 50-20=30
        assertTrue(s >= 25 && s <= 35, () -> "expected ~30 but got " + s);
    }

    @Test
    void scoreRevenueGrowth_nullReturnsBaseline() {
        assertEquals(50, GrowthScoreUtil.scoreRevenueGrowth(null, Q1));
        assertEquals(50, GrowthScoreUtil.scoreRevenueGrowth(Q1, null));
    }

    @Test
    void scoreEarningsGrowth_positive() {
        double s = GrowthScoreUtil.scoreEarningsGrowth(Q2, Q1);
        // (230-200)/200 = 15% exactly → >10 分档(不含>15), 50+10=60
        assertTrue(s >= 55 && s <= 65, () -> "expected ~60 but got " + s);
    }

    @Test
    void scoreEarningsGrowth_decline() {
        double s = GrowthScoreUtil.scoreEarningsGrowth(Q1, Q2);
        // (200-230)/230 ≈ -13% → <=0 分档, 50-15=35
        assertTrue(s >= 30 && s <= 40, () -> "expected ~35 but got " + s);
    }

    @Test
    void scorePEG_undervalued() {
        double s = GrowthScoreUtil.scorePEG(20, Q2, Q1);
        // EPS from 2.50→3.00, growth=20%, PE=20/3=6.67, PEG=6.67/20=0.33 → < 0.5, +25+ROE+5=80
        assertTrue(s >= 70 && s <= 90, () -> "expected ~80 but got " + s);
    }

    @Test
    void scorePEG_negativePriceReturnsBaseline() {
        assertEquals(50, GrowthScoreUtil.scorePEG(0, Q1, Q2));
        assertEquals(50, GrowthScoreUtil.scorePEG(-1, Q1, Q2));
    }

    @Test
    void clamp_edges() {
        // malformed data yields baseline
        assertEquals(50, GrowthScoreUtil.scoreRevenueGrowth("", ""));
        assertEquals(50, GrowthScoreUtil.scoreEarningsGrowth("", ""));
        assertEquals(50, GrowthScoreUtil.scorePEG(100, "", ""));
    }
}
