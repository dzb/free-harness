package com.jujin.harness.factor.score;

import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** E5b-2 画像 pin 契约：可运行性校验、refs 快照、稳定 toJson、不可变快照。 */
class CustomProfilePinContractTest {

    @TempDir
    Path dir;

    private FactorDslRegistry registry() {
        var r = new FactorDslRegistry(dir.resolve("reg"));
        assertTrue(r.createDraft("fa", "fa", "", "factor fa { value: close; }",
            List.of(), "u").ok());
        assertTrue(r.markValidated("fa", 1, "v").ok());
        assertTrue(r.createDraft("fb", "fb", "", "factor fb { value: volume; }",
            List.of(), "u").ok());
        assertTrue(r.markValidated("fb", 1, "v").ok());
        assertTrue(r.publish("fb", 1).ok());
        assertTrue(r.createDraft("fd", "fd", "", "factor fd { value: close; }",
            List.of(), "u").ok());   // DRAFT
        return r;
    }

    private static CustomScoringProfile profile(String id, Map<String, Double> weights) {
        return new CustomScoringProfile(id, "name", weights);
    }

    @Test
    void pinExposesStableSortedRefsAndFingerprint() {
        var registry = registry();
        var weights = new LinkedHashMap<String, Double>();
        weights.put("custom:fb@1", 0.25);
        weights.put("momentum", 0.5);
        weights.put("custom:fa@1", 0.75);
        var profile = profile("p1", weights);
        var pin = CustomProfilePin.of(profile, registry);
        Map<String, Object> json = pin.toJson();

        assertEquals("p1", json.get("profileId"));
        assertEquals(CustomScoringProfileStore.fingerprint(profile), json.get("fingerprint"));
        assertEquals(profile.weights(), json.get("weights"));

        @SuppressWarnings("unchecked")
        var refs = (List<Map<String, Object>>) json.get("refs");
        assertNotNull(refs);
        assertEquals(List.of("custom:fa@1", "custom:fb@1"),
            refs.stream().map(r -> String.valueOf(r.get("ref"))).toList(),
            "refs 仅含 custom 且按 ref 排序");
        var fa = registry.resolve("custom:fa@1");
        var fb = registry.resolve("custom:fb@1");
        var faJson = refs.get(0);
        assertEquals("custom:fa@1", faJson.get("ref"));
        assertEquals(1, ((Number) faJson.get("version")).intValue());
        assertEquals(fa.sourceHash(), faJson.get("sourceHash"));
        assertEquals(fa.status().name(),
            String.valueOf(faJson.get("status")).toUpperCase(Locale.ROOT));
        var fbJson = refs.get(1);
        assertEquals("custom:fb@1", fbJson.get("ref"));
        assertEquals(1, ((Number) fbJson.get("version")).intValue());
        assertEquals(fb.sourceHash(), fbJson.get("sourceHash"));
        assertEquals(fb.status().name(),
            String.valueOf(fbJson.get("status")).toUpperCase(Locale.ROOT));

        assertEquals(json, CustomProfilePin.of(profile, registry).toJson(),
            "同 profile 的 pin 序列化应稳定");
    }

    @Test
    void pinSnapshotIsImmutableAndBuiltinOnlyAllowed() {
        var registry = registry();
        var mutable = new LinkedHashMap<String, Double>();
        mutable.put("custom:fa@1", 1.0);
        var profile = profile("p1", mutable);
        var pin = CustomProfilePin.of(profile, registry);
        var before = new LinkedHashMap<>(pin.toJson());
        mutable.put("custom:fb@1", 2.0);
        mutable.put("custom:fa@1", 9.0);
        assertEquals(before, pin.toJson(), "修改原始 weights map 不得影响 pin");
        @SuppressWarnings("unchecked")
        var weights = (Map<String, Double>) pin.toJson().get("weights");
        assertEquals(Map.of("custom:fa@1", 1.0), weights);

        var builtin = profile("p2", Map.of("momentum", 1.0));
        var builtinJson = CustomProfilePin.of(builtin, registry).toJson();
        assertEquals("p2", builtinJson.get("profileId"));
        @SuppressWarnings("unchecked")
        var refs = (List<?>) builtinJson.get("refs");
        assertNotNull(refs);
        assertTrue(refs.isEmpty(), "仅内置权重的 profile 允许，refs 为空");
    }

