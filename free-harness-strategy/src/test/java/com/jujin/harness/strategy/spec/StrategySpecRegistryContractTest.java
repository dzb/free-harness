package com.jujin.harness.strategy.spec;

import com.jujin.harness.backtest.plugin.StrategyPlugin;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.CustomScoringProfileStore;
import com.jujin.harness.strategy.aigu.AiguPlugin;
import com.jujin.harness.strategy.aigu2.Aigu2Plugin;
import com.jujin.harness.strategy.garp.GarpPlugin;
import com.jujin.harness.strategy.momentum.MomentumPlugin;
import com.jujin.harness.strategy.value.ValuePlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** E6 StrategySpec + StrategyRegistry 契约测试。 */
class StrategySpecRegistryContractTest {

    @TempDir
    Path dir;

    private FactorDslRegistry dsl;
    private CustomScoringProfileStore profiles;
    private StrategyRegistry registry;
    private Path strategyRoot;

    @BeforeEach
    void setUp() throws Exception {
        dsl = new FactorDslRegistry(dir.resolve("factors"));
        var fa = dsl.createDraft("fa", "fa", "",
            "factor fa { params: { w: int = 3 [1, 10]; } value: ts_mean(close, $w); }",
            List.of(), "test");
        assertTrue(fa.ok(), fa.code() + " " + fa.message());
        assertTrue(dsl.markValidated("fa", 1, "test").ok());
        var fb = dsl.createDraft("fb", "fb", "", "factor fb { value: close; }",
            List.of(), "test");
        assertTrue(fb.ok(), fb.code() + " " + fb.message());
        assertTrue(dsl.markValidated("fb", 1, "test").ok());

        // 1 参 store：隔离 profile 自身 usage 登记，usage 断言只针对 strategy registry。
        profiles = new CustomScoringProfileStore(dir.resolve("factors/profiles"));
        profiles.create(new CustomScoringProfile("p1", "p1", Map.of("custom:fa@1", 1.0)));
        profiles.create(new CustomScoringProfile("p2", "p2", Map.of("custom:fb@1", 1.0)));

        var plugins = new StrategyPluginRegistry(() -> List.<StrategyPlugin>of(
            new MomentumPlugin(null, null, null, null, null, null),
            new ValuePlugin(null, null, null, null, null, null, null),
            new GarpPlugin(null, null, null, null, null, null),
            new AiguPlugin(null, null, null, null, null, null),
            new Aigu2Plugin(null, null, null, null, null, null)));
        strategyRoot = dir.resolve("factors/strategies");
        registry = new StrategyRegistry(strategyRoot, plugins, profiles, dsl);
    }

    private static StrategySpec spec(String id, String base, String profileId, String fp,
                                     Map<String, Object> params, Map<String, Object> strategyParams,
                                     List<String> tags) {
        return new StrategySpec(id, id, "desc", base, profileId, fp, params,
            strategyParams, tags, 0L, 0L);
    }

    private static StrategySpec momentumSpec(String id) {
        return spec(id, "momentum", "p1", null, Map.of("w", 3),
            Map.of("capital", 500_000), List.of("trend"));
    }

