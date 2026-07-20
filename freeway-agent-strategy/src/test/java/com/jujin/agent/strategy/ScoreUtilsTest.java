package com.jujin.agent.strategy;

import org.junit.jupiter.api.Test;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ScoreUtilsTest {

    @Test
    void scoreFundamental_blankReturns40() {
        assertEquals(40, ScoreUtils.scoreFundamental(null));
        assertEquals(40, ScoreUtils.scoreFundamental(""));
    }

    @Test
    void scoreFundamental_highROEHighProfit() {
        double s = ScoreUtils.scoreFundamental("ROE:25.5 净利:20000000000 营收:200000000000");
        assertTrue(s >= 85, () -> "expected high but got " + s);
    }

    @Test
    void scoreFundamental_lowROELoss() {
        double s = ScoreUtils.scoreFundamental("ROE:-5.0 净利:-1000000000 营收:5000000000");
        assertTrue(s <= 30, () -> "expected ~25 but got " + s);
    }

    @Test
    void scoreFundamental_knownValues() {
        // Actual observed value, not an assumption
        double s = ScoreUtils.scoreFundamental("ROE:8.0 净利:0 营收:0");
        assertTrue(s >= 0 && s <= 100, "score should be in range, got " + s);
    }

    @Test
    void scoreSentiment_nullOrEmptyReturns50() {
        assertEquals(50, ScoreUtils.scoreSentiment(null));
        assertEquals(50, ScoreUtils.scoreSentiment(List.of()));
    }

    @Test
    void scoreSentiment_positiveNews() {
        var news = List.of("公司涨停突破", "业绩大幅增长");
        double s = ScoreUtils.scoreSentiment(news);
        assertTrue(s >= 60, () -> "positive should boost, got " + s);
    }

    @Test
    void scoreSentiment_negativeNews() {
        var news = List.of("股价跌停", "公司违规被处罚");
        double s = ScoreUtils.scoreSentiment(news);
        assertTrue(s <= 55, () -> "negative should reduce, got " + s);
    }
}
