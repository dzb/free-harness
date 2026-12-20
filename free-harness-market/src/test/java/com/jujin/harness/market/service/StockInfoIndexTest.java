package com.jujin.harness.market.service;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.market.store.UniverseHistoryStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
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

    @Test
    void stockMasterTableIsSourceAndLegacyJsonlImportsOnce(@TempDir Path dir) throws Exception {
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
            var cacheDir = com.jujin.harness.kernel.DataLayout.cacheDir();
            Files.createDirectories(cacheDir);
            Path legacyFile = cacheDir.resolve("stocks.jsonl");
            Files.writeString(legacyFile,
                "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\","
                    + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"贵州\"}\n"
                    + "{\"code\":\"000001\",\"name\":\"平安银行\",\"market\":\"CN\"}\n");
            var db = Database.create(PoolConfig.defaults(
                "jdbc:sqlite:" + dir.resolve("market.db") + "?busy_timeout=10000", "sa", ""));
            try {
                var idx = new StockInfoIndex(null, null, db);
                assertEquals("贵州茅台", idx.getIdentity("600519").name());
                assertEquals("平安银行", idx.getIdentity("000001").name());
                assertEquals(2, db.query("SELECT COUNT(*) c FROM stock_master")
                    .one(com.jujin.freeway.db.Row.class).get().asInt("c"),
                    "旧 stocks.jsonl 应导入 stock_master");

                // 删掉旧 JSONL 后，新实例仍从 stock_master 加载（不再依赖文件）
                Files.delete(legacyFile);
                var idxFromDb = new StockInfoIndex(null, null, db);
                assertEquals("贵州茅台", idxFromDb.getIdentity("600519").name());
                assertEquals("贵州", idxFromDb.getCore(
                    com.jujin.harness.market.StockIdentity.of("600519", "贵州茅台",
                        com.jujin.harness.market.Market.CN)).area());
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
