package com.jujin.harness.market.store;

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

/** CalibrationProposalStore 真实 SQLite 集成测试 — 状态机（proposed→approved/rejected 一次定型）。 */
class CalibrationProposalStoreTest {

    private static Database db;
    private static CalibrationProposalStore store;

    @BeforeAll
    static void setUp(@TempDir Path dir) {
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("test.db") + "?busy_timeout=10000", "sa", ""));
        store = new CalibrationProposalStore(db);
    }

    @AfterAll
    static void tearDown() { db.close(); }

    @Test
    void proposeAndFindById() {
        String id = store.propose("value", "value.entryValueMin", "45", "50",
            "收紧入场门提高胜率", "cal-abc",
            Map.of("totalReturn", 0.12, "sharpe", 1.1),
            Map.of("totalReturn", 0.18, "sharpe", 1.4));
        var p = store.findById(id).orElseThrow();
        assertEquals("value", p.get("strategy_id"));
        assertEquals("value.entryValueMin", p.get("knob"));
        assertEquals("45", p.get("current_value"));
        assertEquals("50", p.get("proposed_value"));
        assertEquals("cal-abc", p.get("matrix_id"));
        assertEquals("proposed", p.get("status"));
        assertNotNull(p.get("candidate_metrics"));
        assertTrue(p.get("candidate_metrics").toString().contains("0.18"));
    }

    @Test
    void listByStatusAndRecent() {
        String id = store.propose("value", "value.entryFundMin", "40", "45", "h2", null, null, null);
        assertEquals(1, store.listByStatus("proposed", 50).stream()
            .filter(p -> id.equals(p.get("id"))).count());
        assertFalse(store.listRecent(10).isEmpty());
    }

    @Test
    void decideIsOneShot() {
        String id = store.propose("garp", "value.classDiv", "0", "1", "股息门", null, null, null);
        assertTrue(store.decide(id, "approved", "reviewer-bob", "矩阵证据充分"));
        var p = store.findById(id).orElseThrow();
        assertEquals("approved", p.get("status"));
        assertEquals("reviewer-bob", p.get("decided_by"));
        // 二次裁定失败（一次定型）
        assertFalse(store.decide(id, "rejected", "other", "改判"));
        assertEquals("approved", store.findById(id).orElseThrow().get("status"));
    }

    @Test
    void decideRejectsBadVerb() {
        String id = store.propose("value", "value.entryPct", "0", "10", "h", null, null, null);
        assertThrows(IllegalArgumentException.class, () -> store.decide(id, "applied", "x", null));
    }
}
