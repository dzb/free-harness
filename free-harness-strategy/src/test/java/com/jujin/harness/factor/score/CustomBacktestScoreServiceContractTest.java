package com.jujin.harness.factor.score;

import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.strategy.Factor;
import com.jujin.harness.strategy.StockFactors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E5b 自定义因子回测评分契约：PIT 截面、partial 排除、排序/limit、
 * cacheKey 全维度隔离、内置 Factor 与空输入/无面板。
 */
class CustomBacktestScoreServiceContractTest {

    @TempDir
    Path dir;

    private static final LocalDate D1 = LocalDate.parse("2026-12-01");
    private static final LocalDate D2 = LocalDate.parse("2026-12-02");

    private FactorDslRegistry registry(String... ids) {
        var r = new FactorDslRegistry(dir.resolve("reg"));
        for (String id : ids) {
            assertTrue(r.createDraft(id, id, "", "factor " + id + " { value: close; }",
                List.of(), "u").ok());
            assertTrue(r.markValidated(id, 1, "v").ok());
        }
        return r;
    }

    private static CustomBacktestScoreService.CodeFactors noFactors() {
        return (code, asOf) -> new StockFactors(new EnumMap<>(Factor.class));
    }

    private static Map<String, Double> scoresByCode(List<CustomStockScore> rows) {
        var m = new LinkedHashMap<String, Double>();
        for (var r : rows) m.put(r.code(), r.score());
        return m;
    }

