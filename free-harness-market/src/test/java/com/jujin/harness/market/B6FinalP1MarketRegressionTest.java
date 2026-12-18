package com.jujin.harness.market;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KLineStore;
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

/** 最新 P1 独立回归（market 侧）：BatchResult 未来行跳过但当前存量 QFQ 仍严格抛错。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6FinalP1MarketRegressionTest {

    private static final List<String> KEYS = List.of(
        "harness.app.dir", "harness.data.dir", "harness.runtime.dir",
        "harness.config.dir", "harness.log.dir");

    @TempDir
    Path dir;

    private final Map<String, String> oldProps = new LinkedHashMap<>();
    private Database db;
    private AdjustmentFactorStore factorStore;
    private KLineStore kline;

    @BeforeEach
    void setUp() throws Exception {
        for (String k : KEYS) oldProps.put(k, System.getProperty(k));
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        Files.createDirectories(DataLayout.cacheDir());
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("p1-market.db") + "?busy_timeout=10000", "sa", ""));
        factorStore = new AdjustmentFactorStore(db);
        kline = new KLineStore(db, factorStore);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        for (var e : oldProps.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private static KLineStore.Bar bar(LocalDate d, String adjust) {
        BigDecimal p = new BigDecimal("10.0000");
        return new KLineStore.Bar(d, p, p, p, p, 1_000L, new BigDecimal("10000"), adjust);
    }

    private void seedRaw(String code, LocalDate... dates) {
        var bars = new ArrayList<KLineStore.Bar>();
        for (LocalDate d : dates) bars.add(bar(d, KLineStore.ADJUST_NONE));
        kline.upsert(bars, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
    }

    private void seedFactors(String code, LocalDate... dates) {
        var fs = new ArrayList<AdjustmentFactorStore.Factor>();
        for (LocalDate d : dates) fs.add(new AdjustmentFactorStore.Factor(d, BigDecimal.ONE));
        factorStore.upsertFactors(code, Market.CN, fs);
    }

    @Test
    void pitBatchQuerySkipsFutureRowsMissingFactorOrNonRawButCurrentStoredStillThrows() {
        LocalDate d1 = LocalDate.of(2025, 2, 3);
        LocalDate d2 = LocalDate.of(2025, 2, 4);
        LocalDate d3 = LocalDate.of(2025, 2, 5);
        LocalDate d4 = LocalDate.of(2025, 2, 6);

        // A：当前 d1,d2 有因子；未来 d3 无因子 → 不抛错且只返回 d1,d2。
        String futureNoFactor = "600071";
        seedRaw(futureNoFactor, d1, d2, d3);
        seedFactors(futureNoFactor, d1, d2);
        var resA = kline.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d4,
            KLineStore.ADJUST_QFQ, d2);
        assertEquals(2, resA.forCode(futureNoFactor).size(),
            "未来行缺因子不得抛错，且不得返回未来行: " + resA.forCode(futureNoFactor));
        assertTrue(resA.forCode(futureNoFactor).stream().noneMatch(b -> b.date().isAfter(d2)));

        // B：当前 d1,d2 为 raw；未来 d3 行为非 NONE(QFQ) → 同样跳过不抛错。
        String futureNonRaw = "600072";
        seedRaw(futureNonRaw, d1, d2);
        seedFactors(futureNonRaw, d1, d2);
        kline.upsert(List.of(bar(d3, KLineStore.ADJUST_QFQ)), futureNonRaw, Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        var resB = kline.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d3,
            KLineStore.ADJUST_QFQ, d2);
        assertEquals(2, resB.forCode(futureNonRaw).size(),
            "未来非 NONE 行不得触发 AdjustmentMismatch: " + resB.forCode(futureNonRaw));
        assertTrue(resB.forCode(futureNonRaw).stream().noneMatch(b -> b.date().isAfter(d2)));

        // C：当前（<=asOf）行本身为存量 QFQ → 仍必须抛 AdjustmentMismatchException。
        String currentStored = "600073";
        seedRaw(currentStored, d1);
        kline.upsert(List.of(bar(d2, KLineStore.ADJUST_QFQ)), currentStored, Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        seedFactors(currentStored, d1, d2);
        assertThrows(KLineStore.AdjustmentMismatchException.class,
            () -> kline.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d3,
                KLineStore.ADJUST_QFQ, d2),
            "当前行存量 QFQ 仍必须严格抛 AdjustmentMismatchException");
    }
}
