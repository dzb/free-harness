package com.jujin.harness.strategy;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.db.BatchReadPool;
import com.jujin.harness.factor.score.CustomScoringProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** P1 回归：scoreAll/scoreAllCustom 遇 stored QFQ 必须抛 AdjustmentMismatchException，不得吞成空结果。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class BatchScorePitErrorRegressionTest {

    private static final List<String> KEYS = List.of(
        "harness.app.dir", "harness.data.dir", "harness.runtime.dir",
        "harness.config.dir", "harness.log.dir");

    @TempDir
    Path dir;
    private final Map<String, String> old = new LinkedHashMap<>();
    private BatchReadPool pool;

    @BeforeEach
    void setUp() throws Exception {
        for (String k : KEYS) old.put(k, System.getProperty(k));
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        Files.createDirectories(DataLayout.cacheDir());
        Files.writeString(DataLayout.cacheDir().resolve("stocks.jsonl"),
            "{\"code\":\"600031\",\"name\":\"甲\",\"market\":\"CN\"}\n");
        Path dbFile = DataLayout.marketDb();
        Files.createDirectories(dbFile.getParent());
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dbFile + "?busy_timeout=10000", "sa", ""));
        try {
            var kline = new KLineStore(db, new AdjustmentFactorStore(db));
            BigDecimal p = new BigDecimal("10.0000");
            kline.upsert(List.of(new KLineStore.Bar(LocalDate.of(2026, 1, 5), p, p, p, p,
                1_000_000L, new BigDecimal("10000000"))), "600031", Market.CN,
                KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        } finally {
            db.close();
        }
        pool = new BatchReadPool();
    }

    @AfterEach
    void tearDown() {
        if (pool != null) pool.close();
        for (var e : old.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    @Test
    void scoreAllStoredQfqThrowsInsteadOfReturningEmpty() {
        var engine = new BatchScoreEngine(new StockInfoIndex(null), null, pool, null, null);
        assertThrows(KLineStore.AdjustmentMismatchException.class,
            () -> engine.scoreAll(0, "momentum", () -> false),
            "stored QFQ 不得被 per-code catch 吞掉");
    }

    @Test
    void scoreAllCustomStoredQfqThrowsInsteadOfReturningEmpty() {
        var engine = new BatchScoreEngine(new StockInfoIndex(null), null, pool, null, null);
        var profile = new CustomScoringProfile("builtin", "builtin", Map.of("momentum", 1.0));
        assertThrows(KLineStore.AdjustmentMismatchException.class,
            () -> engine.scoreAllCustom(0, profile, (sf, cv, p) -> null, null, Map.of(),
                LocalDate.of(2026, 1, 5), () -> false),
            "stored QFQ 不得被 custom per-code catch 吞掉");
    }
}
