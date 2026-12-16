package com.jujin.harness.strategy.spec;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.backtest.plugin.StrategyPlugin;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;
import com.jujin.harness.factor.dsl.DslStatus;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.CustomScoringProfileStore;
import com.jujin.harness.strategy.aigu.AiguPlugin;
import com.jujin.harness.strategy.aigu2.Aigu2Plugin;
import com.jujin.harness.strategy.garp.GarpPlugin;
import com.jujin.harness.strategy.momentum.MomentumPlugin;
import com.jujin.harness.strategy.value.ValuePlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** E8 StrategySpec 版本化 + 生命周期（publish/retire/GC）契约测试。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class StrategyLifecycleContractTest {

    private static final List<String> GC_PROPS =
        List.of("strategy.gc.draftDays", "strategy.gc.retiredDays");

    @TempDir
    Path dir;

    private FactorDslRegistry dsl;
    private CustomScoringProfileStore profiles;
    private StrategyPluginRegistry plugins;
    private StrategyRegistry registry;
    private Path strategyRoot;
    private final Map<String, String> oldProps = new LinkedHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        for (String k : GC_PROPS) oldProps.put(k, System.getProperty(k));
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
        profiles = new CustomScoringProfileStore(dir.resolve("factors/profiles"));
        profiles.create(new CustomScoringProfile("p1", "p1", Map.of("custom:fa@1", 1.0)));
        profiles.create(new CustomScoringProfile("p2", "p2", Map.of("custom:fb@1", 1.0)));
        plugins = new StrategyPluginRegistry(() -> List.<StrategyPlugin>of(
            new MomentumPlugin(null, null, null, null, null, null),
            new ValuePlugin(null, null, null, null, null, null, null),
            new GarpPlugin(null, null, null, null, null, null),
            new AiguPlugin(null, null, null, null, null, null),
            new Aigu2Plugin(null, null, null, null, null, null)));
        strategyRoot = dir.resolve("strategies");
        registry = new StrategyRegistry(strategyRoot, plugins, profiles, dsl);
    }

    @AfterEach
    void tearDown() {
        for (var e : oldProps.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private static StrategySpec spec(String id, String base, String profileId,
                                     Map<String, Object> params, Map<String, Object> strategyParams) {
        return new StrategySpec(id, id, "desc", base, profileId, null, params,
            strategyParams, List.of("t"), 0L, 0L);
    }

    private static StrategySpec momentumSpec(String id) {
        return spec(id, "momentum", "p1", Map.of("w", 3), Map.of("capital", 500_000));
    }

    private Path findFile(String name) throws Exception {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile)
                .filter(p -> p.getFileName().toString().equals(name))
                .findFirst().orElse(null);
        }
    }

    private static List<Map<String, Object>> jsonLines(Path file) throws Exception {
        var out = new ArrayList<Map<String, Object>>();
        if (!Files.exists(file)) return out;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            var o = JsonUtils.parseObject(line);
            if (o != null) out.add(o.toMap());
        }
        return out;
    }

    private static boolean failed(StrategyRegistry.Result r) {
        return r == null || !r.ok();
    }

    @Test
    void specFieldsLegacyCompatibilityAndVersionedStorage() throws Exception {
        // 11 参构造默认 version=1, DRAFT；toJson 含 version/status；withVersion/withStatus 不可变。
        var s = spec("s0", "momentum", null, Map.of(), Map.of());
        assertEquals(1, s.version());
        assertEquals(DslStatus.DRAFT, s.status());
        var json = s.toJson();
        assertEquals(1, ((Number) json.get("version")).intValue());
        assertEquals("draft", String.valueOf(json.get("status")));
        var v2 = s.withVersion(2);
        var pub = v2.withStatus(DslStatus.PUBLISHED);
        assertEquals(1, s.version(), "withVersion 不得修改原实例");
        assertEquals(DslStatus.DRAFT, s.status());
        assertEquals(2, pub.version());
        assertEquals(DslStatus.PUBLISHED, pub.status());

        // fromMap 旧文件缺 version/status → v1/PUBLISHED。
        var oldMap = new LinkedHashMap<String, Object>();
        oldMap.put("id", "legacy");
        oldMap.put("name", "legacy");
        oldMap.put("baseStrategy", "momentum");
        var legacy = StrategySpec.fromMap(oldMap);
        assertNotNull(legacy);
        assertEquals(1, legacy.version());
        assertEquals(DslStatus.PUBLISHED, legacy.status(), "legacy 文件应默认 PUBLISHED");
        var withMeta = new LinkedHashMap<String, Object>(oldMap);
        withMeta.put("version", 3);
        withMeta.put("status", "RETIRED");
        var parsedMeta = StrategySpec.fromMap(withMeta);
        assertNotNull(parsedMeta);
        assertEquals(3, parsedMeta.version());
        assertEquals(DslStatus.RETIRED, parsedMeta.status());

        // 新存储 strategies/{id}/v1.json，0600；create 为 DRAFT。
        var created = registry.create(momentumSpec("s1"));
        assertTrue(created.ok(), created.code() + " " + created.message());
        var v1 = registry.get("s1", 1);
        assertNotNull(v1);
        assertEquals(1, v1.version());
        assertEquals(DslStatus.DRAFT, v1.status());
        Path file = strategyRoot.resolve("s1").resolve("v1.json");
        assertTrue(Files.isRegularFile(file), "应落盘 strategies/s1/v1.json: " + file);
        assertTrue(file.endsWith(Path.of("strategies", "s1", "v1.json")));
        assertEquals("rw-------", PosixFilePermissions.toString(
            Files.getPosixFilePermissions(file)), "v1.json 应 0600");

        // 旧 strategies/{id}.json 兼容读取为 v1/PUBLISHED，并可解析回测参数。
        Files.createDirectories(strategyRoot);
        Files.writeString(strategyRoot.resolve("legacy.json"),
            "{\"id\":\"legacy\",\"name\":\"legacy\",\"baseStrategy\":\"momentum\","
                + "\"strategyParams\":{\"capital\":123456}}", StandardCharsets.UTF_8);
        var legacyLoaded = registry.get("legacy");
        assertNotNull(legacyLoaded, "应读取旧 strategies/legacy.json");
        assertEquals(1, legacyLoaded.version());
        assertEquals(DslStatus.PUBLISHED, legacyLoaded.status());
        var resolved = registry.resolveBacktestParams("legacy", Map.of());
        assertEquals("momentum", resolved.get("strategy"));
        assertEquals(123456, ((Number) resolved.get("capital")).intValue());
    }

    @Test
    void createUpdateVersionPublishRetireAndDeleteLifecycle() throws Exception {
        var c1 = registry.create(momentumSpec("s1"));
        assertTrue(c1.ok(), c1.code() + " " + c1.message());
        assertEquals(DslStatus.DRAFT, registry.get("s1").status());
        assertEquals(1, registry.get("s1").version());

        // create 后不登记 active usage。
        assertFalse(dsl.hasActiveUsage("fa", 1), "create draft 不得登记 active");
        assertTrue(failed(registry.create(momentumSpec("s1"))), "重复 id 应 CONFLICT");
        assertEquals("CONFLICT", registry.create(momentumSpec("s1")).code());

        // 最新 DRAFT 时 update 原地更新，不产生新版本；createdAt 保留、updatedAt 增长。
        long created = registry.get("s1").createdAt();
        long updated0 = registry.get("s1").updatedAt();
        Thread.sleep(5);
        var up1 = registry.update("s1", spec("s1", "value", "p1", Map.of("w", 3),
            Map.of("capital", 600_000)));
        assertTrue(up1.ok(), up1.code() + " " + up1.message());
        assertEquals(1, registry.versions("s1").size(), "DRAFT update 应原地更新");
        assertEquals("value", registry.get("s1").baseStrategy());
        assertEquals(600_000, ((Number) registry.get("s1").strategyParams().get("capital")).intValue());
        assertEquals(created, registry.get("s1").createdAt());
        assertTrue(registry.get("s1").updatedAt() > updated0);
        assertEquals("value", registry.get("s1", 1).baseStrategy());
        assertTrue(Files.isRegularFile(strategyRoot.resolve("s1/v1.json")));

        // publish 仅 DRAFT→PUBLISHED。
        var pub1 = registry.publish("s1", 1);
        assertTrue(pub1.ok(), pub1.code() + " " + pub1.message());
        assertEquals(DslStatus.PUBLISHED, registry.get("s1", 1).status());
        assertFalse(registry.publish("s1", 1).ok(), "PUBLISHED 不得再次 publish");

        // PUBLISHED 后 update 创建 v2 DRAFT，不修改 v1 内容。
        var up2 = registry.update("s1", spec("s1", "momentum", "p2", Map.of(),
            Map.of("capital", 700_000)));
        assertTrue(up2.ok(), up2.code() + " " + up2.message());
        assertEquals(2, registry.versions("s1").size());
        assertEquals(2, registry.get("s1").version(), "get(id) 返回最新版本（含 draft）");
        assertEquals(DslStatus.DRAFT, registry.get("s1").status());
        assertEquals("value", registry.get("s1", 1).baseStrategy(), "PUBLISHED v1 不得被 update 改写");
        assertEquals(DslStatus.PUBLISHED, registry.get("s1", 1).status());
        assertEquals(created, registry.get("s1", 1).createdAt());

        // createVersion：创建下一 DRAFT 版本；id 必填/一致；不存在 NOT_FOUND。
        var cv = registry.createVersion("s1",
            spec("s1", "value", "p2", Map.of(), Map.of("capital", 800_000)));
        assertTrue(cv.ok(), cv.code() + " " + cv.message());
        assertEquals(3, registry.get("s1").version());
        assertEquals(DslStatus.DRAFT, registry.get("s1").status());
        assertEquals(2, registry.get("s1", 2).version(), "已有 draft v2 保留");
        assertEquals("momentum", registry.get("s1", 2).baseStrategy());
        assertEquals("value", registry.get("s1", 3).baseStrategy());
        assertTrue(failed(registry.createVersion("missing",
            spec("missing", "momentum", null, Map.of(), Map.of()))));
        assertEquals("NOT_FOUND", registry.createVersion("missing",
            spec("missing", "momentum", null, Map.of(), Map.of())).code());
        var mismatch = registry.createVersion("s1",
            spec("other", "momentum", null, Map.of(), Map.of()));
        assertTrue(failed(mismatch), "body id 与路径不一致应失败");

        var all = registry.list();
        assertEquals(List.of(1, 2, 3), all.stream()
            .filter(x -> x.id().equals("s1")).map(StrategySpec::version).toList(),
            "list 返回所有版本并按 id,version 排序");
        assertEquals(List.of(1, 2, 3), registry.versions("s1").stream()
            .map(StrategySpec::version).toList());

        // 默认 resolve 用最新 PUBLISHED（v1），而非最新 draft；id@N 必须 PUBLISHED。
        var def1 = registry.resolveBacktestParams("s1", Map.of());
        assertEquals("value", def1.get("strategy"), "默认应解析 PUBLISHED v1");
        assertEquals("p1", def1.get("profileId"));
        var at1 = registry.resolveBacktestParams("s1@1", Map.of());
        assertEquals("value", at1.get("strategy"));
        assertThrows(IllegalArgumentException.class,
            () -> registry.resolveBacktestParams("s1@2", Map.of()), "draft 版本不得回测");
        assertThrows(IllegalArgumentException.class,
            () -> registry.resolveBacktestParams("s1@3", Map.of()), "draft 版本不得回测");
        assertThrows(IllegalArgumentException.class,
            () -> registry.resolveBacktestParams("s1@99", Map.of()));

        // publish v2：v1 自动 DEPRECATED，单 published 不变量；默认解析切到 v2。
        var pub2 = registry.publish("s1", 2);
        assertTrue(pub2.ok(), pub2.code() + " " + pub2.message());
        assertEquals(DslStatus.DEPRECATED, registry.get("s1", 1).status());
        assertEquals(DslStatus.PUBLISHED, registry.get("s1", 2).status());
        assertEquals(DslStatus.DRAFT, registry.get("s1", 3).status());
        var def2 = registry.resolveBacktestParams("s1", Map.of());
        assertEquals("momentum", def2.get("strategy"));
        assertEquals("p2", def2.get("profileId"));
        assertEquals("momentum", registry.resolveBacktestParams("s1@2", Map.of()).get("strategy"));
        assertThrows(IllegalArgumentException.class,
            () -> registry.resolveBacktestParams("s1@1", Map.of()),
            "DEPRECATED 非 PUBLISHED 不得回测");

        // retire：仅 PUBLISHED/DEPRECATED；retire 当前 PUBLISHED 后无 published → 默认 resolve IAE。
        assertFalse(registry.retire("s1", 3).ok(), "DRAFT 不得 retire");
        var ret2 = registry.retire("s1", 2);
        assertTrue(ret2.ok(), ret2.code() + " " + ret2.message());
        assertEquals(DslStatus.RETIRED, registry.get("s1", 2).status());
        assertThrows(IllegalArgumentException.class,
            () -> registry.resolveBacktestParams("s1", Map.of()),
            "无 PUBLISHED 版本时默认 resolve 应 IAE");
        assertFalse(registry.publish("s1", 2).ok(), "RETIRED 不得 publish");
        var ret1 = registry.retire("s1", 1);
        assertTrue(ret1.ok(), "DEPRECATED 可 retire");
        assertEquals(DslStatus.RETIRED, registry.get("s1", 1).status());

        // delete：仅最新 DRAFT 可删；存在 published 的 s2：删 draft 保留 published，
        // 最新为 published 时 INVALID_ARGUMENT；不存在 NOT_FOUND。
        assertEquals("NOT_FOUND", registry.delete("missing").code());
        assertTrue(registry.create(momentumSpec("s2")).ok());
        assertTrue(registry.publish("s2", 1).ok());
        assertEquals("INVALID_ARGUMENT", registry.delete("s2").code(),
            "最新为 PUBLISHED 时 delete 应 INVALID_ARGUMENT");
        assertNotNull(registry.get("s2", 1), "published 版本不得删除");
        assertTrue(registry.update("s2", spec("s2", "value", null, Map.of(), Map.of())).ok());
        assertEquals(2, registry.versions("s2").size());
        var delDraft = registry.delete("s2");
        assertTrue(delDraft.ok(), "最新为 DRAFT 时可删除 draft: "
            + delDraft.code() + " " + delDraft.message());
        assertNull(registry.get("s2", 2), "draft 文件应删除");
        assertNotNull(registry.get("s2", 1), "published v1 必须保留");
        assertEquals(DslStatus.PUBLISHED, registry.get("s2", 1).status());
        assertEquals(1, registry.versions("s2").size());
    }

    @Test
    void usageTracksOnlyPublishedVersionAndClearsOnRetire() {
        assertTrue(registry.create(momentumSpec("u1")).ok());
        assertFalse(dsl.hasActiveUsage("fa", 1), "create 不登记 active");
        assertTrue(registry.publish("u1", 1).ok());
        assertTrue(dsl.hasActiveUsage("fa", 1), "publish 应登记 active fa");
        assertFalse(dsl.hasActiveUsage("fb", 1));

        // update p2 建 draft 不切换 active；publish v2 后 fa 清空、fb 登记。
        assertTrue(registry.update("u1", spec("u1", "momentum", "p2", Map.of(),
            Map.of("capital", 1))).ok());
        assertTrue(dsl.hasActiveUsage("fa", 1), "draft 不影响 published active");
        assertFalse(dsl.hasActiveUsage("fb", 1));
        assertTrue(registry.publish("u1", 2).ok());
        assertFalse(dsl.hasActiveUsage("fa", 1), "publish v2 后旧 ref active 必须清除");
        assertTrue(dsl.hasActiveUsage("fb", 1));
        var usage = dsl.usageReport("fb", 1);
        boolean hasStrategy = false;
        for (Object o : (List<?>) usage.get("active")) {
            if (o instanceof Map<?, ?> m && "strategy".equals(m.get("kind"))
                && "strategy:u1".equals(m.get("ref"))) hasStrategy = true;
        }
        assertTrue(hasStrategy, "active 应含 strategy:u1: " + usage.get("active"));

        assertTrue(registry.retire("u1", 2).ok());
        assertFalse(dsl.hasActiveUsage("fb", 1), "retire 当前 published 应清除 active");
        assertFalse(dsl.hasActiveUsage("fa", 1));

        // 另一 id 的 published 不影响本 id 的 active。
        assertTrue(registry.create(momentumSpec("u2")).ok());
        assertTrue(registry.publish("u2", 1).ok());
        assertTrue(dsl.hasActiveUsage("fa", 1));
        assertTrue(registry.retire("u2", 1).ok());
        assertFalse(dsl.hasActiveUsage("fa", 1));
    }

    @Test
    void publishUsageWriteFailureIsFailClosed() throws Exception {
        assertTrue(registry.create(momentumSpec("f1")).ok());
        Path usageDir = dir.resolve("factors/usage");
        Files.createDirectories(usageDir);
        var perms = Files.getPosixFilePermissions(usageDir);
        try {
            Files.setPosixFilePermissions(usageDir,
                PosixFilePermissions.fromString("r-x------"));
            boolean failed = false;
            try {
                failed = failed(registry.publish("f1", 1));
            } catch (RuntimeException e) {
                failed = true;
            }
            assertTrue(failed, "usage 写失败 publish 应 fail-closed");
            assertEquals(DslStatus.DRAFT, registry.get("f1", 1).status(),
                "失败 publish 必须回滚为 DRAFT");
            assertFalse(dsl.hasActiveUsage("fa", 1));
        } finally {
            Files.setPosixFilePermissions(usageDir, perms);
        }
        assertTrue(registry.publish("f1", 1).ok());
        assertEquals(DslStatus.PUBLISHED, registry.get("f1", 1).status());
        assertTrue(dsl.hasActiveUsage("fa", 1));
    }

    @Test
    void gcPreviewAndExecuteWithRetentionTombstonesAndAudit() throws Exception {
        System.setProperty("strategy.gc.draftDays", "0");
        System.setProperty("strategy.gc.retiredDays", "0");
        assertTrue(registry.create(momentumSpec("draft1")).ok());
        assertTrue(registry.create(momentumSpec("ret1")).ok());
        assertTrue(registry.publish("ret1", 1).ok());
        assertTrue(registry.retire("ret1", 1).ok());
        assertTrue(registry.create(momentumSpec("pub1")).ok());
        assertTrue(registry.publish("pub1", 1).ok());
        assertTrue(registry.create(momentumSpec("dep1")).ok());
        assertTrue(registry.publish("dep1", 1).ok());
        assertTrue(registry.update("dep1", spec("dep1", "value", "p1", Map.of("w", 3),
            Map.of("capital", 1))).ok());
        assertTrue(registry.publish("dep1", 2).ok());
        assertEquals(DslStatus.DEPRECATED, registry.get("dep1", 1).status());
        assertEquals(DslStatus.PUBLISHED, registry.get("dep1", 2).status());

        var preview = registry.gcPreview();
        assertTrue(preview.get("generatedAt") instanceof Number, "generatedAt 应为数字: " + preview);
        @SuppressWarnings("unchecked")
        var candidates = (List<Map<String, Object>>) preview.get("candidates");
        assertNotNull(candidates);
        @SuppressWarnings("unchecked")
        var counts = (Map<String, Object>) preview.get("counts");
        assertNotNull(counts);
        assertEquals(1, ((Number) counts.get("delete")).intValue(), "draft 过期计数: " + counts);
        assertEquals(1, ((Number) counts.get("purge")).intValue(), "retired 过期计数: " + counts);
        assertEquals(2, candidates.size(), "只应含过期 DRAFT 与 RETIRED: " + candidates);
        boolean sawDelete = false, sawPurge = false;
        for (var c : candidates) {
            for (String key : List.of("id", "version", "ref", "status", "action",
                "ageDays", "reason")) {
                assertTrue(c.containsKey(key), "candidate 缺字段 " + key + ": " + c);
            }
            assertTrue(c.get("ageDays") instanceof Number n && n.longValue() >= 0, "" + c);
            assertNotNull(c.get("reason"));
            String id = String.valueOf(c.get("id"));
            assertFalse(id.equals("pub1") || id.equals("dep1"),
                "PUBLISHED/DEPRECATED 不参与 GC: " + c);
            String action = String.valueOf(c.get("action"));
            if (id.equals("draft1")) {
                assertEquals("delete", action);
                sawDelete = true;
            } else if (id.equals("ret1")) {
                assertEquals("purge", action);
                sawPurge = true;
            } else {
                fail("意外 candidate: " + c);
            }
        }
        assertTrue(sawDelete && sawPurge);

        var dry = registry.gc(true, "tester");
        @SuppressWarnings("unchecked")
        var dryCandidates = (List<Map<String, Object>>) dry.get("candidates");
        if (dryCandidates != null) {
            assertEquals(candidates.size(), dryCandidates.size(),
                "dry-run 清单应与 preview 一致: " + dry);
        }
        assertTrue(Files.isRegularFile(strategyRoot.resolve("draft1/v1.json")),
            "dry-run 不得删除 draft 文件");
        assertTrue(Files.isRegularFile(strategyRoot.resolve("ret1/v1.json")),
            "dry-run 不得删除 retired 文件");

        registry.gc(false, "tester");
        assertFalse(Files.exists(strategyRoot.resolve("draft1/v1.json")),
            "GC 应删除过期 draft vN.json");
        assertFalse(Files.exists(strategyRoot.resolve("ret1/v1.json")),
            "GC purge 应删除过期 retired vN.json");
        assertTrue(Files.isRegularFile(strategyRoot.resolve("pub1/v1.json")),
            "PUBLISHED 不得被 GC");
        assertTrue(Files.isRegularFile(strategyRoot.resolve("dep1/v1.json")),
            "DEPRECATED 不得被 GC");
        assertTrue(Files.isRegularFile(strategyRoot.resolve("dep1/v2.json")));

        Path tombstones = findFile("tombstones.jsonl");
        assertNotNull(tombstones, "GC purge 应写 strategies/tombstones.jsonl");
        var tombLines = jsonLines(tombstones);
        assertTrue(tombLines.stream().anyMatch(m -> "ret1".equals(String.valueOf(m.get("id")))
                && ((Number) m.getOrDefault("version", -1)).intValue() == 1),
            "tombstone 应含 ret1 v1: " + tombLines);
        assertTrue(Files.readString(tombstones, StandardCharsets.UTF_8).contains("strategy:")
                || Files.readString(tombstones, StandardCharsets.UTF_8).contains("ret1"));

        Path audit = findFile("strategies.jsonl");
        assertNotNull(audit, "生命周期操作应写 audit/strategies.jsonl");
        var auditLines = jsonLines(audit);
        assertFalse(auditLines.isEmpty());
        boolean auditPublish = false, auditRetire = false, auditPurge = false, auditDelete = false;
        for (Map<String, Object> line : auditLines) {
            String action = String.valueOf(line.get("action")).toLowerCase();
            if (action.contains("publish")) auditPublish = true;
            if (action.contains("retire")) auditRetire = true;
            if (action.contains("purge")) auditPurge = true;
            if (action.contains("delete")) auditDelete = true;
            for (String key : List.of("action", "id", "version", "actor", "ts",
                "status", "oldStatus", "newStatus")) {
                assertTrue(line.containsKey(key), "audit 缺字段 " + key + ": " + line);
            }
            assertTrue(line.get("ts") instanceof Number, "audit ts 应为数字: " + line);
            String raw = JsonUtils.toJson(line);
            assertFalse(raw.contains("\"source\""), "audit 不得含 source 源码: " + raw);
        }
        assertTrue(auditPublish && auditRetire && auditPurge && auditDelete,
            "audit 应记录 publish/retire/delete/purge: " + auditLines);
    }

    @Test
    void gcRetentionPropsInvalidFallBackToDefaults() throws Exception {
        System.setProperty("strategy.gc.draftDays", "-1");
        System.setProperty("strategy.gc.retiredDays", "abc");
        var freshdraft = registry.create(momentumSpec("freshdraft"));
        assertTrue(freshdraft.ok(), "freshdraft create: " + freshdraft.code() + " " + freshdraft.message());
        assertTrue(registry.create(momentumSpec("freshret")).ok());
        assertTrue(registry.publish("freshret", 1).ok());
        assertTrue(registry.retire("freshret", 1).ok());
        var preview = registry.gcPreview(System.currentTimeMillis());
        @SuppressWarnings("unchecked")
        var candidates = (List<Map<String, Object>>) preview.get("candidates");
        assertNotNull(candidates);
        assertTrue(candidates.isEmpty(),
            "非法/负数保留期应回落默认 30/365，不 GC 全新 DRAFT/RETIRED: " + candidates);
        @SuppressWarnings("unchecked")
        var counts = (Map<String, Object>) preview.get("counts");
        assertEquals(0, ((Number) counts.get("delete")).intValue());
        assertEquals(0, ((Number) counts.get("purge")).intValue());
    }

    @Test
    void fromMapStatusAndShapeValidationStrict() {
        var base = new LinkedHashMap<String, Object>();
        base.put("id", "st1");
        base.put("name", "st1");
        base.put("baseStrategy", "momentum");
        // 缺失/空白 status 仍 legacy v1/PUBLISHED。
        var missing = StrategySpec.fromMap(base);
        assertNotNull(missing);
        assertEquals(1, missing.version());
        assertEquals(DslStatus.PUBLISHED, missing.status());
        var blankMap = new LinkedHashMap<String, Object>(base);
        blankMap.put("status", "   ");
        var blank = StrategySpec.fromMap(blankMap);
        assertNotNull(blank);
        assertEquals(DslStatus.PUBLISHED, blank.status());
        // 合法四态可解析。
        for (var st : List.of(DslStatus.DRAFT, DslStatus.PUBLISHED,
                DslStatus.DEPRECATED, DslStatus.RETIRED)) {
            var m = new LinkedHashMap<String, Object>(base);
            m.put("status", st.wire());
            var parsed = StrategySpec.fromMap(m);
            assertNotNull(parsed, "应解析 " + st);
            assertEquals(st, parsed.status());
        }
        // 非空非法值 / 非法生命周期 → null。
        for (String badStatus : List.of("bogus", "validated", "disabled", "deleted", "purged")) {
            var m = new LinkedHashMap<String, Object>(base);
            m.put("status", badStatus);
            assertNull(StrategySpec.fromMap(m), "fromMap 应拒绝 status=" + badStatus);
            var spec = new StrategySpec("st1", "st1", "d", "momentum", null, null,
                Map.of(), Map.of(), List.of(), 0L, 0L, 1, DslStatus.DRAFT);
            var withBad = DslStatus.parse(badStatus) != null ? spec.withStatus(DslStatus.parse(badStatus)) : null;
            if (withBad != null) {
                assertThrows(IllegalArgumentException.class,
                    () -> StrategySpec.validateShape(withBad),
                    "validateShape 应拒绝 status=" + badStatus);
            }
        }
        assertDoesNotThrow(() -> StrategySpec.validateShape(
            new StrategySpec("st1", "st1", "d", "momentum", null, null,
                Map.of(), Map.of(), List.of(), 0L, 0L, 1, DslStatus.DRAFT)));
    }

    @Test
    void corruptStorageFilesAreSkippedByGetVersionsAndList() throws Exception {
        assertTrue(registry.create(momentumSpec("good")).ok());
        Files.createDirectories(strategyRoot.resolve("badname"));
        Files.writeString(strategyRoot.resolve("badname/v1.json"),
            "{\"id\":\"badname\",\"baseStrategy\":\"momentum\",\"version\":1,\"status\":\"draft\"}",
            StandardCharsets.UTF_8);
        Files.createDirectories(strategyRoot.resolve("badtags"));
        Files.writeString(strategyRoot.resolve("badtags/v1.json"),
            "{\"id\":\"badtags\",\"name\":\"x\",\"baseStrategy\":\"momentum\","
                + "\"tags\":[\"ok\",1],\"version\":1,\"status\":\"draft\"}",
            StandardCharsets.UTF_8);
        Files.createDirectories(strategyRoot.resolve("badsp"));
        Files.writeString(strategyRoot.resolve("badsp/v1.json"),
            "{\"id\":\"badsp\",\"name\":\"x\",\"baseStrategy\":\"momentum\","
                + "\"strategyParams\":\"bad\",\"version\":1,\"status\":\"draft\"}",
            StandardCharsets.UTF_8);
        Files.createDirectories(strategyRoot.resolve("badspkey"));
        Files.writeString(strategyRoot.resolve("badspkey/v1.json"),
            "{\"id\":\"badspkey\",\"name\":\"x\",\"baseStrategy\":\"momentum\","
                + "\"strategyParams\":{\"foo\":1},\"version\":1,\"status\":\"draft\"}",
            StandardCharsets.UTF_8);
        Files.createDirectories(strategyRoot.resolve("mismatch"));
        Files.writeString(strategyRoot.resolve("mismatch/v2.json"),
            "{\"id\":\"mismatch\",\"name\":\"m\",\"baseStrategy\":\"momentum\","
                + "\"version\":1,\"status\":\"draft\"}",
            StandardCharsets.UTF_8);
        for (String id : List.of("badname", "badtags", "badsp", "badspkey", "mismatch")) {
            assertNull(registry.get(id), "get 应跳过损坏文件: " + id);
            assertTrue(registry.versions(id).isEmpty(), "versions 应跳过损坏文件: " + id);
        }
        // 已有合法 v1 的 id 下写 filename/version 不一致的 v2，读/列版本必须跳过。
        Files.writeString(strategyRoot.resolve("good/v2.json"),
            "{\"id\":\"good\",\"name\":\"good\",\"baseStrategy\":\"momentum\","
                + "\"version\":1,\"status\":\"draft\"}",
            StandardCharsets.UTF_8);
        assertEquals(List.of(1), registry.versions("good").stream()
            .map(StrategySpec::version).toList(), "filename v2 内容 version=1 必须跳过");
        var ids = registry.list().stream().map(StrategySpec::id).distinct().toList();
        assertEquals(List.of("good"), ids, "list 不得含损坏形状与 filename/version 不一致文件");
    }

    @Test
    void concurrentCreateHasSingleWinnerAndVersionWritesDoNotOverwrite() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 4; i++) {
                String id = "race" + i;
                var regA = registry;
                var regB = new StrategyRegistry(strategyRoot, plugins, profiles, dsl);
                var gate = new java.util.concurrent.CountDownLatch(1);
                var f1 = pool.submit(() -> {
                    gate.await();
                    return regA.create(momentumSpec(id));
                });
                var f2 = pool.submit(() -> {
                    gate.await();
                    return regB.create(momentumSpec(id));
                });
                gate.countDown();
                var r1 = f1.get();
                var r2 = f2.get();
                long okCount = java.util.stream.Stream.of(r1, r2).filter(r -> r != null && r.ok()).count();
                assertEquals(1, okCount, "并发 create 同 id 只能一个成功: "
                    + (r1 == null ? null : r1.code()) + "/" + (r2 == null ? null : r2.code()));
                var loser = r1.ok() ? r2 : r1;
                assertEquals("CONFLICT", loser.code(), "另一个应 CONFLICT");
                var spec = registry.get(id);
                assertNotNull(spec, "文件应有效: " + id);
                assertEquals(1, spec.version());
                assertEquals(1, registry.versions(id).size(), "不得多出版本: " + id);
            }

            // update 新建版本 与 createVersion 并发：不得覆盖已有版本文件。
            assertTrue(registry.create(momentumSpec("racev")).ok());
            assertTrue(registry.publish("racev", 1).ok());
            var regA = registry;
            var regB = new StrategyRegistry(strategyRoot, plugins, profiles, dsl);
            var gate = new java.util.concurrent.CountDownLatch(1);
            var fUpd = pool.submit(() -> {
                gate.await();
                return regA.update("racev", spec("racev", "value", "p1", Map.of("w", 3),
                    Map.of("capital", 100)));
            });
            var fCv = pool.submit(() -> {
                gate.await();
                return regB.createVersion("racev",
                    spec("racev", "momentum", "p1", Map.of("w", 3), Map.of("capital", 200)));
            });
            gate.countDown();
            var updRes = fUpd.get();
            var cvRes = fCv.get();
            assertTrue(updRes.ok() || cvRes.ok(), "并发版本写入至少一个成功");
            var versions = registry.versions("racev");
            assertEquals(java.util.stream.IntStream.rangeClosed(1, versions.size()).boxed().toList(),
                versions.stream().map(StrategySpec::version).toList(),
                "版本号应连续不重复: " + versions.stream().map(StrategySpec::version).toList());
            assertTrue(versions.size() >= 2 && versions.size() <= 3, "版本数: " + versions.size());
            assertEquals(DslStatus.PUBLISHED, registry.get("racev", 1).status());
            for (var v : versions) {
                Path f = strategyRoot.resolve("racev/v" + v.version() + ".json");
                assertTrue(Files.isRegularFile(f), "版本文件缺失: " + f);
                var parsed = JsonUtils.parseObject(Files.readString(f, StandardCharsets.UTF_8));
                assertEquals(v.version(), ((Number) parsed.toMap().get("version")).intValue(),
                    "文件名与内容 version 必须一致: " + f);
                assertEquals("racev", parsed.getString("id"));
            }
            if (updRes.ok() && cvRes.ok()) {
                assertNotEquals(updRes.spec().version(), cvRes.spec().version(),
                    "两个成功写不得声明同一版本");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void publishRejectsUpdatedProfileFingerprintAndAuditsAutoDeprecate() throws Exception {
        profiles.create(new CustomScoringProfile("p3", "p3", Map.of("custom:fa@1", 1.0)));
        assertTrue(registry.create(spec("fp3", "momentum", "p3", Map.of("w", 3),
            Map.of("capital", 1))).ok());
        profiles.update(new CustomScoringProfile("p3", "p3",
            Map.of("custom:fa@1", 1.0, "custom:fb@1", 0.5)));
        var pub = registry.publish("fp3", 1);
        assertFalse(pub.ok(), "profile 指纹变化后 publish 应失败");
        assertEquals("INVALID_ARGUMENT", pub.code());
        assertEquals(DslStatus.DRAFT, registry.get("fp3", 1).status(), "不得发布");
        assertFalse(dsl.hasActiveUsage("fa", 1), "失败 publish 不得登记 active");

        // publish v2 自动 deprecated v1 应写 audit。
        assertTrue(registry.create(momentumSpec("auditdep")).ok());
        assertTrue(registry.publish("auditdep", 1).ok());
        assertTrue(registry.update("auditdep", spec("auditdep", "value", "p1",
            Map.of("w", 3), Map.of("capital", 2))).ok());
        assertTrue(registry.publish("auditdep", 2).ok());
        assertEquals(DslStatus.DEPRECATED, registry.get("auditdep", 1).status());
        Path audit = findFile("strategies.jsonl");
        assertNotNull(audit);
        boolean deprecatedAudit = jsonLines(audit).stream().anyMatch(m ->
            "auditdep".equals(String.valueOf(m.get("id")))
                && ((Number) m.getOrDefault("version", -1)).intValue() == 1
                && ("deprecated".equalsIgnoreCase(String.valueOf(m.get("newStatus")))
                    || String.valueOf(m.get("action")).toLowerCase().contains("deprecat")));
        assertTrue(deprecatedAudit, "自动 deprecated 旧版本应写 audit: " + jsonLines(audit));
    }

    @Test
    void specDeepCopiesListsAndRejectsNullKeys() {
        var inner = new ArrayList<Object>();
        inner.add("v");
        var params = new LinkedHashMap<String, Object>();
        params.put("arr", inner);
        var sp = new LinkedHashMap<String, Object>();
        sp.put("tags", new ArrayList<>(List.of("a")));
        var s = new StrategySpec("deep2", "deep2", "d", "momentum", null, null,
            params, sp, List.of("t"), 0L, 0L);
        inner.add("changed");
        @SuppressWarnings("unchecked")
        var copied = (List<Object>) s.params().get("arr");
        assertEquals(List.of("v"), copied, "嵌套数组必须深拷贝");
        assertThrows(UnsupportedOperationException.class, () -> copied.add("x"));
        var nullKey = new LinkedHashMap<String, Object>();
        nullKey.put(null, 1);
        assertThrows(IllegalArgumentException.class, () -> new StrategySpec(
            "nk", "nk", "d", "momentum", null, null, nullKey, Map.of(), List.of(), 0L, 0L));
        assertThrows(IllegalArgumentException.class, () -> new StrategySpec(
            "nk2", "nk2", "d", "momentum", null, null, Map.of(), nullKey, List.of(), 0L, 0L));
    }

    @Test
    void concurrentPublishFromTwoRegistriesKeepsSinglePublished() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 6; i++) {
                String id = "pubrace" + i;
                var reg1 = registry;
                var reg2 = new StrategyRegistry(strategyRoot, plugins, profiles, dsl);
                var v1Spec = spec(id, "momentum", "p1", Map.of("w", 3), Map.of("capital", 1));
                var v2Spec = spec(id, "momentum", "p2", Map.of(), Map.of("capital", 2));
                assertTrue(reg1.create(v1Spec).ok());
                var cv = reg2.createVersion(id, v2Spec);
                assertTrue(cv.ok(), "createVersion: " + cv.code() + " " + cv.message());
                assertEquals(DslStatus.DRAFT, reg1.get(id, 1).status());
                assertEquals(DslStatus.DRAFT, reg1.get(id, 2).status());

                var gate = new java.util.concurrent.CountDownLatch(1);
                var f1 = pool.submit(() -> {
                    gate.await();
                    return reg1.publish(id, 1);
                });
                var f2 = pool.submit(() -> {
                    gate.await();
                    return reg2.publish(id, 2);
                });
                gate.countDown();
                StrategyRegistry.Result r1;
                StrategyRegistry.Result r2;
                try {
                    r1 = f1.get();
                    r2 = f2.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    fail("并发 publish 抛异常 (" + id + "): " + e.getCause(), e.getCause());
                    return;
                }
                assertNotNull(r1);
                assertNotNull(r2);

                // 最终恰好一个 PUBLISHED，另一个 DEPRECATED。
                var fresh = new StrategyRegistry(strategyRoot, plugins, profiles, dsl);
                var v1 = fresh.get(id, 1);
                var v2 = fresh.get(id, 2);
                assertNotNull(v1);
                assertNotNull(v2);
                int published = (v1.status() == DslStatus.PUBLISHED ? 1 : 0)
                    + (v2.status() == DslStatus.PUBLISHED ? 1 : 0);
                int deprecated = (v1.status() == DslStatus.DEPRECATED ? 1 : 0)
                    + (v2.status() == DslStatus.DEPRECATED ? 1 : 0);
                assertEquals(1, published, "必须恰好一个 PUBLISHED (" + id + "): v1="
                    + v1.status() + " v2=" + v2.status()
                    + " results=" + r1.code() + "/" + r2.code());
                assertEquals(1, deprecated, "另一个必须 DEPRECATED (" + id + "): v1="
                    + v1.status() + " v2=" + v2.status());

                // 文件有效：JSON 可解析、filename/version/id/status 一致、list/versions 正常。
                for (int v = 1; v <= 2; v++) {
                    Path f = strategyRoot.resolve(id + "/v" + v + ".json");
                    assertTrue(Files.isRegularFile(f), "版本文件缺失: " + f);
                    var json = JsonUtils.parseObject(Files.readString(f, StandardCharsets.UTF_8));
                    assertNotNull(json, "版本文件 JSON 损坏: " + f);
                    assertEquals(v, ((Number) json.toMap().get("version")).intValue());
                    assertEquals(id, json.getString("id"));
                    var st = fresh.get(id, v).status();
                    assertEquals(st.wire(), json.getString("status"),
                        "文件与 registry 状态应一致: " + f);
                }
                assertEquals(List.of(1, 2), fresh.versions(id).stream()
                    .map(StrategySpec::version).toList());
                assertTrue(fresh.list().stream().anyMatch(x -> x.id().equals(id)));

                // active usage 与最终 PUBLISHED 版本对应的 profile 一致，旧版不残留。
                boolean v1Pub = v1.status() == DslStatus.PUBLISHED;
                assertEquals(v1Pub, dsl.hasActiveUsage("fa", 1),
                    "fa active 应与最终 published 一致 (" + id + "): v1=" + v1.status()
                        + " v2=" + v2.status());
                assertEquals(!v1Pub, dsl.hasActiveUsage("fb", 1),
                    "fb active 应与最终 published 一致 (" + id + "): v1=" + v1.status()
                        + " v2=" + v2.status());
                assertTrue(reg1.retire(id, v1Pub ? 1 : 2).ok());
                assertFalse(dsl.hasActiveUsage("fa", 1));
                assertFalse(dsl.hasActiveUsage("fb", 1));
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
