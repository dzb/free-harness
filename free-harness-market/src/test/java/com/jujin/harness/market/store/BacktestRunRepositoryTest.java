package com.jujin.harness.market.store;

import com.jujin.harness.testkit.TestDbs;
import com.jujin.harness.market.store.BacktestRunRepository;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** BacktestRunRepository 真实 SQLite 集成测试 — upsert 幂等、跨重启凭据、按策略过滤。 */
class BacktestRunRepositoryTest {

    private static Database db;
    private static BacktestRunRepository store;

    @BeforeAll
    static void setUp(@TempDir Path dir) {
        db = TestDbs.tempSqlite(dir);
        store = new BacktestRunRepository(db);
    }

    @AfterAll
    static void tearDown() { db.close(); }

    @Test
    void upsertIsIdempotentPerJobId() {
        store.upsert("bt-1", "value", "2025-01-01", "2025-06-30", 1_000_000,
            "queued", "2026-11-06T00:00:00Z", null, null, null, null);
        store.upsert("bt-1", "value", "2025-01-01", "2025-06-30", 1_000_000,
            "running", "2026-11-06T00:00:00Z", null, null, null, null);
        store.upsert("bt-1", "value", "2025-01-01", "2025-06-30", 1_000_000,
            "completed", "2026-11-06T00:00:00Z", "2026-11-06T00:05:00Z",
            new BacktestRunRepository.Metrics(0.1523, -0.0871, 1.42, 0.61, 23),
            "/x/outputs/backtest/result_1.json", "abc123", null);

        var row = store.findById("bt-1").orElseThrow();
        assertEquals("completed", row.get("status"));
        assertEquals("0.1523", row.get("total_return"));
        assertEquals("-0.0871", row.get("max_drawdown"));
        assertEquals(23, row.get("trades"));
        assertEquals("/x/outputs/backtest/result_1.json", row.get("result_file"));
        assertEquals("abc123", row.get("content_hash"), "结果文件与内容摘要必须同记录绑定");
        assertEquals(1, store.listRecent(50).stream()
            .filter(r -> r.get("id").equals("bt-1")).count(), "同 id 多次 upsert 只有一行");
    }

    @Test
    void survivesReopenAcrossRestart() {
        store.upsert("bt-2", "momentum", "2025-01-01", "2025-12-31", 500_000,
            "completed", "2026-11-05T00:00:00Z", "2026-11-05T00:09:00Z",
            new BacktestRunRepository.Metrics(0.32, -0.15, 0.9, 0.55, 40), "/x/r2.json", null);

        // 模拟重启：同一文件新建 store 实例（内存态全新）
        var reopened = new BacktestRunRepository(db);
        var row = reopened.findById("bt-2").orElseThrow();
        assertEquals("completed", row.get("status"));
        assertEquals("momentum", row.get("strategy_id"));
    }

    @Test
    void listRecentOrdersNewestFirst() {
        store.upsert("bt-old", "value", "2024-01-01", "2024-12-31", 100_000,
            "completed", "2026-11-01T00:00:00Z", "2026-11-01T01:00:00Z",
            new BacktestRunRepository.Metrics(0.1, -0.1, 1.0, 0.5, 5), null, null);
        store.upsert("bt-new", "garp", "2025-01-01", "2025-12-31", 100_000,
            "failed", "2026-11-06T12:00:00Z", "2026-11-06T12:01:00Z",
            null, null, "boom");

        List<Map<String, Object>> list = store.listRecent(10);
        var ids = list.stream().map(r -> (String) r.get("id")).toList();
        assertTrue(ids.indexOf("bt-new") < ids.indexOf("bt-old"), "新→旧: " + ids);
        assertEquals("boom", list.stream().filter(r -> r.get("id").equals("bt-new"))
            .findFirst().orElseThrow().get("error"));
    }

    @Test
    void listByStrategyFilters() {
        store.upsert("bt-f1", "filter-test", "2025-01-01", "2025-06-30", 100_000,
            "completed", "2026-11-05T00:00:00Z", "2026-11-05T01:00:00Z",
            new BacktestRunRepository.Metrics(0.1, -0.1, 1.0, 0.5, 5), null, null);
        store.upsert("bt-f2", "filter-test", "2025-07-01", "2025-12-31", 100_000,
            "completed", "2026-11-06T00:00:00Z", "2026-11-06T02:00:00Z",
            new BacktestRunRepository.Metrics(0.2, -0.2, 1.1, 0.6, 8), null, null);

        var ids = store.listByStrategy("filter-test", 5).stream()
            .map(r -> (String) r.get("id")).toList();
        assertEquals(List.of("bt-f2", "bt-f1"), ids, "按策略过滤 + 新→旧");
        assertTrue(store.listByStrategy("no-such-strategy", 5).isEmpty(), "未知策略过滤为空");
    }

    @Test
    void missingIdIsEmpty() {
        assertTrue(store.findById("bt-nope").isEmpty());
    }
}
