package com.jujin.harness.factor.dsl;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 因子求值：三值逻辑/严格窗口/ts 边界/截面与分组函数/null 覆盖率。 */
class FactorDslEvaluatorTest {

    private static final String DATE = "2026-12-01";

    /** 合成数据：每 code 有 close/return_1d/industry；series 由 map 提供。 */
    private static final class Fake implements FactorDataProvider {
        final List<String> codes = new ArrayList<>();
        final Map<String, Double> close = new LinkedHashMap<>();
        final Map<String, Double> ret = new LinkedHashMap<>();
        final Map<String, String> industry = new LinkedHashMap<>();
        final Map<String, List<Double>> series = new LinkedHashMap<>();

        Fake(int n) {
            for (int i = 0; i < n; i++) {
                String c = "c" + i;
                codes.add(c);
                close.put(c, (double) i);
                ret.put(c, (double) i);
                industry.put(c, i % 2 == 0 ? "A" : "B");
                series.put(c, List.of(1.0, 2.0, 3.0));
            }
        }

        @Override public List<String> tradingDates(String start, String end) {
            return List.of(DATE);
        }
        @Override public List<String> universeCodes(int limit) { return codes; }
        @Override public Double value(String code, String date, String field) {
            if ("close".equals(field)) return close.get(code);
            if ("return_1d".equals(field)) return ret.get(code);
            return null;
        }
        @Override public String category(String code, String date, String field) {
            return "industry".equals(field) ? industry.get(code) : null;
        }
        @Override public List<Double> series(String code, String date, String field, int n) {
            var s = series.get(code);
            if (s == null) return List.of();
            return s.size() <= n ? s : s.subList(s.size() - n, s.size());
        }
    }

    private static FactorAst.ParsedFactor factor(String value) {
        return FactorDslParser.parse("factor f { value: " + value + "; }");
    }

    private static Map<String, Map<String, Double>> eval(Fake p, String value,
                                                        Map<String, Double> params) {
        var e = new FactorDslEvaluator(p);
        return e.evaluate(factor(value), params, p.codes, List.of(DATE));
    }

    @Test
    void tsRankUsesInclusiveCurrentValueAndTieAverage() {
        assertEquals(0.5, FactorDslEvaluator.tsRank(List.of(2.0, 2.0, 2.0)), 1e-12);
        assertEquals(1.0, FactorDslEvaluator.tsRank(List.of(1.0, 2.0, 3.0, 4.0)), 1e-12);
        assertEquals(0.0, FactorDslEvaluator.tsRank(List.of(4.0, 3.0, 2.0, 1.0)), 1e-12);
        assertEquals(0.5, FactorDslEvaluator.tsRank(List.of(7.0)), 1e-12);
        assertEquals(0.75, FactorDslEvaluator.tsRank(List.of(1.0, 2.0, 2.0)), 1e-12);
    }

    @Test
    void nullPropagationAndStrictWindow() {
        var p = new Fake(25);
        p.series.put("c0", java.util.Arrays.asList(1.0, 2.0, null));   // 窗口含 null
        p.series.put("c1", java.util.Arrays.asList(1.0, null, 3.0));   // 窗口含 null
        var e = new FactorDslEvaluator(p);
        var out = e.evaluate(factor("ts_mean(return_1d, 3)"), Map.of(), p.codes, List.of(DATE));

        var row = out.get(DATE);
        assertNotNull(row);
        assertFalse(row.containsKey("c0"), "窗口含 null 必须整体 null，不得跳过");
        assertFalse(row.containsKey("c1"), "窗口含 null 必须整体 null，不得跳过");
        assertTrue(row.values().stream().allMatch(v -> v >= 0 && v <= 100));
        assertTrue(e.nullCount() >= 2, "nulls=" + e.nullCount());
    }

    @Test
    void tsStdWindowOneIsNull() {
        var p = new Fake(25);
        var e = new FactorDslEvaluator(p);
        var out = e.evaluate(factor("ts_std(return_1d, 1)"), Map.of(), p.codes, List.of(DATE));
        assertTrue(out.isEmpty(), "ts_std(1) 无定义，全部 null");
        assertEquals(25, e.nullCount());
    }

