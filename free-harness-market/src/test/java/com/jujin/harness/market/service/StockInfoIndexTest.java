package com.jujin.harness.market.service;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.market.store.UniverseHistoryStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class StockInfoIndexTest {

    @Test
    void liveAsOfUsesCurrentListingStateNotSnapshotAge() {
        LocalDate today = LocalDate.of(2026, 12, 5);

        assertTrue(StockInfoIndex.useCurrentIndexForLive(today, today, true),
            "实时评分用当前索引：新上市纳入、退市不复活");
        assertFalse(StockInfoIndex.useCurrentIndexForLive(today.minusDays(1), today, true),
            "昨天 asOf 必须走历史快照，避免今天的新上市/退市影响昨天");
        assertFalse(StockInfoIndex.useCurrentIndexForLive(today.minusDays(30), today, true),
            "历史回测仍用历史快照，避免未来函数");
        assertFalse(StockInfoIndex.useCurrentIndexForLive(today, today, false),
            "当前索引不可用时退回历史快照");
    }

    @Test
    void yesterdaySnapshotUnaffectedByTodayListingAndFingerprintTracksSnapshot(@TempDir Path dir)
            throws Exception {
        String[] keys = {"harness.app.dir", "harness.data.dir", "harness.runtime.dir",
            "harness.config.dir", "harness.log.dir"};
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            System.setProperty("harness.app.dir", dir.resolve("app").toString());
            System.setProperty("harness.data.dir", dir.resolve("data").toString());
            System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
            System.setProperty("harness.config.dir", dir.resolve("config").toString());
            System.setProperty("harness.log.dir", dir.resolve("logs").toString());
            var db = Database.create(PoolConfig.defaults(
                "jdbc:sqlite:" + dir.resolve("u.db") + "?busy_timeout=10000", "sa", ""));
            try {
                var history = new UniverseHistoryStore(db);
                LocalDate today = LocalDate.of(2026, 12, 18);
                LocalDate yesterday = today.minusDays(1);
                history.snapshot(yesterday, Map.of("600001", "甲股"));
                var idx = new StockInfoIndex(null, history);
                String fpYesterday = idx.universeFingerprint(yesterday);
                assertEquals(Set.of("600001"), Set.copyOf(idx.allCnCodes(yesterday)));
                assertEquals("甲股", idx.getIdentity("600001", yesterday).name());
                assertFalse(StockInfoIndexUse.check(yesterday, today), "昨天走历史快照");

                // 今天新上市 600002 + 600001 更名 ST：不得影响昨天宇宙/身份/指纹
                history.snapshot(today, Map.of("600001", "*ST甲股", "600002", "新上市"));
                var idx2 = new StockInfoIndex(null, history);
                assertEquals(Set.of("600001"), Set.copyOf(idx2.allCnCodes(yesterday)));
                assertEquals("甲股", idx2.getIdentity("600001", yesterday).name());
                assertEquals(fpYesterday, idx2.universeFingerprint(yesterday));
                // 今天（asOf>=today）使用当前索引 if loaded else snapshot; fingerprint differs from yesterday
                assertNotEquals(fpYesterday, idx2.universeFingerprint(today));
            } finally {
                db.close();
            }
        } finally {
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    private static final class StockInfoIndexUse {
        static boolean check(LocalDate asOf, LocalDate today) {
            return StockInfoIndex.useCurrentIndexForLive(asOf, today, true);
        }
    }
}