    private Path findStrategyFile(Path root, String id) throws Exception {
        if (!Files.exists(root)) return null;
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                .filter(p -> p.getFileName().toString().equals(id + ".json"))
                .findFirst().orElse(null);
        }
    }

    private static boolean failed(StrategyRegistry.Result r) {
        return r == null || !r.ok();
    }

    private static Map<?, ?> findActive(Map<String, Object> usage, String kind, String ref) {
        List<?> active = (List<?>) usage.get("active");
        for (Object o : active) {
            if (o instanceof Map<?, ?> m && kind.equals(String.valueOf(m.get("kind")))
                && ref.equals(String.valueOf(m.get("ref")))) {
                return m;
            }
        }
        return null;
    }

    @Test
    void createGetListUpdateDeleteAndConflict() throws Exception {
        var r = registry.create(momentumSpec("s1"));
        assertTrue(r.ok(), "create 应成功: " + r.code() + " " + r.message());
        assertNotNull(r.spec());
        assertNotNull(r.spec().profileFingerprint());
        assertEquals(CustomScoringProfileStore.fingerprint(profiles.get("p1")),
            r.spec().profileFingerprint(), "profileFingerprint 应由 registry 计算写入");

        var got = registry.get("s1");
        assertNotNull(got);
        assertEquals("s1", got.id());
        assertEquals("momentum", got.baseStrategy());
        assertEquals("p1", got.profileId());
        assertEquals(Map.of("w", 3), got.params());
        assertEquals(List.of("trend"), got.tags());
        assertEquals(1, registry.list().size());

        var dup = registry.create(momentumSpec("s1"));
        assertTrue(failed(dup));
        assertEquals("CONFLICT", dup.code());

        var missing = registry.update("nope", momentumSpec("nope"));
        assertTrue(failed(missing));
        assertEquals("NOT_FOUND", missing.code());

        var updated = spec("s1", "value", "p1", null, Map.of("w", 4),
            Map.of("capital", 800_000, "trailingStop", false), List.of("a", "b"));
        var up = registry.update("s1", updated);
        assertTrue(up.ok(), "update 应成功: " + up.code() + " " + up.message());
        var after = registry.get("s1");
        assertNotNull(after);
        assertEquals("value", after.baseStrategy());
        assertEquals(Map.of("w", 4), after.params());
        assertEquals(800_000, ((Number) after.strategyParams().get("capital")).intValue());
        assertEquals(false, after.strategyParams().get("trailingStop"));
        assertEquals(List.of("a", "b"), after.tags());
        assertEquals("s1", after.id(), "update 不应改变 id");

        // 存储位置 strategies/{id}.json，合法文件名；0600。
        Path file = findStrategyFile(dir, "s1");
        assertNotNull(file, "应落盘 strategies/s1.json");
        assertTrue(file.endsWith(Path.of("strategies", "s1.json")),
            "存储路径应为 strategies/s1.json: " + file);
        assertEquals("rw-------", PosixFilePermissions.toString(
            Files.getPosixFilePermissions(file)), "文件应 0600");
        var parsed = com.jujin.freeway.commons.json.JsonUtils.parseObject(
            Files.readString(file, StandardCharsets.UTF_8));
        assertNotNull(parsed);
        assertEquals("s1", parsed.getString("id"));
        try (Stream<Path> walk = Files.walk(strategyRoot)) {
            assertTrue(walk.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                "不应残留临时文件");
        }

        // aigu2 是合法已注册插件 id。
        var s2 = spec("s2", "aigu2", null, null, Map.of(), Map.of("capital", 100_000),
            List.of());
        assertTrue(registry.create(s2).ok(), "aigu2 应可作为 baseStrategy");

        // delete 生效。
        registry.delete("s2");
        assertNull(registry.get("s2"), "delete 后 get 应为 null");
    }

    @Test
    void validationRejectsBadSpecsAndAcceptsWhitelist() {
        var bad = List.<StrategySpec>of(
            spec("A1", "momentum", null, null, Map.of(), Map.of(), List.of()),
            spec("x", "momentum", null, null, Map.of(), Map.of(), List.of()),
            spec("a".repeat(65), "momentum", null, null, Map.of(), Map.of(), List.of()),
            spec("ok1", "momentum", null, null, Map.of(), Map.of(), List.of()),
            spec("ok2", "momentum", null, null, Map.of(), Map.of(), List.of()),
            spec("ok3", "momentum", null, null, Map.of(), Map.of(), List.of()),
            spec("ok4", "momentum", null, null, Map.of(), Map.of(), List.of()),
            spec("ok5", "unknown", null, null, Map.of(), Map.of(), List.of()),
            spec("ok6", "momentum", "missing", null, Map.of(), Map.of(), List.of()),
            spec("ok7", "momentum", "p1", "deadbeef", Map.of("w", 3), Map.of(), List.of()),
            spec("ok8", "momentum", "p1", null, Map.of("w", 999), Map.of(), List.of()),
            spec("ok9", "momentum", null, null, Map.of("w", 3), Map.of(), List.of()),
            spec("ok10", "momentum", null, "abc", Map.of(), Map.of(), List.of()),
            spec("ok11", "momentum", null, null, Map.of(), Map.of("foo", 1), List.of()),
            spec("ok12", "momentum", null, null, Map.of(),
                Map.of("capital", Map.of("x", 1)), List.of()),
            spec("ok13", "momentum", null, null, Map.of(),
                Map.of("capital", List.of(1)), List.of()),
            spec("ok14", "momentum", null, null, Map.of(),
                Map.of("stopLoss", Double.NaN), List.of()),
            spec("ok15", "momentum", null, null, Map.of(),
                Map.of("stopLoss", Double.POSITIVE_INFINITY), List.of())
        );
        // 逐项明确构造边界项（name/description/tags 需独立构造）。
        var cases = new ArrayList<Map.Entry<String, StrategySpec>>();
        for (var s : bad.subList(0, 3)) cases.add(Map.entry("bad id/name", s));
        cases.add(Map.entry("name empty", new StrategySpec("n1", "", "d", "momentum",
            null, null, Map.of(), Map.of(), List.of(), 0L, 0L)));
        cases.add(Map.entry("name too long", new StrategySpec("n2", "a".repeat(81), "d",
            "momentum", null, null, Map.of(), Map.of(), List.of(), 0L, 0L)));
        cases.add(Map.entry("desc too long", new StrategySpec("n3", "name", "a".repeat(501),
            "momentum", null, null, Map.of(), Map.of(), List.of(), 0L, 0L)));
        var elevenTags = new ArrayList<String>();
        for (int i = 0; i < 11; i++) elevenTags.add("t" + i);
        cases.add(Map.entry("too many tags", new StrategySpec("n4", "name", "d",
            "momentum", null, null, Map.of(), Map.of(), elevenTags, 0L, 0L)));
        cases.add(Map.entry("blank tag", new StrategySpec("n5", "name", "d",
            "momentum", null, null, Map.of(), Map.of(), List.of("ok", ""), 0L, 0L)));
        cases.add(Map.entry("long tag", new StrategySpec("n6", "name", "d",
            "momentum", null, null, Map.of(), Map.of(), List.of("a".repeat(33)), 0L, 0L)));
        for (var s : bad.subList(7, bad.size())) cases.add(Map.entry("bad spec", s));

        for (var e : cases) {
            StrategyRegistry.Result r;
            try {
                r = registry.create(e.getValue());
            } catch (RuntimeException ex) {
                fail("校验失败应返回 Result 而非抛异常 (" + e.getKey() + "): " + ex);
                continue;
            }
            assertTrue(failed(r), "应拒绝 [" + e.getKey() + "]: " + e.getValue());
            assertNull(registry.get(e.getValue().id()), "失败不得落盘: " + e.getKey());
        }

        // 白名单全部键 + 合法值类型（有限数/布尔/字符串）。
        var sp = new LinkedHashMap<String, Object>();
        sp.put("capital", 500_000);
        sp.put("warmupDays", 0);
        sp.put("trailingStop", true);
        sp.put("reentryConfirmDays", 0);
        sp.put("bearExitConfirmDays", 3);
        sp.put("heldDailyScoring", true);
        sp.put("weeklyTrendConfirm", false);
        sp.put("baseLots", 1);
        sp.put("addProfit", 0.1);
        sp.put("addInterval", 5);
        sp.put("addMax", 3);
        sp.put("firstAddPct", 0.2);
        sp.put("stopLoss", 0.08);
        sp.put("trailing", 0.05);
        sp.put("trailingExit", true);
        sp.put("fullExitBelow", 0.0);
        sp.put("wideStop", 0.15);
        sp.put("maxDrawdown", 0.2);
        var good = spec("good", "momentum", "p1", null, Map.of("w", 3), sp, List.of("ok"));
        var r = registry.create(good);
        assertTrue(r.ok(), "白名单合法 strategyParams 应通过: " + r.code() + " " + r.message());
    }

    @Test
    void specDeepCopiesMutableMapsAndListsAndToJson() {
        var nested = new LinkedHashMap<String, Object>();
        nested.put("k", "v");
        var params = new LinkedHashMap<String, Object>();
        params.put("w", 3);
        params.put("nested", nested);
        var sp = new LinkedHashMap<String, Object>();
        sp.put("capital", 1000);
        var tags = new ArrayList<>(List.of("t1"));
        var s = new StrategySpec("deep", "deep", "d", "momentum", "p1", null,
            params, sp, tags, 0L, 0L);
        params.put("w", 999);
        nested.put("k", "changed");
        sp.put("capital", 9999);
        tags.add("t2");

        assertEquals(3, ((Number) s.params().get("w")).intValue());
        assertEquals("v", ((Map<?, ?>) s.params().get("nested")).get("k"));
        assertEquals(1000, ((Number) s.strategyParams().get("capital")).intValue());
        assertEquals(List.of("t1"), s.tags());
        assertThrows(UnsupportedOperationException.class, () -> s.params().put("x", 1));
        assertThrows(UnsupportedOperationException.class, () -> s.strategyParams().put("x", 1));
        assertThrows(UnsupportedOperationException.class, () -> s.tags().add("x"));
        @SuppressWarnings("unchecked")
        var nestedView = (Map<String, Object>) s.params().get("nested");
        assertThrows(UnsupportedOperationException.class, () -> nestedView.put("x", 1));

        var json = s.toJson();
        assertNotNull(json);
        for (String key : List.of("id", "name", "description", "baseStrategy", "profileId",
            "profileFingerprint", "params", "strategyParams", "tags", "createdAt", "updatedAt")) {
            assertTrue(json.containsKey(key), "toJson 缺键 " + key + ": " + json.keySet());
        }
        assertEquals("deep", json.get("id"));
        json.put("id", "mutated");
        assertEquals("deep", s.id(), "toJson 返回不得反向影响 spec");
    }

    @Test
    void usageActiveHooksOnCreateUpdateAndDelete() {
        assertTrue(registry.create(momentumSpec("s1")).ok());
        var usageFa = dsl.usageReport("fa", 1);
        var active = findActive(usageFa, "strategy", "strategy:s1");
        assertNotNull(active, "create 应登记 active strategy:s1: " + usageFa.get("active"));
        assertTrue(dsl.hasActiveUsage("fa", 1));

        // update 换 profile：旧 ref active 清除，新 ref active 登记。
        var swapped = spec("s1", "momentum", "p2", null, Map.of(),
            Map.of("capital", 500_000), List.of("trend"));
        var up = registry.update("s1", swapped);
        assertTrue(up.ok(), up.code() + " " + up.message());
        assertNull(findActive(dsl.usageReport("fa", 1), "strategy", "strategy:s1"),
            "update 后旧 profile ref 不得残留 active");
        assertFalse(dsl.hasActiveUsage("fa", 1), "fa 不应再有 active");
        var fbActive = findActive(dsl.usageReport("fb", 1), "strategy", "strategy:s1");
        assertNotNull(fbActive, "update 应登记新 ref active: " + dsl.usageReport("fb", 1));
        assertTrue(dsl.hasActiveUsage("fb", 1));

        registry.delete("s1");
        assertNull(findActive(dsl.usageReport("fb", 1), "strategy", "strategy:s1"),
            "delete 应清除 active");
        assertFalse(dsl.hasActiveUsage("fb", 1));

        assertTrue(registry.create(momentumSpec("s2")).ok());
        assertTrue(dsl.hasActiveUsage("fa", 1));
        registry.delete("s2");
        assertFalse(dsl.hasActiveUsage("fa", 1), "delete 应清除 fa active");
    }

    @Test
    void usageWriteFailureIsFailClosedAndObservable() throws Exception {
        assertTrue(registry.create(momentumSpec("s1")).ok());
        Path originalFile = findStrategyFile(dir, "s1");
        assertNotNull(originalFile);
        String originalContent = Files.readString(originalFile, StandardCharsets.UTF_8);
        Path usageDir = dir.resolve("factors/usage");
        var perms = Files.getPosixFilePermissions(usageDir);
        try {
            Files.setPosixFilePermissions(usageDir,
                PosixFilePermissions.fromString("r-x------"));

            boolean createFailed = false;
            try {
                var r = registry.create(spec("s2", "momentum", "p2", null, Map.of(),
                    Map.of("capital", 1), List.of()));
                createFailed = failed(r);
            } catch (RuntimeException e) {
                createFailed = true;
            }
            assertTrue(createFailed, "usage 写失败 create 必须失败（fail-closed）");
            assertNull(registry.get("s2"));
            assertNull(findStrategyFile(dir, "s2"), "失败 create 不得留下策略文件");

            boolean updateFailed = false;
            try {
                var r = registry.update("s1", spec("s1", "value", "p1", null, Map.of("w", 4),
                    Map.of("capital", 999), List.of()));
                updateFailed = failed(r);
            } catch (RuntimeException e) {
                updateFailed = true;
            }
            assertTrue(updateFailed, "usage 写失败 update 必须失败");
            assertEquals(originalContent, Files.readString(originalFile, StandardCharsets.UTF_8),
                "失败 update 不得覆盖旧文件");
            assertEquals("momentum", registry.get("s1").baseStrategy());

            try {
                registry.delete("s1");
            } catch (RuntimeException ignored) {
                // 失败可返回失败 Result/boolean 或抛异常；核心是不得删除策略/文件。
            }
            assertNotNull(registry.get("s1"), "usage 写失败 delete 不得删除策略");
            assertTrue(Files.isRegularFile(originalFile), "旧策略文件必须仍在");
        } finally {
            Files.setPosixFilePermissions(usageDir, perms);
        }
        var up = registry.update("s1", spec("s1", "value", "p1", null, Map.of("w", 4),
            Map.of("capital", 999), List.of()));
        assertTrue(up.ok(), "恢复权限后 update 应成功: " + up.code() + " " + up.message());
        assertEquals("value", registry.get("s1").baseStrategy());
        registry.delete("s1");
        assertNull(registry.get("s1"), "恢复权限后 delete 应成功");
    }

    @Test
    void fromMapRejectsInvalidTypesAndGetHidesCorruptFiles() throws Exception {
        java.util.function.Supplier<java.util.Map<String, Object>> base = () -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", "fm1");
            m.put("name", "fm1");
            m.put("baseStrategy", "momentum");
            return m;
        };
        Map<Map<String, Object>, String> bad = new LinkedHashMap<>();
        var m = base.get(); m.put("strategyParams", "abc"); bad.put(m, "strategyParams string");
        m = base.get(); m.put("strategyParams", List.of(1)); bad.put(m, "strategyParams array");
        m = base.get(); m.put("params", List.of(1)); bad.put(m, "params array");
        m = base.get(); m.put("params", "abc"); bad.put(m, "params string");
        m = base.get(); m.put("tags", "x"); bad.put(m, "tags string");
        m = base.get(); m.put("tags", java.util.Arrays.asList((Object) null)); bad.put(m, "tags [null]");
        m = base.get(); m.put("tags", List.of(1)); bad.put(m, "tags [number]");
        m = base.get(); m.put("name", 123); bad.put(m, "name number");
        m = base.get(); m.put("description", 123); bad.put(m, "description number");
        m = base.get(); m.put("profileId", 123); bad.put(m, "profileId number");
        m = base.get(); m.put("createdAt", "notnum"); bad.put(m, "createdAt string");
        m = base.get(); m.put("updatedAt", "notnum"); bad.put(m, "updatedAt string");
        for (var e : bad.entrySet()) {
            assertNull(StrategySpec.fromMap(e.getKey()), "fromMap 应拒绝 " + e.getValue());
        }
        assertNotNull(StrategySpec.fromMap(base.get()), "合法 map 应解析");

        assertTrue(registry.create(momentumSpec("good")).ok());
        Files.createDirectories(strategyRoot);
        Files.writeString(strategyRoot.resolve("badjson.json"), "{not-json", StandardCharsets.UTF_8);
        Files.writeString(strategyRoot.resolve("badparams.json"),
            "{\"id\":\"badparams\",\"name\":\"x\",\"baseStrategy\":\"momentum\",\"params\":[]}",
            StandardCharsets.UTF_8);
        Files.writeString(strategyRoot.resolve("missingname.json"),
            "{\"id\":\"missingname\",\"baseStrategy\":\"momentum\"}",
            StandardCharsets.UTF_8);
        assertNull(registry.get("badjson"), "损坏 JSON 文件 get 应返回 null");
        assertNull(registry.get("badparams"), "坏 params 形状 get 应返回 null");
        assertNull(registry.get("missingname"), "缺 name 形状 get 应返回 null");
        var ids = registry.list().stream().map(StrategySpec::id).toList();
        assertEquals(List.of("good"), ids, "list 不得包含损坏形状文件");
    }

    @Test
    void resolveBacktestParamsMergeAndRejectProtectedOverrides() {
        var r = registry.create(spec("rs", "momentum", "p1", null, Map.of("w", 3),
            Map.of("capital", 500_000, "trailingStop", false, "stopLoss", 0.08),
            List.of("t")));
        assertTrue(r.ok(), r.code() + " " + r.message());
        String fp = registry.get("rs").profileFingerprint();

        var overrides = new LinkedHashMap<String, Object>();
        overrides.put("start", "2026-03-02");
        overrides.put("end", "2026-03-31");
        overrides.put("capital", 800_000);
        overrides.put("warmupDays", 20);
        var merged = registry.resolveBacktestParams("rs", overrides);
        assertEquals("momentum", merged.get("strategy"));
        assertEquals("p1", merged.get("profileId"));
        assertEquals(fp, merged.get("profileFingerprint"));
        assertEquals(Map.of("w", 3), merged.get("params"));
        assertEquals(800_000, ((Number) merged.get("capital")).intValue(),
            "request overrides 应覆盖 strategyParams.capital");
        assertEquals(false, merged.get("trailingStop"));
        assertEquals(0.08, ((Number) merged.get("stopLoss")).doubleValue(), 1e-9);
        assertEquals(20, ((Number) merged.get("warmupDays")).intValue());
        assertEquals("2026-03-02", merged.get("start"));
        assertEquals("2026-03-31", merged.get("end"));

        for (String key : List.of("strategy", "profileId", "profileFingerprint", "params")) {
            Object badVal = key.equals("params") ? Map.of("w", 4) : "x";
            assertThrows(IllegalArgumentException.class,
                () -> registry.resolveBacktestParams("rs", Map.of(key, badVal)),
                "overrides 不得覆盖 " + key);
        }
        assertThrows(IllegalArgumentException.class,
            () -> registry.resolveBacktestParams("missing", Map.of()));

        var noProfile = registry.create(spec("builtin", "value", null, null, Map.of(),
            Map.of("capital", 300_000), List.of()));
        assertTrue(noProfile.ok(), noProfile.code() + " " + noProfile.message());
        var merged2 = registry.resolveBacktestParams("builtin",
            Map.of("start", "2026-03-02", "end", "2026-03-31"));
        assertEquals("value", merged2.get("strategy"));
        assertTrue(merged2.get("profileId") == null, "无画像不得带 profileId");
        assertTrue(merged2.get("profileFingerprint") == null, "无画像不得带 fingerprint");
        Object p2 = merged2.get("params");
        assertTrue(p2 == null || (p2 instanceof Map<?, ?> m && m.isEmpty()),
            "无画像 params 应为空: " + p2);
        assertEquals(300_000, ((Number) merged2.get("capital")).intValue());
    }
}