    @Test
    void scoreAsOfUsesOnlyExactAsOfPanelSlice() {
        var registry = registry("fa");
        var panels = new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
        var key = panels.key("custom:fa@1", Map.of(), "CN");
        panels.write(key, "2026-12-01", Map.of("c1", 20.0, "c3", 70.0));
        panels.write(key, "2026-12-02", Map.of("c1", 90.0, "c2", 60.0));
        var profile = new CustomScoringProfile("pit", "pit", Map.of("custom:fa@1", 1.0));

        var d1 = CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                List.of("c1", "c2", "c3"), "CN"),
            noFactors(), new DefaultCustomFactorScorer(), panels);
        assertEquals(2, d1.size(), "12-01 只应有 12-01 有值的 c1/c3: " + d1);
        var m1 = scoresByCode(d1);
        assertEquals(20.0, m1.get("c1"), 1e-9);
        assertEquals(70.0, m1.get("c3"), 1e-9);
        assertFalse(m1.containsKey("c2"), "不得读 12-02 未来值使 c2 出现");

        var d2 = CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D2, profile,
                List.of("c1", "c2", "c3"), "CN"),
            noFactors(), new DefaultCustomFactorScorer(), panels);
        assertEquals(2, d2.size(), "12-02 只应有 c1/c2: " + d2);
        var m2 = scoresByCode(d2);
        assertEquals(90.0, m2.get("c1"), 1e-9, "换日必须换值");
        assertEquals(60.0, m2.get("c2"), 1e-9);
        assertFalse(m2.containsKey("c3"), "不得读 12-01 历史值");
    }

    @Test
    void partialCodeMissingOneCustomPanelIsExcluded() {
        var registry = registry("fa", "fb");
        var panels = new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
        var ka = panels.key("custom:fa@1", Map.of(), "CN");
        var kb = panels.key("custom:fb@1", Map.of(), "CN");
        panels.write(ka, "2026-12-01", Map.of("c1", 80.0, "c2", 80.0));
        panels.write(kb, "2026-12-01", Map.of("c2", 60.0, "c3", 90.0));
        var profile = new CustomScoringProfile("two", "two",
            Map.of("custom:fa@1", 0.5, "custom:fb@1", 0.5));

        var rows = CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                List.of("c1", "c2", "c3"), "CN"),
            noFactors(), new DefaultCustomFactorScorer(), panels);
        assertEquals(List.of("c2"),
            rows.stream().map(CustomStockScore::code).toList(),
            "缺任一 custom 面板值的 partial code 不得进入结果: " + rows);
        assertEquals(70.0, rows.get(0).score(), 1e-9);
        assertEquals(1.0, rows.get(0).coverage(), 1e-9);
    }

    @Test
    void qualifiedRowsSortedDescending() {
        var registry = registry("fa");
        var panels = new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
        var key = panels.key("custom:fa@1", Map.of(), "CN");
        panels.write(key, "2026-12-01",
            Map.of("c1", 30.0, "c2", 90.0, "c3", 60.0, "c4", 80.0));
        var profile = new CustomScoringProfile("sort", "sort", Map.of("custom:fa@1", 1.0));

        var rows = CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                List.of("c1", "c2", "c3", "c4"), "CN"),
            noFactors(), new DefaultCustomFactorScorer(), panels);
        assertEquals(List.of("c2", "c4", "c3", "c1"),
            rows.stream().map(CustomStockScore::code).toList(),
            "合格行必须按 score 降序: " + rows);
        assertEquals(List.of(90.0, 80.0, 60.0, 30.0),
            rows.stream().map(CustomStockScore::score).toList());
    }

    @Test
    void cacheKeyIsolatesAllDimensions() {
        var weights = new LinkedHashMap<String, Double>();
        weights.put("custom:fa@1", 0.5);
        weights.put("momentum", 0.5);
        var profile = new CustomScoringProfile("p", "p", weights);
        var fp = new LinkedHashMap<String, String>();
        fp.put("custom:fa@1", "sha256:aaa");
        fp.put("momentum", "builtin");

        String base = CustomBacktestScoreService.cacheKey(profile, fp, D1, "r1");
        assertNotNull(base);
        assertFalse(base.isBlank());
        assertEquals(base, CustomBacktestScoreService.cacheKey(profile, fp, D1, "r1"),
            "相同输入必须同 cacheKey");

        var reversed = new LinkedHashMap<String, String>();
        reversed.put("momentum", "builtin");
        reversed.put("custom:fa@1", "sha256:aaa");
        assertEquals(base, CustomBacktestScoreService.cacheKey(profile, reversed, D1, "r1"),
            "fingerprint map 键序不应影响 key");

        var wChanged = new LinkedHashMap<>(weights);
        wChanged.put("custom:fa@1", 0.7);
        assertNotEquals(base, CustomBacktestScoreService.cacheKey(
            new CustomScoringProfile("p", "p", wChanged), fp, D1, "r1"), "权重变化必须不同");

        var fpValue = new LinkedHashMap<>(fp);
        fpValue.put("custom:fa@1", "sha256:bbb");
        assertNotEquals(base, CustomBacktestScoreService.cacheKey(
            profile, fpValue, D1, "r1"), "sourceHash fingerprint 变化必须不同");

        var profileV2 = new CustomScoringProfile("p", "p",
            Map.of("custom:fa@2", 0.5, "momentum", 0.5));
        var fpVersion = new LinkedHashMap<String, String>();
        fpVersion.put("custom:fa@2", "sha256:aaa");
        fpVersion.put("momentum", "builtin");
        assertNotEquals(base, CustomBacktestScoreService.cacheKey(
            profileV2, fpVersion, D1, "r1"), "custom ref/版本变化必须不同");

        assertNotEquals(base, CustomBacktestScoreService.cacheKey(profile, fp, D2, "r1"),
            "asOf 变化必须不同");
        assertNotEquals(base, CustomBacktestScoreService.cacheKey(profile, fp, D1, "r2"),
            "dataRevision 变化必须不同");

        var c1 = CustomBacktestScoreService.cacheKey(
            profile, fp, Map.of(), "CN", List.of("c1", "c2"), 0, D1, "r1");
        var c2 = CustomBacktestScoreService.cacheKey(
            profile, fp, Map.of(), "CN", List.of("c2", "c1"), 0, D1, "r1");
        assertEquals(c1, c2, "codes 顺序无关");
        assertNotEquals(c1, CustomBacktestScoreService.cacheKey(
            profile, fp, Map.of(), "CN", List.of("c1"), 0, D1, "r1"), "codes 变化必须不同");
        assertNotEquals(c1, CustomBacktestScoreService.cacheKey(
            profile, fp, Map.of(), "CN", List.of("c1", "c2"), 1, D1, "r1"), "limit 变化必须不同");
        assertNotEquals(c1, CustomBacktestScoreService.cacheKey(
            profile, fp, Map.of(), "CN", null, 0, D1, "r1"), "全市场 sentinel 与显式 codes 不同");

        // 仅有内置因子时也不能把 custom ref 从 key 中丢掉。
        var builtinProfile = new CustomScoringProfile("b", "b", Map.of("momentum", 1.0));
        var a = CustomBacktestScoreService.cacheKey(builtinProfile,
            Map.of("custom:fa@1", "sha256:aaa"), D1, "r1");
        var b = CustomBacktestScoreService.cacheKey(builtinProfile,
            Map.of("custom:fa@2", "sha256:aaa"), D1, "r1");
        assertNotEquals(a, b, "custom factor ref 必须进入 key");
    }

    @Test
    void builtinFactorsStillScoreAndEmptyOrMissingPanelReturnsEmpty() {
        var registry = registry("fa");
        var panels = new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
        var momentum = new EnumMap<Factor, Double>(Factor.class);
        momentum.put(Factor.MOMENTUM, 80.0);
        CustomBacktestScoreService.CodeFactors factors =
            (code, asOf) -> new StockFactors(new EnumMap<>(momentum));
        var builtin = new CustomScoringProfile("bi", "bi", Map.of("momentum", 1.0));

        var rows = CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, builtin,
                List.of("c1"), "CN"), factors, new DefaultCustomFactorScorer(), panels);
        assertEquals(1, rows.size());
        assertEquals("c1", rows.get(0).code());
        assertEquals(80.0, rows.get(0).score(), 1e-9);
        assertEquals(1.0, rows.get(0).coverage(), 1e-9);

        assertTrue(CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, builtin,
                List.of(), "CN"), factors, new DefaultCustomFactorScorer(), panels).isEmpty(),
            "空 codes 返回空");

        var custom = new CustomScoringProfile("cu", "cu", Map.of("custom:fa@1", 1.0));
        assertTrue(CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, custom,
                List.of("c1"), "CN"), noFactors(), new DefaultCustomFactorScorer(), panels)
            .isEmpty(), "无 panel 返回空");
    }

    @Test
    void asOfNullFutureRejectedAndEmptyCodesStillEmpty() {
        var registry = registry("fa");
        var panels = new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
        var profile = new CustomScoringProfile("fa", "fa", Map.of("custom:fa@1", 1.0));

        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.scoreAsOf(
                new CustomBacktestScoreService.BacktestScoreRequest(null, profile,
                    List.of("c1"), "CN", Map.of(), 0),
                noFactors(), new DefaultCustomFactorScorer(), panels),
            "asOf=null 必须拒绝");

        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.scoreAsOf(
                new CustomBacktestScoreService.BacktestScoreRequest(LocalDate.of(2999, 1, 1),
                    profile, List.of("c1"), "CN", Map.of(), 0),
                noFactors(), new DefaultCustomFactorScorer(), panels),
            "未来日期必须拒绝");

        assertTrue(CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                List.of(), "CN", Map.of(), 0),
            noFactors(), new DefaultCustomFactorScorer(), panels).isEmpty(),
            "空 codes 仍返回空");
    }

    @Test
    void paramsArePassedToPanelKeyAndCacheKey() {
        var registry = new FactorDslRegistry(dir.resolve("reg-params"));
        assertTrue(registry.createDraft("fa", "fa", "",
            "factor fa { params: { k: int = 1 [1, 10]; } value: ts_mean(close, $k); }",
            List.of(), "u").ok());
        assertTrue(registry.markValidated("fa", 1, "v").ok());
        var panels = new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
        var params1 = Map.<String, Object>of("k", 1);
        var params2 = Map.<String, Object>of("k", 2);
        panels.write(panels.key("custom:fa@1", params1, "CN"), "2026-12-01",
            Map.of("c1", 80.0));
        panels.write(panels.key("custom:fa@1", params2, "CN"), "2026-12-01",
            Map.of("c1", 20.0));
        var profile = new CustomScoringProfile("p", "p", Map.of("custom:fa@1", 1.0));

        var r1 = CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                List.of("c1"), "CN", params1, 0),
            noFactors(), new DefaultCustomFactorScorer(), panels);
        assertEquals(1, r1.size());
        assertEquals(80.0, r1.get(0).score(), 1e-9, "params={k:1} 只能读 {k:1} 面板");
        assertNotEquals(20.0, r1.get(0).score(), 1e-9);

        var r2 = CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                List.of("c1"), "CN", params2, 0),
            noFactors(), new DefaultCustomFactorScorer(), panels);
        assertEquals(1, r2.size());
        assertEquals(20.0, r2.get(0).score(), 1e-9);

        var fp = Map.of("custom:fa@1", "sha256:aaa");
        assertNotEquals(
            CustomBacktestScoreService.cacheKey(profile, fp, params1, "CN", D1, "r1"),
            CustomBacktestScoreService.cacheKey(profile, fp, params2, "CN", D1, "r1"),
            "params 不同 cacheKey 必须不同");
    }

    @Test
    void cacheKeyFlatPerRefEquivalentAndRejectsInvalidParams() {
        var registry = new FactorDslRegistry(dir.resolve("reg-key-params"));
        assertTrue(registry.createDraft("fa", "fa", "",
            "factor fa { params: { w: int = 3 [1, 10]; } value: ts_mean(close, $w); }",
            List.of(), "u").ok());
        assertTrue(registry.markValidated("fa", 1, "v").ok());
        var profile = new CustomScoringProfile("kp", "kp", Map.of("custom:fa@1", 1.0));
        var fp = Map.of("custom:fa@1", "sha256:aaa");

        String flat = CustomBacktestScoreService.cacheKey(profile, fp,
            Map.of("w", 10), "CN", D1, "r1");
        String perRef = CustomBacktestScoreService.cacheKey(profile, fp,
            Map.of("custom:fa@1", Map.of("w", 10)), "CN", D1, "r1");
        assertEquals(flat, perRef, "扁平 {w:10} 与 per-ref 对同一 profile 应同 cacheKey");
        assertEquals(CustomBacktestScoreService.paramsByRef(profile, registry, Map.of("w", 10)),
            CustomBacktestScoreService.paramsByRef(profile, registry,
                Map.of("custom:fa@1", Map.of("w", 10))));

        assertThrows(IllegalArgumentException.class, () -> CustomBacktestScoreService.cacheKey(
            profile, fp, Map.of("custom:fb@1", Map.of()), "CN", D1, "r1"),
            "cacheKey 未知 custom ref 必须拒绝");
        var nonExact = assertThrows(IllegalArgumentException.class,
            () -> CustomBacktestScoreService.cacheKey(profile, fp,
                Map.of("custom:fa@01", Map.of()), "CN", D1, "r1"));
        assertTrue(nonExact.getMessage().contains("custom:fa@01"), nonExact.getMessage());
        var mixed = assertThrows(IllegalArgumentException.class,
            () -> CustomBacktestScoreService.cacheKey(profile, fp,
                Map.of("w", 10, "custom:fa@1", Map.of("w", 10)), "CN", D1, "r1"));
        assertTrue(mixed.getMessage().contains("混用"), mixed.getMessage());

        var builtin = new CustomScoringProfile("bi", "bi", Map.of("momentum", 1.0));
        assertThrows(IllegalArgumentException.class, () -> CustomBacktestScoreService.cacheKey(
            builtin, Map.of(), Map.of("k", 1), "CN", D1, "r1"),
            "无 custom refs + 非空 params cacheKey 必须拒绝");
        String empty = CustomBacktestScoreService.cacheKey(builtin, Map.of(),
            Map.of(), "CN", D1, "r1");
        assertEquals(CustomBacktestScoreService.cacheKey(builtin, Map.of(), D1, "r1"), empty);
        assertEquals(empty, CustomBacktestScoreService.cacheKey(builtin, Map.of(),
            new LinkedHashMap<>(), "CN", D1, "r1"));
    }

    @Test
    void noCustomProfileRejectsNonEmptyParamsInServiceAndScore() {
        var registry = new FactorDslRegistry(dir.resolve("reg-nocustom-params"));
        var builtin = new CustomScoringProfile("bi", "bi", Map.of("momentum", 1.0));
        var bad = assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.paramsByRef(builtin, registry, Map.of("k", 1)));
        assertTrue(bad.getMessage().contains("无 custom"), bad.getMessage());
        assertTrue(CustomBacktestScoreService.paramsByRef(builtin, registry, Map.of()).isEmpty());
        assertTrue(CustomBacktestScoreService.paramsByRef(builtin, registry,
            new LinkedHashMap<>()).isEmpty(), "无 custom refs 传 {} 等同空");

        var panels = new CustomFactorPanelStore(dir.resolve("panels-nocustom"), registry,
            () -> "r1");
        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.scoreAsOf(
                new CustomBacktestScoreService.BacktestScoreRequest(D1, builtin,
                    List.of("c1"), "CN", Map.of("k", 1), 0),
                noFactors(), new DefaultCustomFactorScorer(), panels),
            "无 custom profile + 非空 params scoreAsOf 必须拒绝");
        var momentum = new EnumMap<Factor, Double>(Factor.class);
        momentum.put(Factor.MOMENTUM, 80.0);
        assertEquals(1, CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, builtin,
                List.of("c1"), "CN", Map.of(), 0),
            (code, asOf) -> new StockFactors(new EnumMap<>(momentum)),
            new DefaultCustomFactorScorer(), panels).size(),
            "空 params 正常（内置权重可评分）");
    }

    @Test
    void limitBoundariesTruncateAndRejectNegative() {
        var registry = registry("fa");
        var panels = new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
        panels.write(panels.key("custom:fa@1", Map.of(), "CN"), "2026-12-01",
            Map.of("c1", 30.0, "c2", 90.0, "c3", 60.0, "c4", 80.0));
        var profile = new CustomScoringProfile("lim", "lim", Map.of("custom:fa@1", 1.0));
        var codes = List.of("c1", "c2", "c3", "c4");

        var top2 = CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                codes, "CN", Map.of(), 2),
            noFactors(), new DefaultCustomFactorScorer(), panels);
        assertEquals(List.of("c2", "c4"),
            top2.stream().map(CustomStockScore::code).toList(),
            "limit=2 返回 score desc top2");

        var all = CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                codes, "CN", Map.of(), 0),
            noFactors(), new DefaultCustomFactorScorer(), panels);
        assertEquals(4, all.size(), "limit=0 表示全量");

        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.scoreAsOf(
                new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                    codes, "CN", Map.of(), -1),
                noFactors(), new DefaultCustomFactorScorer(), panels),
            "limit<0 必须拒绝");
    }

    @Test
    void universeIsNormalizedConsistentlyAndPartOfCacheKey() {
        var registry = registry("fa");
        var panels = new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
        // 面板端与评分端统一 trim+uppercase：cn / CN 命中同一面板，US 独立。
        panels.write(panels.key("custom:fa@1", Map.of(), "cn"), "2026-12-01",
            Map.of("c1", 70.0));
        panels.write(panels.key("custom:fa@1", Map.of(), "US"), "2026-12-01",
            Map.of("c1", 90.0));
        var profile = new CustomScoringProfile("u", "u", Map.of("custom:fa@1", 1.0));

        for (String universe : List.of("cn", "CN", " Cn ")) {
            var rows = CustomBacktestScoreService.scoreAsOf(
                new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                    List.of("c1"), universe, Map.of(), 0),
                noFactors(), new DefaultCustomFactorScorer(), panels);
            assertEquals(1, rows.size(), "universe=" + universe + " 应命中 CN 面板");
            assertEquals(70.0, rows.get(0).score(), 1e-9);
        }
        var us = CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                List.of("c1"), "US", Map.of(), 0),
            noFactors(), new DefaultCustomFactorScorer(), panels);
        assertEquals(90.0, us.get(0).score(), 1e-9, "US 面板不得与 CN 串");

        var fp = Map.of("custom:fa@1", "sha256:aaa");
        var cnLower = CustomBacktestScoreService.cacheKey(
            profile, fp, Map.of(), "cn", D1, "r1");
        var cnUpper = CustomBacktestScoreService.cacheKey(
            profile, fp, Map.of(), "CN", D1, "r1");
        var usKey = CustomBacktestScoreService.cacheKey(
            profile, fp, Map.of(), "US", D1, "r1");
        assertEquals(cnLower, cnUpper, "cn/CN 归一为同 cacheKey");
        assertNotEquals(cnUpper, usKey, "cacheKey 必须包含 universe");
    }

    @Test
    void cacheKeyRequiresAllCustomFingerprintsAndNonNullMap() {
        var registry = registry("fa");
        var panels = new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
        var custom = new CustomScoringProfile("c", "c", Map.of("custom:fa@1", 1.0));

        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.cacheKey(custom, Map.of(), Map.of(), "CN", D1, "r1"),
            "缺 custom ref 指纹必须报错");
        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.cacheKey(custom, null, Map.of(), "CN", D1, "r1"),
            "refFingerprints=null 必须报错");
        var nullFp = new java.util.HashMap<String, String>();
        nullFp.put("custom:fa@1", null);
        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.cacheKey(custom, nullFp, Map.of(), "CN", D1, "r1"),
            "指纹 value=null 必须报错");
        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.cacheKey(custom, Map.of("custom:fa@1", "  "),
                Map.of(), "CN", D1, "r1"), "指纹 value=blank 必须报错");
        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.cacheKey(custom, Map.of("custom:fa@1", "sha256:aaa"),
                java.util.Collections.singletonMap(null, "x"), "CN", D1, "r1"),
            "params null key 必须报错");
        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.cacheKey(custom, Map.of("custom:fa@1", "sha256:aaa"),
                Map.of(), "CN", null, "r1"), "cacheKey null asOf 必须报错");
        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.cacheKey(custom, Map.of("custom:fa@1", "sha256:aaa"),
                Map.of(), "CN", LocalDate.of(2999, 1, 1), "r1"), "cacheKey 未来 asOf 必须报错");

        var builtin = new CustomScoringProfile("b", "b", Map.of("momentum", 1.0));
        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.cacheKey(builtin, null, Map.of(), "CN", D1, "r1"),
            "refFingerprints=null 即使只有内置因子也必须报错");

        var empty = new CustomScoringProfile("e", "e", Map.of());
        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.cacheKey(empty, Map.of(), Map.of(), "CN", D1, "r1"),
            "空 weights cacheKey 必须拒绝");
        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.scoreAsOf(
                new CustomBacktestScoreService.BacktestScoreRequest(D1, empty,
                    List.of("c1"), "CN", Map.of(), 0),
                noFactors(), new DefaultCustomFactorScorer(), panels),
            "空 weights scoreAsOf 必须拒绝");
    }

    @Test
    void codesDeduplicatedAndNullElementRejected() {
        var registry = registry("fa");
        var panels = new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
        panels.write(panels.key("custom:fa@1", Map.of(), "CN"), "2026-12-01",
            Map.of("c1", 90.0, "c2", 60.0));
        var profile = new CustomScoringProfile("d", "d", Map.of("custom:fa@1", 1.0));

        var rows = CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                List.of("c1", "c1", "c2", "c1"), "CN", Map.of(), 0),
            noFactors(), new DefaultCustomFactorScorer(), panels);
        assertEquals(List.of("c1", "c2"),
            rows.stream().map(CustomStockScore::code).toList(),
            "重复 code 只出一行");
        assertEquals(2, rows.size());

        var withNull = java.util.Arrays.asList("c1", null);
        assertThrows(IllegalArgumentException.class, () -> {
            var req = new CustomBacktestScoreService.BacktestScoreRequest(D1, profile,
                withNull, "CN", Map.of(), 0);
            CustomBacktestScoreService.scoreAsOf(req, noFactors(),
                new DefaultCustomFactorScorer(), panels);
        }, "codes 含 null 必须在构造/入口以 IllegalArgumentException 拒绝");
    }
}
