package com.jujin.harness.infra.memory;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.harness.testkit.TestDbs;

/**
 * M1 验收（memory-design §6）：账户写入隔离 / 混合排序序 / hits 强化 / builder 格式与预算。
 * 沙箱 = harness.home + harness.data.dir（shard 真源 memoryDir 在 DATA_DIR 下）。
 */
class MemoryStoreM1Test {

    private static String oldHome;
    private static String oldDataDir;
    private static MemoryStore store;
    private static com.jujin.freeway.db.Database db;

    @BeforeAll
    static void setUp(@TempDir Path dir) {
        oldHome = System.getProperty("harness.home");
        oldDataDir = System.getProperty("harness.data.dir");
        System.setProperty("harness.home", dir.toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        db = TestDbs.tempSqlite(dir);
        store = new MemoryStore(db);
    }

    @AfterAll
    static void tearDown() {
        // Windows 上必须显式关连接：@TempDir 删除时 SQLite 句柄未释放会 EBUSY
        if (db != null) db.close();
        if (oldHome != null) System.setProperty("harness.home", oldHome);
        else System.clearProperty("harness.home");
        if (oldDataDir != null) System.setProperty("harness.data.dir", oldDataDir);
        else System.clearProperty("harness.data.dir");
    }

    // ── 身份域：按类型强制落桶 ────────────────────────────────

    @Test
    void accountScopedTypeGoesToAccountBucket() {
        // account=null 时 user/feedback 落 default；stock/pattern 强制 harness
        store.write(null, "user", "pref_test", "偏好测试", "喜欢先看资金面", 6, null);
        store.write("alice", "feedback", "fb_alice", "纠错", "别用技术指标否定基本面结论", 6, null);
        store.write("alice", "stock", "stock_600519", "茅台认知", "白酒龙头", 6, null);

        assertEquals("default", store.read("pref_test").principal(),
            "user 类型 account=null → default 桶");
        assertEquals("alice", store.read("fb_alice").principal());
        assertEquals("harness", store.read("stock_600519").principal(),
            "stock 类型无视 account，强制 harness");
    }

    @Test
    void accountIsolationInRankedSearch() {
        // alice 的偏好 bob 搜不到；harness 的经验大家都能搜到
        store.write("alice", "user", "pref_alice", "alice 偏好", "alice 偏好动量策略", 6, null);
        store.write("harness", "pattern", "pattern_global_test", "全局教训",
            "放量假突破要验证资金面 pattern_global", 6, null);

        var aliceView = store.searchRanked("pattern_global 偏好", "alice", 10);
        assertTrue(aliceView.stream().anyMatch(s -> s.rec().key().equals("pref_alice")),
            "alice 能召回自己的偏好");
        assertTrue(aliceView.stream().anyMatch(s -> s.rec().key().equals("pattern_global_test")),
            "harness 经验对所有账户可见");

        var bobView = store.searchRanked("偏好 动量", "bob", 10);
        assertFalse(bobView.stream().anyMatch(s -> s.rec().key().equals("pref_alice")),
            "bob 搜不到 alice 的账户记忆");
    }

    // ── 读路径：四因子排序 ────────────────────────────────────

    @Test
    void rankingPrefersImportantAndRecent() throws Exception {
        // 同文本命中：高重要+新 vs 低重要+旧（走 stock 类型统一半衰期）
        store.write("harness", "stock", "rank_new_imp9", "排名新条目",
            "排名测试共同的文本 signature_rank", 9, null);
        store.write("harness", "stock", "rank_old_imp3", "排名旧条目",
            "排名测试共同的文本 signature_rank", 3, null);
        // 把旧条目 updatedAt 拨回 20 天（stock 半衰期 30d → recency ≈ 0.63）
        store.backdateForTest("rank_old_imp3", 20);

        var ranked = store.searchRanked("signature_rank", "default", 10);
        int idxNew = -1, idxOld = -1;
        for (int i = 0; i < ranked.size(); i++) {
            if (ranked.get(i).rec().key().equals("rank_new_imp9")) idxNew = i;
            if (ranked.get(i).rec().key().equals("rank_old_imp3")) idxOld = i;
        }
        assertTrue(idxNew >= 0 && idxOld >= 0);
        assertTrue(idxNew < idxOld, "高重要+新 应排在 低重要+旧 前（同文本命中）");
    }

    @Test
    void hitsReinforceOnRead() {
        store.write("harness", "pattern", "hit_counter_test", "强化计数", "强化测试条目", 5, null);
        // read 返回强化前快照：三次 read → 返回 0/1/2，库里 hits 递增到 3
        assertEquals(0, store.read("hit_counter_test").hits());
        assertEquals(1, store.read("hit_counter_test").hits());
        assertEquals(2, store.read("hit_counter_test").hits());
        // exists 不强化（内部逻辑探存在性不污染 spaced-repetition 信号，审计 P2-9）
        assertTrue(store.exists("hit_counter_test"));
        assertEquals(3, store.read("hit_counter_test").hits(), "exists 不强化——上次 read 后库内 hits=3");
    }

    @Test
    void ttlHonorsImportanceSevenPermanent() {
        // memory_write 工具契约"importance ≥7 永久"（审计 P1：假契约修复）
        store.write("harness", "stock", "ttl_imp8", "永久个股认知", "重要度 8 → 永久", 8, null);
        store.write("harness", "stock", "ttl_imp5", "常规个股认知", "重要度 5 → 30d TTL", 5, null);
        assertNull(store.read("ttl_imp8").expiresAt(), "importance 8 → 永久");
        assertNotNull(store.read("ttl_imp5").expiresAt(), "importance 5 → 30d");
    }

    // ── 注入收口：MemoryContextBuilder ───────────────────────

    @Test
    void builderThreeSectionsWithBudget() {
        store.write("default", "user", "ctx_pref", "用户偏好", "偏好先看资金面再技术面", 6, null);
        store.write("harness", "stock", "ctx_stock", "个股认知", "600519 白酒龙头", 6, null);
        store.write("harness", "pattern", "ctx_pattern", "教训", "放量假突破要验证 pattern_ctx", 6, null);

        String ctx = MemoryContextBuilder.build(store, "default", "pattern_ctx 600519 偏好", 2000);
        assertTrue(ctx.contains("已知用户偏好与纠错"));
        assertTrue(ctx.contains("偏好先看资金面"));
        assertTrue(ctx.contains("相关个股认知"));
        assertTrue(ctx.contains("600519"));
        assertTrue(ctx.contains("相关教训与模式"));
        assertTrue(ctx.contains("pattern_ctx"));
    }

    @Test
    void builderBudgetTruncation() {
        for (int i = 0; i < 8; i++) {
            store.write("default", "user", "budget_pref_" + i, "预算条目" + i,
                "预算测试内容" + "很长的句子".repeat(40) + i, 6, null);
        }
        String ctx = MemoryContextBuilder.build(store, "default", null, 600);
        assertFalse(ctx.isBlank());
        assertTrue(ctx.length() <= 900, "预算截断（600 + 标题余量）: " + ctx.length());
    }

    @Test
    void statsAggregatesAndRanksHits() {
        store.write("harness", "pattern", "stat_p1", "统计", "统计测试", 6, null);
        store.read("stat_p1");
        store.read("stat_p1");
        store.write("default", "user", "stat_u1", "统计", "统计测试 user", 6, null);

        var st = store.stats();
        assertTrue((Integer) st.get("total") >= 3);
        var byType = (java.util.Map<?, ?>) st.get("byType");
        assertTrue((Integer) byType.get("pattern") >= 1);
        assertTrue((Integer) byType.get("user") >= 1);
        var byPrincipal = (java.util.Map<?, ?>) st.get("byPrincipal");
        assertTrue((Integer) byPrincipal.get("harness") >= 1);
        assertTrue((Integer) byPrincipal.get("default") >= 1);
        assertTrue(store.read("stat_p1").hits() >= 2, "两次 read 各强化一次");
        var top = (java.util.List<?>) st.get("topHits");
        assertFalse(top.isEmpty());
        // 榜单按 hits 降序（跨测试共享 db，其他 key 可能更高——只验证降序与字段完整）
        int prev = Integer.MAX_VALUE;
        for (var e : top) {
            int h = ((Number) ((java.util.Map<?, ?>) e).get("hits")).intValue();
            assertTrue(h <= prev, "hits 榜应降序");
            prev = h;
        }
    }

    @Test
    void builderEmptyWhenNoAccountMemoryStillShowsHarness() {
        // 无账户记忆：注入只含 harness 段（harness 经验对全部账户可见，§2.1 并集语义）
        String ctx = MemoryContextBuilder.build(store, "nobody", "signature_rank 排名测试", 2000);
        assertFalse(ctx.contains("用户偏好"), "nobody 无偏好记忆");
    }

    @Test
    void deleteRemovesShardFileNotOrphan() {
        var key = "stock_del_test_600519";
        store.write("stock", key, "删除测试", "内容正文", 5, "value");
        // shard 应存在
        try (var s = java.nio.file.Files.list(java.nio.file.Path.of(
                System.getProperty("harness.data.dir"), "memory"))) {
            assertTrue(s.anyMatch(p -> p.getFileName().toString().endsWith(".md")),
                "写入后 shard 应存在");
        } catch (Exception e) { fail(e); }

        store.delete(key);

        // 该 key 的 shard 必须被删（旧实现 resolve("*_"+hash) 是字面星号 → 永不匹配 → 孤儿）
        try (var s = java.nio.file.Files.list(java.nio.file.Path.of(
                System.getProperty("harness.data.dir"), "memory"))) {
            assertTrue(s.noneMatch(p -> p.getFileName().toString().contains("del_test")),
                "删除后 shard 必须同步删除，不得留孤儿");
        } catch (Exception e) { fail(e); }
        assertNull(store.read(key), "行与 FTS 均应删除");
        assertFalse(store.exists(key));
    }
}
