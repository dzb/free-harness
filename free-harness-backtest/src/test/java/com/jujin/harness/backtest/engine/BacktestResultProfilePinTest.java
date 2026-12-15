package com.jujin.harness.backtest.engine;

import com.jujin.harness.backtest.report.BacktestAttribution;
import com.jujin.harness.backtest.report.BacktestMetrics;
import com.jujin.harness.market.service.FactorCoverage;
import com.jujin.harness.market.service.UniverseCoverage;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** E5b-2 回测结果 profilePin 序列化契约。 */
class BacktestResultProfilePinTest {

    private static final BacktestMetrics METRICS = new BacktestMetrics(
        0.1, 0.1, 0.05, 0.05, 1.0, 1.2, 0.08, 1.2, 0.55, 0.5, 10, 3);

    private static BacktestResult result() {
        return new BacktestResult(
            BacktestConfig.standard(LocalDate.of(2024, 1, 1), LocalDate.of(2024, 12, 31)),
            "momentum", List.of(), METRICS);
    }

    @Test
    void profilePinIsAbsentWhenNotSetAndPresentWhenSet() {
        var base = result();
        var baseJson = base.toJson();
        assertFalse(baseJson.containsKey("profilePin"),
            "未设置 pin 时 toJson 不得出现 profilePin 键");

        var pin = new LinkedHashMap<String, Object>();
        pin.put("profileId", "p1");
        pin.put("fingerprint", "a".repeat(64));
        pin.put("weights", Map.of("momentum", 1.0));
        pin.put("refs", List.of());

        var pinned = base.withProfilePin(pin);
        var pinnedJson = pinned.toJson();
        assertEquals(pin, pinnedJson.get("profilePin"),
            "非空 pin 必须输出为顶层 profilePin");
        assertFalse(base.toJson().containsKey("profilePin"),
            "withProfilePin 不得修改原结果");

        var rest = new LinkedHashMap<>(pinnedJson);
        rest.remove("profilePin");
        assertEquals(baseJson, rest, "除 profilePin 外既有序列化行为不得改变");
        assertEquals(base.strategyId(), pinned.strategyId());
        assertEquals(base.config(), pinned.config());
    }

    @Test
    void emptyOrNullPinDoesNotEmitKey() {
        var base = result();
        assertFalse(base.withProfilePin(Map.of()).toJson().containsKey("profilePin"),
            "空 pin 不应输出 profilePin");
        assertFalse(base.withProfilePin(null).toJson().containsKey("profilePin"),
            "null pin 不应输出 profilePin");
    }

    @Test
    void legacy11ArgConstructorCompilesAndOmitsProfilePin() {
        var legacy = new BacktestResult(
            BacktestConfig.standard(LocalDate.of(2024, 1, 1), LocalDate.of(2024, 12, 31)),
            "momentum", List.of(), METRICS, BacktestAttribution.EMPTY,
            UniverseCoverage.UNKNOWN, FactorCoverage.UNKNOWN, BacktestOutcome.UNKNOWN,
            CorporateActionCoverage.UNKNOWN, null, Map.of());
        assertFalse(legacy.toJson().containsKey("profilePin"),
            "旧 11 参构造必须可编译且不含 profilePin");
    }

    @Test
    @SuppressWarnings("unchecked")
    void profilePinIsDeepSnapshotBothDirections() {
        var base = result();
        var weights = new LinkedHashMap<String, Object>();
        weights.put("momentum", 0.5);
        var refs = new ArrayList<Map<String, Object>>();
        var refItem = new LinkedHashMap<String, Object>();
        refItem.put("ref", "custom:fa@1");
        refItem.put("version", 1);
        refs.add(refItem);
        var source = new LinkedHashMap<String, Object>();
        source.put("profileId", "p1");
        source.put("fingerprint", "a".repeat(64));
        source.put("weights", weights);
        source.put("refs", refs);

        var result = base.withProfilePin(source);

        // 修改传入的源嵌套结构不得影响结果。
        weights.put("momentum", 99.0);
        refItem.put("version", 99);
        refs.add(Map.of("ref", "custom:zz@9"));
        source.put("profileId", "hacked");

        var json1 = result.toJson();
        var pin1 = (Map<String, Object>) json1.get("profilePin");
        assertEquals("p1", pin1.get("profileId"));
        assertEquals(0.5, ((Map<String, Object>) pin1.get("weights")).get("momentum"));
        assertEquals(1, ((List<?>) pin1.get("refs")).size());
        assertEquals(1, ((Map<String, Object>) ((List<?>) pin1.get("refs")).get(0))
            .get("version"));

        // 修改 toJson 返回的嵌套结构不得影响之后的 toJson。
        ((Map<String, Object>) pin1.get("weights")).put("momentum", 123.0);
        ((Map<String, Object>) ((List<?>) pin1.get("refs")).get(0)).put("version", 123);
        ((List<Object>) pin1.get("refs")).clear();

        var json2 = result.toJson();
        var pin2 = (Map<String, Object>) json2.get("profilePin");
        assertEquals("p1", pin2.get("profileId"));
        assertEquals(0.5, ((Map<String, Object>) pin2.get("weights")).get("momentum"),
            "toJson 必须每次深拷贝，不暴露内部可变引用");
        assertEquals(1, ((List<?>) pin2.get("refs")).size());
        assertEquals(1, ((Map<String, Object>) ((List<?>) pin2.get("refs")).get(0))
            .get("version"));
    }
}
