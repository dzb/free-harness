package com.jujin.harness.factor.dsl;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.CustomScoringProfileStore;
import com.jujin.harness.testutil.TestFsSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E5c-3 DSL 生命周期契约：usage/recordUsage、profile active 登记、GC/purge、审计/tombstone/保留期。
 */
class FactorDslLifecycleContractTest {

    private static final List<String> GC_PROPS = List.of(
        "factor.gc.draftDays", "factor.gc.validatedDays", "factor.gc.deprecatedDays",
        "factor.gc.retiredDays", "factor.gc.deletedDays");

    @TempDir
    Path dir;

    private Map<String, String> previous;

    @BeforeEach
    void saveProps() {
        previous = new LinkedHashMap<>();
        for (String k : GC_PROPS) previous.put(k, System.getProperty(k));
    }

    @AfterEach
    void restoreProps() {
        for (var e : previous.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private static void zeroRetention() {
        for (String k : GC_PROPS) System.setProperty(k, "0");
    }

    private static String source(String id) {
        return "factor " + id + " { value: close; }";
    }

    private static DslArtifact create(FactorDslRegistry reg, String id) {
        var r = reg.createDraft(id, id, "", source(id), List.of(), "tester");
        assertTrue(r.ok(), r.code() + " " + r.message());
        return r.artifact();
    }

    private static DslArtifact createValidated(FactorDslRegistry reg, String id) {
        create(reg, id);
        var r = reg.markValidated(id, 1, "val-" + id);
        assertTrue(r.ok(), r.code() + " " + r.message());
        return r.artifact();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> jsonl(Path file) throws Exception {
        var out = new java.util.ArrayList<Map<String, Object>>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            out.add((Map<String, Object>) JsonUtils.parseObject(line).toMap());
        }
        return out;
    }

    @Test
    void usageReportAndProfileUsageHooks() throws Exception {
        var reg = new FactorDslRegistry(dir.resolve("reg-usage"));
        createValidated(reg, "fa");
        createValidated(reg, "fb");

        var empty = reg.usageReport("fa", 1);
        assertEquals("custom:fa@1", empty.get("ref"));
        assertTrue(((List<?>) empty.get("active")).isEmpty());
        assertTrue(((List<?>) empty.get("historical")).isEmpty());
        assertTrue(empty.containsKey("lastUsedAt"));
        assertFalse(reg.hasActiveUsage("fa", 1));

        reg.recordUsage("scoring-profile", "profile:p1", List.of("custom:fa@1"), true);
        var report = reg.usageReport("fa", 1);
        @SuppressWarnings("unchecked")
        var active = (List<Map<String, Object>>) report.get("active");
        assertTrue(active.stream().anyMatch(u -> "scoring-profile".equals(u.get("kind"))
            && "profile:p1".equals(u.get("ref"))), active.toString());
        assertNotNull(report.get("lastUsedAt"), "记录 usage 后 lastUsedAt 应更新");
        assertTrue(reg.hasActiveUsage("fa", 1));

        reg.recordUsage("backtest-run", "backtest:bt-1", List.of("custom:fa@1"), false);
        var report2 = reg.usageReport("fa", 1);
        @SuppressWarnings("unchecked")
        var historical = (List<Map<String, Object>>) report2.get("historical");
        assertTrue(historical.stream().anyMatch(u -> "backtest-run".equals(u.get("kind"))
            && "backtest:bt-1".equals(u.get("ref"))), historical.toString());
        assertTrue(reg.hasActiveUsage("fa", 1), "historical 不应覆盖 active 判定");

        // Profile store 新构造：create/update/delete 维护 active 引用。
        var profiles = new CustomScoringProfileStore(dir.resolve("profiles"), reg);
        profiles.create(new CustomScoringProfile("p1", "p1",
            Map.of("custom:fa@1", 0.5, "custom:fb@1", 0.5)));
        assertTrue(reg.hasActiveUsage("fa", 1));
        assertTrue(reg.hasActiveUsage("fb", 1));

        profiles.update(new CustomScoringProfile("p1", "p1", Map.of("custom:fb@1", 1.0)));
        var faAfterUpdate = reg.usageReport("fa", 1);
        @SuppressWarnings("unchecked")
        var faActive = (List<Map<String, Object>>) faAfterUpdate.get("active");
        assertFalse(faActive.stream().anyMatch(u -> "profile:p1".equals(u.get("ref"))),
            "update 移除的 ref 不应保留 active: " + faActive);
        assertFalse(reg.hasActiveUsage("fa", 1), "无其它 active 引用时 hasActiveUsage=false");
        assertTrue(reg.hasActiveUsage("fb", 1), "仍被 profile 使用的 ref 保持 active");

        assertTrue(profiles.delete("p1"));
        assertFalse(reg.hasActiveUsage("fb", 1), "delete profile 应清除 active");
    }

    @Test
    void auditAppendForAllLifecycleActionsAndNoSourceLeak() throws Exception {
        Path root = dir.resolve("reg-audit");
        var reg = new FactorDslRegistry(root);
        createValidated(reg, "ac");
        assertTrue(reg.publish("ac", 1).ok());
        var dep = reg.deprecate("ac", 1, "old version", null);
        assertTrue(dep.ok(), dep.code() + " " + dep.message());
        assertTrue(reg.disable("ac", 1).ok());
        assertTrue(reg.restore("ac", 1, "reval-1").ok());
        assertTrue(reg.deprecate("ac", 1, "old again", null).ok());
        assertTrue(reg.retire("ac", 1).ok());
        createValidated(reg, "dd");
        assertTrue(reg.delete("dd", 1).ok());

        var audit = reg.auditFile();
        assertNotNull(audit);
        assertTrue(Files.isRegularFile(audit), "audit 文件应存在: " + audit);
        var lines = Files.readAllLines(audit, StandardCharsets.UTF_8);
        var actions = new java.util.LinkedHashSet<String>();
        for (String line : lines) {
            if (line.isBlank()) continue;
            var o = JsonUtils.parseObject(line);
            assertNotNull(o, "审计行应为 JSON: " + line);
            var m = o.toMap();
            for (String key : List.of("action", "id", "version", "ref", "sourceHash",
                "sourceLength", "actor", "oldStatus", "newStatus", "reason", "ts")) {
                assertTrue(m.containsKey(key), "审计缺字段 " + key + ": " + line);
            }
            assertTrue(m.get("ts") instanceof Number, "ts 应为数字: " + line);
            assertTrue(m.get("sourceLength") instanceof Number sl && sl.longValue() > 0,
                "sourceLength 应为正数: " + line);
            String actor = String.valueOf(m.get("actor"));
            assertTrue(!actor.isBlank() && !"null".equals(actor), "actor 不得为空: " + line);
            actions.add(String.valueOf(m.get("action")));
            assertNotNull(m.get("sourceHash"));
            assertFalse(line.contains("value: close"), "审计不得包含源码全文: " + line);
            assertFalse(line.contains("\"source\""), "审计不得有 source 字段: " + line);
        }
        for (String expected : List.of("created", "validated", "published", "deprecated",
            "disabled", "restored", "retired", "deleted")) {
            assertTrue(actions.contains(expected), "缺少审计动作 " + expected + ": " + actions);
        }
        assertTrue(lines.stream().anyMatch(l -> l.contains("old version")),
            "deprecate reason 应入审计");
    }

    @Test
    void purgeDryRunIdenticalAndRespectsStatusActiveAndRetention() throws Exception {
        zeroRetention();
        Path root = dir.resolve("reg-purge");
        var reg = new FactorDslRegistry(root);
        createValidated(reg, "pr");
        assertTrue(reg.delete("pr", 1).ok());
        createValidated(reg, "rr");
        assertTrue(reg.publish("rr", 1).ok());
        assertTrue(reg.deprecate("rr", 1, "old", null).ok());
        assertTrue(reg.retire("rr", 1).ok());
        createValidated(reg, "act");
        assertTrue(reg.publish("act", 1).ok());
        assertTrue(reg.deprecate("act", 1, "old", null).ok());
        assertTrue(reg.retire("act", 1).ok());
        reg.recordUsage("scoring-profile", "profile:hold", List.of("custom:act@1"), true);
        createValidated(reg, "pub");
        assertTrue(reg.publish("pub", 1).ok());

        Path prFile = root.resolve("custom/pr/v1.json");
        Path rrFile = root.resolve("custom/rr/v1.json");
        assertTrue(Files.isRegularFile(prFile));
        assertTrue(Files.isRegularFile(rrFile));

        var preview = reg.purge(true, "tester");
        assertNotNull(preview);
        assertTrue(Files.isRegularFile(prFile), "dryRun 不得删除文件");
        assertTrue(Files.isRegularFile(rrFile), "dryRun 不得删除文件");
        assertEquals(DslStatus.DELETED, reg.get("pr", 1).status());
        assertEquals(DslStatus.RETIRED, reg.get("rr", 1).status());
        assertEquals(DslStatus.RETIRED, reg.get("act", 1).status());
        assertFalse(Files.exists(root.resolve("tombstones.jsonl")),
            "dryRun 不应写 tombstone");

        var executed = reg.purge(false, "tester");
        assertNotNull(executed);
        assertEquals(DslStatus.PURGED, reg.get("pr", 1).status(), "deleted 应 purge");
        assertEquals(DslStatus.PURGED, reg.get("rr", 1).status(), "retired 应 purge");
        assertEquals(DslStatus.RETIRED, reg.get("act", 1).status(),
            "有 active 引用不得 purge");
        assertEquals(DslStatus.PUBLISHED, reg.get("pub", 1).status(),
            "published 不得 purge");
        assertFalse(Files.exists(prFile), "purge 应删除 vN.json");
        assertFalse(Files.exists(rrFile), "purge 应删除 vN.json");
        assertTrue(Files.exists(root.resolve("custom/act/v1.json")));

        Path tombstones = root.resolve("tombstones.jsonl");
        assertTrue(Files.isRegularFile(tombstones), "purge 应写 tombstones.jsonl");
        var tombLines = Files.readAllLines(tombstones, StandardCharsets.UTF_8);
        assertTrue(tombLines.stream().anyMatch(l -> l.contains("\"id\":\"pr\"")
            && l.contains("\"status\":\"purged\"")), tombLines.toString());
        assertTrue(tombLines.stream().anyMatch(l -> l.contains("\"id\":\"rr\"")
            && l.contains("\"status\":\"purged\"")), tombLines.toString());
        assertFalse(tombLines.stream().anyMatch(l -> l.contains("\"id\":\"act\"")),
            tombLines.toString());

        // purge 审计
        var auditLines = Files.readAllLines(reg.auditFile(), StandardCharsets.UTF_8);
        assertTrue(auditLines.stream().anyMatch(l -> {
            var o = JsonUtils.parseObject(l);
            return o != null && "purged".equals(o.getString("action"));
        }), "purge 应写审计: " + auditLines);
    }

    @Test
    void gcPreviewAndTransitionsByRetentionWithActiveProtection() throws Exception {
        zeroRetention();
        Path root = dir.resolve("reg-gc");
        var reg = new FactorDslRegistry(root);
        create(reg, "dr");
        createValidated(reg, "va");
        createValidated(reg, "dep");
        assertTrue(reg.publish("dep", 1).ok());
        assertTrue(reg.deprecate("dep", 1, "old", null).ok());
        createValidated(reg, "ret");
        assertTrue(reg.publish("ret", 1).ok());
        assertTrue(reg.deprecate("ret", 1, "old", null).ok());
        assertTrue(reg.retire("ret", 1).ok());
        createValidated(reg, "del");
        assertTrue(reg.delete("del", 1).ok());
        createValidated(reg, "pub");
        assertTrue(reg.publish("pub", 1).ok());
        createValidated(reg, "depact");
        assertTrue(reg.publish("depact", 1).ok());
        assertTrue(reg.deprecate("depact", 1, "old", null).ok());
        reg.recordUsage("scoring-profile", "profile:hold", List.of("custom:depact@1"), true);

        long now = System.currentTimeMillis();
        assertNotNull(reg.gcPreview());
        assertNotNull(reg.gcPreview(now));

        var dry = reg.gc(true, "tester");
        assertNotNull(dry);
        assertEquals(DslStatus.DRAFT, reg.get("dr", 1).status(), "dryRun 不得变更状态");
        assertEquals(DslStatus.VALIDATED, reg.get("va", 1).status());
        assertEquals(DslStatus.DEPRECATED, reg.get("dep", 1).status());
        assertEquals(DslStatus.RETIRED, reg.get("ret", 1).status());
        assertEquals(DslStatus.DELETED, reg.get("del", 1).status());
        assertEquals(DslStatus.PUBLISHED, reg.get("pub", 1).status());
        assertEquals(DslStatus.DEPRECATED, reg.get("depact", 1).status());

        var applied = reg.gc(false, "tester");
        assertNotNull(applied);
        assertEquals(DslStatus.DELETED, reg.get("dr", 1).status(), "draft 过期 → deleted");
        assertEquals(DslStatus.DELETED, reg.get("va", 1).status(), "validated 过期 → deleted");
        assertEquals(DslStatus.RETIRED, reg.get("dep", 1).status(),
            "deprecated 无 active 过期 → retired");
        assertEquals(DslStatus.PURGED, reg.get("ret", 1).status(),
            "retired 无 active 过期 → purged");
        assertEquals(DslStatus.PURGED, reg.get("del", 1).status(),
            "deleted 无 active 过期 → purged");
        assertEquals(DslStatus.PUBLISHED, reg.get("pub", 1).status(),
            "published 不参与 GC");
        assertEquals(DslStatus.DEPRECATED, reg.get("depact", 1).status(),
            "deprecated 有 active 不得 retired/purged");
        assertFalse(Files.exists(root.resolve("custom/ret/v1.json")),
            "GC purge 应删除 retired 文件");
        assertFalse(Files.exists(root.resolve("custom/del/v1.json")),
            "GC purge 应删除 deleted 文件");
        assertTrue(Files.exists(root.resolve("custom/depact/v1.json")));
        assertTrue(Files.isRegularFile(root.resolve("tombstones.jsonl")));
    }

    @Test
    void purgeClearsSourceAndResolveButDryRunKeepsEverything() throws Exception {
        zeroRetention();
        Path root = dir.resolve("reg-purge-source");
        var reg = new FactorDslRegistry(root);
        createValidated(reg, "sp");
        assertTrue(reg.publish("sp", 1).ok());
        assertTrue(reg.deprecate("sp", 1, "old", null).ok());
        assertTrue(reg.retire("sp", 1).ok());
        Path artifactFile = root.resolve("custom/sp/v1.json");
        assertTrue(Files.isRegularFile(artifactFile));

        var dry = reg.purge(true, "tester");
        assertNotNull(dry);
        var before = reg.get("sp", 1);
        assertNotNull(before);
        assertTrue(before.source() != null && before.source().contains("value: close"),
            "dryRun 必须保留源码");
        assertTrue(Files.isRegularFile(artifactFile));
        assertNotNull(reg.resolve("custom:sp@1"), "dryRun 仍可 resolve");

        reg.purge(false, "tester");
        var purged = reg.get("sp", 1);
        assertNotNull(purged, "registry 应保留 PURGED tombstone 元数据");
        assertEquals(DslStatus.PURGED, purged.status());
        assertTrue(purged.source() == null || purged.source().isBlank(),
            "purge 后 source 必须为空: " + purged.source());
        assertFalse(purged.toMap().containsKey("source"),
            "purge 后 toMap 不得含 source: " + purged.toMap().keySet());
        assertNull(reg.resolve("custom:sp@1"), "purge 后 resolve 应返回 null");
        assertFalse(Files.exists(artifactFile));
        String registryJson = Files.readString(root.resolve("registry.json"), StandardCharsets.UTF_8);
        assertFalse(registryJson.contains("factor sp"), "registry.json 不得含源码文本");
        assertFalse(registryJson.contains("value: close"), "registry.json 不得含源码文本");
        var auditLines = Files.readAllLines(reg.auditFile(), StandardCharsets.UTF_8);
        var purgedAudit = auditLines.stream()
            .map(l -> JsonUtils.parseObject(l))
            .filter(o -> o != null && "purged".equals(o.getString("action")))
            .findFirst().orElse(null);
        assertNotNull(purgedAudit, "应有 purged 审计");
        assertEquals("tester", purgedAudit.getString("actor"));
        assertNotNull(purgedAudit.get("sourceLength"));
        assertFalse(JsonUtils.toJson(purgedAudit).contains("value: close"));
    }

    @Test
    void purgeDeletionFailureKeepsStatusAndRecoversAfterPermissionsFixed() throws Exception {
        zeroRetention();
        Path root = dir.resolve("reg-purge-fail");
        var reg = new FactorDslRegistry(root);
        createValidated(reg, "pf");
        assertTrue(reg.publish("pf", 1).ok());
        assertTrue(reg.deprecate("pf", 1, "old", null).ok());
        assertTrue(reg.retire("pf", 1).ok());
        Path dirPf = root.resolve("custom/pf");
        Path filePf = dirPf.resolve("v1.json");
        Path tombs = root.resolve("tombstones.jsonl");
        boolean posix = TestFsSupport.posixSupported();
        Set<PosixFilePermission> perms = posix ? Files.getPosixFilePermissions(dirPf) : null;
        try {
            if (posix) {
                Files.setPosixFilePermissions(dirPf,
                    java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
            } else {
                // Windows: 只读属性使 Files.deleteIfExists 抛 AccessDeniedException
                Files.setAttribute(filePf, "dos:readonly", true);
            }
            try {
                reg.purge(false, "tester");
            } catch (RuntimeException ignored) {
                // 失败路径可抛异常或返回失败统计；核心是不得误标 PURGED/删 tombstone。
            }
            assertEquals(DslStatus.RETIRED, reg.get("pf", 1).status(),
                "删除失败时不得标为 PURGED");
            assertTrue(Files.isRegularFile(filePf), "vN.json 必须仍在");
            if (Files.exists(tombs)) {
                String t = Files.readString(tombs, StandardCharsets.UTF_8);
                assertFalse(t.contains("\"id\":\"pf\""),
                    "删除失败不得写该版本 tombstone: " + t);
            }
        } finally {
            if (posix) Files.setPosixFilePermissions(dirPf, perms);
            else Files.setAttribute(filePf, "dos:readonly", false);
        }
        reg.purge(false, "tester");
        assertEquals(DslStatus.PURGED, reg.get("pf", 1).status(),
            "恢复权限后应可正常 purge");
        assertFalse(Files.exists(filePf));
        String t = Files.readString(tombs, StandardCharsets.UTF_8);
        assertTrue(t.contains("\"id\":\"pf\""), "正常 purge 后应写 tombstone");
    }

    @Test
    void activeRegisteredAfterPreviewBlocksGcAndRetireDeleteUseInUse() {
        zeroRetention();
        Path root = dir.resolve("reg-race");
        var reg = new FactorDslRegistry(root);
        createValidated(reg, "ar");
        assertTrue(reg.publish("ar", 1).ok());
        assertTrue(reg.deprecate("ar", 1, "old", null).ok());
        assertTrue(reg.retire("ar", 1).ok());
        var preview = reg.gcPreview();
        assertNotNull(preview);
        // preview 之后才登记 active：gc 必须重新校验，不得删除。
        reg.recordUsage("scoring-profile", "profile:late", List.of("custom:ar@1"), true);
        reg.gc(false, "tester");
        assertEquals(DslStatus.RETIRED, reg.get("ar", 1).status(),
            "preview 后登记的 active 必须阻止 gc purge");
        assertTrue(Files.isRegularFile(root.resolve("custom/ar/v1.json")));
        assertTrue(reg.hasActiveUsage("ar", 1));

        // active 已登记时 retire/delete 返回 IN_USE。
        createValidated(reg, "ai");
        assertTrue(reg.publish("ai", 1).ok());
        assertTrue(reg.deprecate("ai", 1, "old", null).ok());
        reg.recordUsage("scoring-profile", "profile:hold", List.of("custom:ai@1"), true);
        var retire = reg.retire("ai", 1);
        assertFalse(retire.ok());
        assertEquals("IN_USE", retire.code());
        assertEquals(DslStatus.DEPRECATED, reg.get("ai", 1).status());

        create(reg, "ad");
        reg.recordUsage("scoring-profile", "profile:hold2", List.of("custom:ad@1"), true);
        var del = reg.delete("ad", 1);
        assertFalse(del.ok());
        assertEquals("IN_USE", del.code());
        assertEquals(DslStatus.DRAFT, reg.get("ad", 1).status());
    }

    @Test
    void usageWriteFailureIsFailClosedAndProfileOpsRollBack() throws Exception {
        Path root = dir.resolve("reg-usage-fail");
        var reg = new FactorDslRegistry(root);
        createValidated(reg, "uf");
        reg.recordUsage("scoring-profile", "profile:init", List.of("custom:uf@1"), true);
        Path usageDir = root.resolve("usage");
        Path usageFile = usageDir.resolve("uf.json");

        Path profilesRoot = dir.resolve("profiles-fail");
        var profiles = new CustomScoringProfileStore(profilesRoot, reg);
        var pold = new CustomScoringProfile("pold", "pold", Map.of("custom:uf@1", 1.0));
        profiles.create(pold);
        Path oldFile = profilesRoot.resolve("pold.json");
        String oldContent = Files.readString(oldFile, StandardCharsets.UTF_8);
        String usageBefore = Files.readString(usageFile, StandardCharsets.UTF_8);

        // 跨平台写失败注入：阻塞 AtomicWrite 的 tmp 路径（POSIX/Windows 通用）
        Path blocker = TestFsSupport.blockAtomicWriteTmp(usageFile);
        try {
            assertThrows(RuntimeException.class, () ->
                reg.recordUsage("scoring-profile", "profile:new", List.of("custom:uf@1"), true),
                "usage 写失败必须抛出异常而非静默成功");
            assertEquals(usageBefore, Files.readString(usageFile, StandardCharsets.UTF_8),
                "usage 写失败不得破坏旧文件");

            assertThrows(Exception.class, () -> profiles.create(
                new CustomScoringProfile("pnew", "pnew", Map.of("custom:uf@1", 1.0))),
                "profile create 在 usage 写失败时必须失败");
            assertFalse(Files.exists(profilesRoot.resolve("pnew.json")),
                "失败 create 不得留下 profile 文件");
            assertNull(profiles.get("pnew"));

            assertThrows(Exception.class, () -> profiles.update(
                new CustomScoringProfile("pold", "pold", Map.of("custom:uf@1", 2.0))),
                "profile update 在 usage 写失败时必须失败");
            assertEquals(oldContent, Files.readString(oldFile, StandardCharsets.UTF_8),
                "update 失败不得覆盖旧文件");
            assertEquals(1.0, profiles.get("pold").weights().get("custom:uf@1"));

            boolean deleted;
            try {
                deleted = profiles.delete("pold");
            } catch (RuntimeException e) {
                deleted = false;
            }
            assertFalse(deleted, "usage 写失败时 delete 应失败");
            assertTrue(Files.isRegularFile(oldFile), "delete 失败不得删除旧文件");
            assertNotNull(profiles.get("pold"));
        } finally {
            TestFsSupport.unblockAtomicWriteTmp(blocker);
        }

        // 恢复后正常。
        profiles.create(new CustomScoringProfile("pnew", "pnew", Map.of("custom:uf@1", 1.0)));
        assertNotNull(profiles.get("pnew"));
        profiles.update(new CustomScoringProfile("pold", "pold", Map.of("custom:uf@1", 2.0)));
        assertEquals(2.0, profiles.get("pold").weights().get("custom:uf@1"));
        assertTrue(profiles.delete("pold"));
        assertNull(profiles.get("pold"));
    }
}
