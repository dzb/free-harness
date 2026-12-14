package com.jujin.harness.factor.score;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E5a 自定义因子排序契约（预期红）：coverage 不足的 partial 行不参与排名；
 * 达标行按 score 降序；minScore/limit 边界；空列表。
 */
class CustomFactorScreenRankerContractTest {

    private static CustomStockScore row(String code, double score, double coverage) {
        return new CustomStockScore(code, code, score, coverage,
            score <= 0 ? List.of("missing") : List.of());
    }

    private static List<String> codes(List<CustomStockScore> rows) {
        return rows.stream().map(CustomStockScore::code).toList();
    }

    @Test
    void belowMinCoveragePartialRowsAreExcluded() {
        var rows = List.of(
            row("a", 95, 0.9),
            row("partial", 100, 0.49),
            row("b", 80, 0.5),
            row("c", 70, 0.8));
        var ranked = CustomFactorScreenRanker.rank(rows, 0.5, 0, 100);
        assertEquals(List.of("a", "b", "c"), codes(ranked),
            "coverage<0.5 的 partial 行不得进入排名；coverage=0.5 可进入");
        assertFalse(codes(ranked).contains("partial"));
    }

    @Test
    void qualifiedRowsSortByScoreDescending() {
        var rows = List.of(
            row("low", 30, 1.0),
            row("high", 90, 0.8),
            row("mid", 60, 0.9),
            row("gap", 85, 0.2));
        var ranked = CustomFactorScreenRanker.rank(rows, 0.5, 0, 100);
        assertEquals(List.of("high", "mid", "low"), codes(ranked),
            "达标行必须按 score 降序");
    }

    @Test
    void minScoreAndLimitBoundaries() {
        var rows = List.of(
            row("a", 80, 1.0),
            row("b", 60, 1.0),
            row("c", 40, 1.0));
        assertEquals(List.of("a", "b"), codes(
                CustomFactorScreenRanker.rank(rows, 0.5, 60, 100)),
            "score=minScore 应包含（>=）");
        assertEquals(List.of("a"), codes(
            CustomFactorScreenRanker.rank(rows, 0.5, 0, 1)), "limit=1 只取头部");
        assertEquals(List.of("a", "b", "c"), codes(
            CustomFactorScreenRanker.rank(rows, 0.5, 0, 99)),
            "limit 大于行数返回全部");
        assertTrue(CustomFactorScreenRanker.rank(rows, 0.5, 0, 0).isEmpty(),
            "limit=0 返回空");
    }

    @Test
    void emptyInputReturnsEmpty() {
        assertTrue(CustomFactorScreenRanker.rank(List.of(), 0.5, 0, 10).isEmpty());
        assertTrue(CustomFactorScreenRanker.rank(null, 0.5, 0, 10).isEmpty());
    }
}