    @Test
    void pinRejectsUnrunnableOrMissingCustomRefs() {
        var registry = registry();
        assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(profile("px", Map.of("custom:fa@2", 1.0)), registry),
            "版本不存在必须拒绝");
        try {
            CustomProfilePin.of(profile("px", Map.of("custom:fa@2", 1.0)), registry);
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("custom:fa@2"), e.getMessage());
        }

        assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(profile("px", Map.of("custom:nope@1", 1.0)), registry),
            "因子不存在必须拒绝");
        try {
            CustomProfilePin.of(profile("px", Map.of("custom:nope@1", 1.0)), registry);
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("custom:nope@1"), e.getMessage());
        }

        assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(profile("px", Map.of("custom:fd@1", 1.0)), registry),
            "DRAFT 状态不可运行，必须拒绝");
        try {
            CustomProfilePin.of(profile("px", Map.of("custom:fd@1", 1.0)), registry);
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("custom:fd@1"), e.getMessage());
        }
    }

    @Test
    void nullInputsRejected() {
        var registry = registry();
        assertThrows(IllegalArgumentException.class,
            () -> CustomProfilePin.of(null, registry));
        assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(profile("px", Map.of("momentum", 1.0)), null));
    }

    /** 带 DSL 参数的因子注册表：fa 有 w:int[1,10]，fb 无参数，fw 窗口参数。 */
    private FactorDslRegistry paramRegistry(String sub) {
        var r = new FactorDslRegistry(dir.resolve(sub));
        assertTrue(r.createDraft("fa", "fa", "",
            "factor fa { params: { w: int = 3 [1, 10]; } value: ts_mean(close, $w); }",
            List.of(), "u").ok());
        assertTrue(r.markValidated("fa", 1, "v").ok());
        assertTrue(r.createDraft("fb", "fb", "", "factor fb { value: volume; }",
            List.of(), "u").ok());
        assertTrue(r.markValidated("fb", 1, "v").ok());
        assertTrue(r.createDraft("fw", "fw", "",
            "factor fw { params: { n: int = 3; } value: ts_mean(close, $n); }",
            List.of(), "u").ok());
        assertTrue(r.markValidated("fw", 1, "v").ok());
        return r;
    }

    @Test
    @SuppressWarnings("unchecked")
    void pinWithParamsIncludesSortedParamsHashesAndRefMetadata() {
        var registry = paramRegistry("param-reg-main");
        var profile = profile("pp", Map.of("custom:fa@1", 0.5, "custom:fb@1", 0.5));
        var params = new LinkedHashMap<String, Object>();
        params.put("custom:fb@1", new LinkedHashMap<String, Object>());
        var faOverrides = new LinkedHashMap<String, Object>();
        faOverrides.put("w", 10);
        params.put("custom:fa@1", faOverrides);

        var pin = CustomProfilePin.of(profile, registry, params);
        var json = pin.toJson();

        var pinParams = (Map<String, Object>) json.get("params");
        assertNotNull(pinParams, "pin JSON 必须含规范化 per-ref params");
        assertEquals(List.of("custom:fa@1", "custom:fb@1"),
            List.copyOf(pinParams.keySet()), "per-ref params key 应按字典序稳定输出");
        assertEquals(Map.of("w", 10), pinParams.get("custom:fa@1"));
        assertEquals(Map.of(), pinParams.get("custom:fb@1"));
        assertEquals(pinParams, pin.paramsByRef(), "paramsByRef() 应与 toJson().params 一致");

        // 修改源 params（含嵌套覆盖 map）不影响 pin。
        faOverrides.put("w", 999);
        ((Map<String, Object>) params.get("custom:fb@1")).put("extra", 1);
        params.put("custom:fa@1", Map.of("w", 1));
        assertEquals(pinParams, pin.toJson().get("params"),
            "pin 后修改源 params 不得影响 pin");

        var refs = (List<Map<String, Object>>) json.get("refs");
        assertEquals(List.of("custom:fa@1", "custom:fb@1"),
            refs.stream().map(r -> String.valueOf(r.get("ref"))).toList());
        var faJson = refs.get(0);
        var fbJson = refs.get(1);
        var faArtifact = registry.resolve("custom:fa@1");
        var fbArtifact = registry.resolve("custom:fb@1");
        String faHash = CustomFactorPanelStore.paramsHash(Map.of("w", 10));
        String fbHash = CustomFactorPanelStore.paramsHash(Map.of());

        assertEquals(faHash, faJson.get("paramsHash"));
        assertEquals(fbHash, fbJson.get("paramsHash"));
        assertNotEquals(faJson.get("paramsHash"), fbJson.get("paramsHash"),
            "各 ref paramsHash 应独立按各自覆盖计算");
        for (var pair : List.of(Map.entry(faJson, faArtifact), Map.entry(fbJson, fbArtifact))) {
            var refJson = pair.getKey();
            var artifact = pair.getValue();
            assertEquals("custom:" + artifact.id() + "@" + artifact.version(),
                refJson.get("ref"));
            assertEquals(artifact.version(), ((Number) refJson.get("version")).intValue());
            assertEquals(artifact.sourceHash(), refJson.get("sourceHash"));
            assertEquals(artifact.dslVersion(), ((Number) refJson.get("dslVersion")).intValue());
            assertEquals(artifact.fieldRegistry(), ((Number) refJson.get("fieldRegistry")).intValue());
            assertEquals(artifact.status().name(), refJson.get("status"));
            assertNotNull(refJson.get("paramsHash"));
        }

        // 单 ref 扁平标量 params 规范化为同形状 per-ref，且与显式 per-ref 等价。
        var single = profile("ps", Map.of("custom:fa@1", 1.0));
        var flatPin = CustomProfilePin.of(single, registry, Map.of("w", 10));
        var perRefPin = CustomProfilePin.of(single, registry,
            Map.of("custom:fa@1", Map.of("w", 10)));
        assertEquals(Map.of("custom:fa@1", Map.of("w", 10)),
            flatPin.toJson().get("params"));
        assertEquals(perRefPin.toJson(), flatPin.toJson(),
            "单 ref 扁平 params 与 per-ref 规范化结果必须一致");

        var pin2 = CustomProfilePin.of(single, registry, Map.of("w", 5));
        assertNotEquals(flatPin.toJson().get("params"), pin2.toJson().get("params"));
        assertNotEquals(flatPin.toJson(), pin2.toJson(), "同 ref 不同 params 必须改变 pin 快照");
    }

    @Test
    void dslParameterValidationMatchesFactorRunSemantics() {
        var registry = paramRegistry("param-reg-validate");
        var profile = profile("pv", Map.of("custom:fa@1", 1.0));

        var unknown = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(profile, registry, Map.of("zzz", 1)));
        assertTrue(unknown.getMessage().contains("custom:fa@1"), unknown.getMessage());
        assertTrue(unknown.getMessage().contains("未知参数: zzz"), unknown.getMessage());

        var type = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(profile, registry, Map.of("w", "10")));
        assertTrue(type.getMessage().contains("custom:fa@1"), type.getMessage());
        assertTrue(type.getMessage().contains("参数类型不兼容: w"), type.getMessage());

        var range = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(profile, registry, Map.of("w", 999)));
        assertTrue(range.getMessage().contains("custom:fa@1"), range.getMessage());
        assertTrue(range.getMessage().contains("参数 $w 超出范围"), range.getMessage());

        var nonInt = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(profile, registry, Map.of("w", 2.5)));
        assertTrue(nonInt.getMessage().contains("custom:fa@1"), nonInt.getMessage());
        assertTrue(nonInt.getMessage().contains("参数 $w 必须是整数"), nonInt.getMessage());

        var windowPin = profile("pw", Map.of("custom:fw@1", 1.0));
        var window = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(windowPin, registry, Map.of("n", 251)));
        assertTrue(window.getMessage().contains("custom:fw@1"), window.getMessage());
        assertTrue(window.getMessage().contains("窗口参数 $n 需在 1..250"),
            window.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void mixedProfileRejectsFlatParamsButAcceptsPerRef() {
        var registry = paramRegistry("param-reg-mixed");
        var mixed = profile("pm", Map.of("custom:fa@1", 0.5, "custom:fb@1", 0.5));

        var flat = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(mixed, registry, Map.of("w", 10)),
            "有参+无参混合画像的扁平 {w:10} 必须拒绝");
        assertTrue(flat.getMessage().contains("custom:fb@1"), flat.getMessage());
        assertTrue(flat.getMessage().contains("未知参数: w"), flat.getMessage());

        var perRef = new LinkedHashMap<String, Object>();
        perRef.put("custom:fb@1", Map.of());
        perRef.put("custom:fa@1", Map.of("w", 10));
        var pin = CustomProfilePin.of(mixed, registry, perRef);
        var params = (Map<String, Object>) pin.toJson().get("params");
        assertEquals(Map.of("custom:fa@1", Map.of("w", 10), "custom:fb@1", Map.of()), params);

        var emptyFlat = CustomProfilePin.of(mixed, registry, Map.of());
        assertEquals(Map.of("custom:fa@1", Map.of(), "custom:fb@1", Map.of()),
            emptyFlat.toJson().get("params"));

        var unknownRef = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(mixed, registry, Map.of("custom:zz@1", Map.of())));
        assertTrue(unknownRef.getMessage().contains("custom:zz@1"), unknownRef.getMessage());

        var mixedKeys = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(mixed, registry,
                Map.of("custom:fa@1", Map.of("w", 10), "extra", 1)));
        assertTrue(mixedKeys.getMessage().contains("混用"), mixedKeys.getMessage());

        var nonMap = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(mixed, registry, Map.of("custom:fa@1", 5)));
        assertTrue(nonMap.getMessage().contains("custom:fa@1"), nonMap.getMessage());
    }

    @Test
    void pinRejectsInvalidWeightsAndParamsKeysValues() {
        var registry = registry();
        assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(profile("px", Map.of("momentum", Double.NaN)), registry),
            "built-in NaN 权重必须拒绝");
        assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(profile("px", Map.of("momentum", 0.0)), registry),
            "0 权重必须拒绝");
        assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(profile("px", Map.of("not_a_factor", 1.0)), registry),
            "未知 Factor 权重必须拒绝");

        var valid = profile("px", Map.of("momentum", 1.0));
        var nullKey = new LinkedHashMap<String, Object>();
        nullKey.put(null, 1);
        assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(valid, registry, nullKey), "params null key 必须拒绝");
        var blankKey = new LinkedHashMap<String, Object>();
        blankKey.put("  ", 1);
        assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(valid, registry, blankKey), "params 空 key 必须拒绝");
        var nullValue = new LinkedHashMap<String, Object>();
        nullValue.put("k", null);
        assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(valid, registry, nullValue), "params null value 必须拒绝");

        // 无 custom refs：非空 params 拒绝，空 {} / Map.of() 正常。
        var builtinBad = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(valid, registry, Map.of("k", 1)),
            "无 custom refs 的非空 params 必须拒绝");
        assertTrue(builtinBad.getMessage().contains("无 custom"), builtinBad.getMessage());
        assertEquals(Map.of(), CustomProfilePin.of(valid, registry, Map.of()).toJson().get("params"));
        assertEquals(Map.of(), CustomProfilePin.of(valid, registry,
            new LinkedHashMap<String, Object>()).toJson().get("params"),
            "无 custom refs 传 {} 等同空");

        // 覆盖值仅允许 JSON 标量；对象/数组/NaN/Infinity 拒绝。
        var paramRegistry = paramRegistry("param-reg-scalar");
        var custom = profile("pc", Map.of("custom:fa@1", 1.0));
        var nested = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(custom, paramRegistry, Map.of("w", Map.of("x", 1))));
        assertTrue(nested.getMessage().contains("custom:fa@1"), nested.getMessage());
        assertTrue(nested.getMessage().contains("仅支持 JSON 标量"), nested.getMessage());
        var array = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(custom, paramRegistry, Map.of("w", List.of(1, 2))));
        assertTrue(array.getMessage().contains("仅支持 JSON 标量"), array.getMessage());
        var nan = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(custom, paramRegistry, Map.of("w", Double.NaN)));
        assertTrue(nan.getMessage().contains("有限数"), nan.getMessage());
        var inf = assertThrows(IllegalArgumentException.class, () ->
            CustomProfilePin.of(custom, paramRegistry, Map.of("w", Double.POSITIVE_INFINITY)));
        assertTrue(inf.getMessage().contains("有限数"), inf.getMessage());
    }
}
