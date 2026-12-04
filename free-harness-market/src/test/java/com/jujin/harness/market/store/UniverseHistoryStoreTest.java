package com.jujin.harness.market.store;

import com.jujin.harness.testkit.TestDbs;
import com.jujin.harness.market.service.UniverseCoverage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 前向宇宙快照：按日可查、ST 按快照日判定、回测覆盖度可解释。 */
class UniverseHistoryStoreTest {

    private static final LocalDate D1 = LocalDate.of(2026, 1, 2);
    private static final LocalDate D2 = LocalDate.of(2026, 1, 5);

    @TempDir
    Path dir;

    private com.jujin.freeway.db.Database db;
    private UniverseHistoryStore store;

    @BeforeEach
    void setUp() {
        db = TestDbs.tempSqlite(dir);
        store = new UniverseHistoryStore(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
    }

    private static Map<String, String> names(String... pairs) {
        var m = new LinkedHashMap<String, String>();
        for (int i = 0; i < pairs.length; i += 2) m.put(pairs[i], pairs[i + 1]);
        return m;
    }

    @Test
    void snapshotIsIdempotentAndAsOfQueryable() {
        assertEquals(3, store.snapshot(D1, names(
            "600519", "贵州茅台", "000001", "ST平安", "300750", "宁德时代")));
        assertTrue(store.latestOnOrBefore(D1.minusDays(1)).isEmpty());

        var snap = store.latestOnOrBefore(D1).orElseThrow();
        assertEquals(D1, snap.date());
        assertEquals(3, snap.codes().size());
        assertTrue(snap.isSt("000001"), "ST 状态按快照日名称判断");
        assertFalse(snap.isSt("600519"));
        assertEquals("贵州茅台", snap.nameByCode().get("600519"));

        // 同日重跑覆盖，不重复
        store.snapshot(D1, names("600519", "贵州茅台", "000001", "*ST平安"));
        var again = store.latestOnOrBefore(D1).orElseThrow();
        assertEquals(2, again.codes().size());
        assertTrue(again.isSt("000001"));
    }

    @Test
    void nearestSnapshotNotFutureAndCoverageExplained() {
        store.snapshot(D1, names("600519", "贵州茅台"));
        store.snapshot(D2, names("600519", "贵州茅台"));
        var snap = store.latestOnOrBefore(D2.plusDays(10)).orElseThrow();
        assertEquals(D2, snap.date(), "只能取 <= asOf 的最近快照");

        var covered = store.coverage(D1, D2);
        assertEquals(UniverseCoverage.Status.COVERED, covered.status());
        assertEquals(D1, covered.firstSnapshot());
        assertEquals(D2, covered.lastSnapshot());

        var stale = store.coverage(D2, D2.plusDays(30));
        assertEquals(UniverseCoverage.Status.PARTIAL, stale.status(),
            "末快照未覆盖到 end 不能报 COVERED");
        assertTrue(stale.note().contains("未覆盖") || stale.note().contains("断档"),
            stale.note());

        var partial = store.coverage(D1.minusDays(1), D2);
        assertEquals(UniverseCoverage.Status.PARTIAL, partial.status());
        assertTrue(partial.note().contains("幸存者偏差"), partial.note());
    }

    @Test
    void noSnapshotIsNoneNotFalseConfidence() {
        var coverage = store.coverage(D1, D2);
        assertEquals(UniverseCoverage.Status.NONE, coverage.status());
        assertTrue(coverage.note().contains("存在幸存者偏差"), coverage.note());
        assertNull(coverage.firstSnapshot());
    }
}