    @Test
    void tsCorrZeroVarianceIsNull() {
        var p = new Fake(25);
        for (var c : p.codes) p.series.put(c, List.of(2.0, 2.0, 2.0));
        var e = new FactorDslEvaluator(p);
        var out = e.evaluate(factor("ts_corr(return_1d, close, 3)"), Map.of(),
            p.codes, List.of(DATE));
        // close 序列来自 fake 固定 [1,2,3]，return 零方差 → 相关系数 null
        assertTrue(out.isEmpty(), String.valueOf(out));
    }

    @Test
    void rankAndZscoreConstantMidpoint() {
        var p = new Fake(25);
        for (var c : p.codes) p.close.put(c, 5.0);

        var rank = eval(p, "close", Map.of());
        assertEquals(25, rank.get(DATE).size());
        assertTrue(rank.get(DATE).values().stream().allMatch(v -> v == 50.0),
            "全同值 rank = 50: " + rank);

        var z = new FactorDslEvaluator(p).evaluate(
            FactorDslParser.parse("factor f { value: close; normalize: zscore; }"),
            Map.of(), p.codes, List.of(DATE));
        assertTrue(z.get(DATE).values().stream().allMatch(v -> v == 50.0),
            "std=0 zscore = 50: " + z);
    }

    @Test
    void crossSectionBelowMinimumIsNull() {
        var small = new Fake(19);
        var out = eval(small, "rank(close)", Map.of());
        assertTrue(out.isEmpty(), "有效样本 <20 截面函数必须 null");
    }

    @Test
    void boolParamBranchesAndRuntimeWindowLimit() {
        var p = new Fake(25);
        p.ret.put("c0", null);   // 用 null 模式区分分支
        var f = FactorDslParser.parse("""
            factor f {
                params: { b: bool = false; w: int = 3; }
                value: if($b, return_1d, close);
            }
            """);
        var chooseReturn = new FactorDslEvaluator(p).evaluate(f,
            Map.of("b", 1.0, "w", 3.0), p.codes, List.of(DATE));
        assertFalse(chooseReturn.get(DATE).containsKey("c0"), "b=true 走 return_1d（null）");
        var chooseClose = new FactorDslEvaluator(p).evaluate(f,
            Map.of("b", 0.0, "w", 3.0), p.codes, List.of(DATE));
        assertTrue(chooseClose.get(DATE).containsKey("c0"), "b=false 走 close");

        // 运行时窗口 100000：不得越界/内存爆炸；不足窗口 → null
        var huge = new FactorDslEvaluator(p).evaluate(
            FactorDslParser.parse("factor g { params: { w: int = 3; } "
                + "value: ts_mean(return_1d, $w); }"),
            Map.of("w", 100_000.0), p.codes, List.of(DATE));
        assertTrue(huge.isEmpty() || huge.get(DATE).isEmpty(), String.valueOf(huge));
    }

    @Test
    void tsCorrShortSeriesAndNonFieldAreNull() {
        var p = new Fake(25);
        var shortCorr = new FactorDslEvaluator(p).evaluate(
            FactorDslParser.parse("factor f { value: ts_corr(return_1d, close, 2); }"),
            Map.of(), p.codes, List.of(DATE));
        assertTrue(shortCorr.isEmpty(), "ts_corr n<3 必须 null");

        var nonField = new FactorDslEvaluator(p).evaluate(
            FactorDslParser.parse("factor f { value: ts_mean(close + open, 3); }"),
            Map.of(), p.codes, List.of(DATE));
        assertTrue(nonField.isEmpty(), "ts_* 非 Field 必须 null（文档一致）");
    }

    @Test
    void groupRankSmallGroupIsNull() {
        var p = new Fake(25);   // A/B 每组约 12-13 只，>=5
        // 改成每组 2 只：industry 轮流 4 组仍 >5；用 groups of 2 by code%12
        for (int i = 0; i < p.codes.size(); i++) {
            p.industry.put(p.codes.get(i), "G" + (i % 12));
        }
        var out = eval(p, "group_rank(close, industry)", Map.of());
        // 每组最多 3 只（<5）→ 全部 null
        assertTrue(out.isEmpty(), "组内样本 <5 必须 null");
    }
}
