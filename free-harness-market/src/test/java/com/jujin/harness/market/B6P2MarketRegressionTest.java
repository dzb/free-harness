package com.jujin.harness.market;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.IndustryHistoryStore;
import com.jujin.harness.market.store.KLineStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** B6 剩余 P2 缓存/PIT 独立回归（market 侧）：batchQuery PIT 严格失败、legacy 容错、行业 ISO 归日。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6P2MarketRegressionTest {

    private static final List<String> KEYS = List.of(
        "harness.app.dir", "harness.data.dir", "harness.runtime.dir",
        "harness.config.dir", "harness.log.dir");

    @TempDir
    Path dir;

    private final java.util.Map<String, String> oldProps = new java.util.LinkedHashMap<>();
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
        Files.createDirectories(com.jujin.harness.kernel.DataLayout.cacheDir());
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("p2-market.db") + "?busy_timeout=10000", "sa", ""));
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

    private void clearAll() {
        db.execute("DELETE FROM kline_daily");
        db.execute("DELETE FROM factor_daily");
    }

    private static List<KLineStore.Bar> bars(LocalDate... dates) {
        var list = new ArrayList<KLineStore.Bar>();
        BigDecimal p = new BigDecimal("10.0000");
        for (LocalDate d : dates) {
            list.add(new KLineStore.Bar(d, p, p, p, p, 1_000L,
                new BigDecimal("10000"), KLineStore.ADJUST_NONE));
        }
        return list;
    }

    private void seedRaw(String code, LocalDate... dates) {
        kline.upsert(bars(dates), code, Market.CN, KLineStore.Period.DAILY,
            KLineStore.ADJUST_NONE);
    }

    private void seedFactors(String code, LocalDate... dates) {
        var fs = new ArrayList<AdjustmentFactorStore.Factor>();
        for (LocalDate d : dates) fs.add(new AdjustmentFactorStore.Factor(d, BigDecimal.ONE));
        factorStore.upsertFactors(code, Market.CN, fs);
    }

    @Test
    void batchQueryPitRejectsStoredBarsStrictly() {
        LocalDate d1 = LocalDate.of(2025, 2, 3);
        LocalDate d2 = LocalDate.of(2025, 2, 4);
        for (String stored : List.of(KLineStore.ADJUST_QFQ, KLineStore.ADJUST_HFQ)) {
            clearAll();
            String code = "600031";
            kline.upsert(bars(d1, d2), code, Market.CN, KLineStore.Period.DAILY, stored);
            seedFactors(code, d1, d2);
            assertThrows(KLineStore.AdjustmentMismatchException.class,
                () -> kline.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d2,
                    KLineStore.ADJUST_QFQ, d2),
                "batchQuery(adjustAsOf) 遇到存量 " + stored + " 必须显式抛 AdjustmentMismatchException");
        }
    }

    @Test
    void batchQueryPitRejectsMissingAnchorAndMissingPreCarryFactor() {
        LocalDate d1 = LocalDate.of(2025, 2, 3);
        LocalDate d2 = LocalDate.of(2025, 2, 4);
        LocalDate d3 = LocalDate.of(2025, 2, 5);
        LocalDate d4 = LocalDate.of(2025, 2, 6);

        // 缺锚：因子仅存在于 asOf 之后（d4），d3 查询无 <=asOf 锚且无前置因子。
        clearAll();
        String noAnchor = "600041";
        seedRaw(noAnchor, d1, d2, d3);
        seedFactors(noAnchor, d4);
        var exAnchor = assertThrows(KLineStore.FactorCoverageException.class,
            () -> kline.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d3,
                KLineStore.ADJUST_QFQ, d3),
            "PIT QFQ 缺锚必须抛 FactorCoverageException");
        assertTrue(exAnchor.getMessage().contains("因子覆盖不足/缺锚")
                || exAnchor.getMessage().contains("覆盖"),
            exAnchor.getMessage());

        // 缺前置因子：因子只从窗口末段 d3 开始，窗口首段 d1 无前置因子（asOf=d3 有锚）。
        clearAll();
        String noCarry = "600042";
        seedRaw(noCarry, d1, d2, d3);
        seedFactors(noCarry, d3);
        var exCarry = assertThrows(KLineStore.FactorCoverageException.class,
            () -> kline.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d3,
                KLineStore.ADJUST_QFQ, d3),
            "窗口首段缺前置因子必须抛 FactorCoverageException");
        assertTrue(exCarry.getMessage().contains("覆盖") || exCarry.getMessage().contains("缺"),
            exCarry.getMessage());
    }

    @Test
    void legacyBatchQueryStillExcludesBadCodesAndTolerates() {
        LocalDate d1 = LocalDate.of(2025, 2, 3);
        LocalDate d2 = LocalDate.of(2025, 2, 4);
        LocalDate d3 = LocalDate.of(2025, 2, 5);
        clearAll();
        String ok = "600051";
        String noFactor = "600052";
        String stored = "600053";
        seedRaw(ok, d1, d2, d3);
        seedFactors(ok, d1, d2, d3);
        seedRaw(noFactor, d1, d2, d3);
        kline.upsert(bars(d1, d2, d3), stored, Market.CN, KLineStore.Period.DAILY,
            KLineStore.ADJUST_QFQ);
        seedFactors(stored, d1, d2, d3);

        var legacy = kline.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d3,
            KLineStore.ADJUST_QFQ);
        assertTrue(legacy.codes().contains(ok), "正常 raw+factor 代码应保留: " + legacy.codes());
        assertFalse(legacy.codes().contains(noFactor), "缺因子代码 legacy 应剔除: " + legacy.codes());
        assertFalse(legacy.codes().contains(stored), "存量 QFQ 代码 legacy 应剔除: " + legacy.codes());
        assertEquals(3, legacy.forCode(ok).size());
        assertEquals(10.0, legacy.forCode(ok).get(0).close().doubleValue(), 1e-9);
    }

    @Test
    void industryImportJsonlResolvesIsoInstantInShanghaiZone() throws Exception {
        Path jsonl = dir.resolve("industry.jsonl");
        Files.writeString(jsonl,
            "{\"code\":\"600061\",\"industry\":\"行业甲\","
                + "\"effectiveFrom\":\"2025-03-02T16:30:00Z\"}\n"
                + "{\"code\":\"600062\",\"industry\":\"行业乙\","
                + "\"effectiveFrom\":\"2025-03-02T15:59:59Z\"}\n"
                + "{\"code\":\"600063\",\"industry\":\"行业丙\","
                + "\"effectiveFrom\":\"2025-03-02\"}\n"
                + "{\"code\":\"600064\",\"industry\":\"行业丁\","
                + "\"enrichedAt\":\"2025-03-02T16:00:00Z\"}\n",
            StandardCharsets.UTF_8);
        var store = new IndustryHistoryStore(db);
        assertEquals(4, store.importJsonl(jsonl));
        LocalDate d2 = LocalDate.of(2025, 3, 2);
        LocalDate d3 = LocalDate.of(2025, 3, 3);
        // 16:30Z = 上海 3/3 00:30 → 归 3/3。
        assertNull(store.industryAt("600061", d2));
        assertEquals("行业甲", store.industryAt("600061", d3));
        // 15:59:59Z = 上海 3/2 23:59:59 → 归 3/2。
        assertEquals("行业乙", store.industryAt("600062", d2));
        // 纯日期按原日期。
        assertEquals("行业丙", store.industryAt("600063", d2));
        // enrichedAt 字段同样走上海时区。
        assertNull(store.industryAt("600064", d2));
        assertEquals("行业丁", store.industryAt("600064", d3));
    }
}
