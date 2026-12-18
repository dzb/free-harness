package com.jujin.harness.market;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.UniverseHistoryStore;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** B6 最终 A/B 独立回归（market 侧）：A4 时点宇宙、A6 批量复权查询失败上抛/缺锚剔除。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6FinalABMarketRegressionTest {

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
            "jdbc:sqlite:" + dir.resolve("ab-market.db") + "?busy_timeout=10000", "sa", ""));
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

    // ── A4: today-1 历史快照 / today 当前索引 ──────────────────

    @Test
    void stockInfoIndexUsesHistoryForYesterdayAndCurrentOnlyForToday() throws Exception {
        LocalDate today = TimeUtils.nowCn();
        LocalDate yesterday = today.minusDays(1);
        var history = new UniverseHistoryStore(db);
        history.snapshot(yesterday, Map.of("600001", "甲股", "600002", "乙股"));
        // 今天的 history 快照故意与当前索引不同：today live 必须用当前索引（新上市/ST/退市）。
        history.snapshot(today, Map.of("600001", "历史旧名", "600003", "历史新名"));

        // 当前索引：600001 已 ST 改名，600002 退市消失，600003 新上市。
        Files.writeString(DataLayout.cacheDir().resolve("stocks.jsonl"),
            "{\"code\":\"600001\",\"name\":\"*ST甲股\",\"market\":\"CN\",\"exchange\":\"SSE\","
                + "\"board\":\"MAIN\",\"area\":\"\"}\n"
                + "{\"code\":\"600003\",\"name\":\"新上市\",\"market\":\"CN\",\"exchange\":\"SSE\","
                + "\"board\":\"MAIN\",\"area\":\"\"}\n",
            StandardCharsets.UTF_8);
        var idx = new StockInfoIndex(null, history);

        // 昨天（today-1）：必须用历史快照，不受今天退市/新上市/ST/改名影响。
        assertEquals(Set.of("600001", "600002"), Set.copyOf(idx.allCnCodes(yesterday)));
        assertEquals("甲股", idx.getIdentity("600001", yesterday).name());
        assertEquals("乙股", idx.getIdentity("600002", yesterday).name(),
            "昨天退市股仍应在历史宇宙中");
        assertNull(idx.getIdentity("600003", yesterday), "昨天尚未上市的新股不可见");
        String fpYesterday = idx.universeFingerprint(yesterday);
        assertNotNull(fpYesterday);

        // 今天：使用当前索引（新上市纳入、退市不复活、ST/改名生效），不使用 history today 快照。
        assertEquals(Set.of("600001", "600003"), Set.copyOf(idx.allCnCodes(today)));
        assertEquals("*ST甲股", idx.getIdentity("600001", today).name(),
            "today 应使用当前索引名称");
        assertEquals("新上市", idx.getIdentity("600003", today).name());
        assertNull(idx.getIdentity("600002", today), "today 退市股不得从历史快照复活");
        String fpToday = idx.universeFingerprint(today);
        assertNotEquals(fpYesterday, fpToday, "ST/成员变化应改变今日宇宙指纹");

        // 当前索引再次变化仍不影响 yesterday 身份/成员/指纹。
        Files.writeString(DataLayout.cacheDir().resolve("stocks.jsonl"),
            "{\"code\":\"600001\",\"name\":\"又改名\",\"market\":\"CN\"}\n",
            StandardCharsets.UTF_8);
        var idx2 = new StockInfoIndex(null, history);
        assertEquals(Set.of("600001", "600002"), Set.copyOf(idx2.allCnCodes(yesterday)));
        assertEquals("甲股", idx2.getIdentity("600001", yesterday).name());
        assertEquals(fpYesterday, idx2.universeFingerprint(yesterday));
    }

    // ── A6: carryFactors / batchQuery PIT 查询失败上抛 ─────────

    @Test
    void carryFactorsAndPitBatchQueryFailLoudWhenFactorQueryFails() throws Exception {
        LocalDate d1 = LocalDate.of(2025, 1, 2);
        LocalDate d2 = LocalDate.of(2025, 1, 3);
        // 破坏因子表，使 carryFactors / anchorFactors 查询抛错。
        db.execute("DROP TABLE factor_daily");

        var carry = KLineStore.class.getDeclaredMethod("carryFactors", Market.class,
            LocalDate.class);
        carry.setAccessible(true);
        var ex = assertThrows(java.lang.reflect.InvocationTargetException.class,
            () -> carry.invoke(kline, Market.CN, d1));
        assertInstanceOf(IllegalStateException.class, ex.getCause(),
            "carryFactors 失败必须抛 IllegalStateException: " + ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("复权因子续接查询失败"),
            ex.getCause().getMessage());

        var pit = assertThrows(IllegalStateException.class,
            () -> kline.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d2,
                KLineStore.ADJUST_QFQ, d2),
            "batchQuery(adjustAsOf) 因子查询失败必须上抛，不得静默返回空");
        assertTrue(pit.getMessage().contains("K线批量 PIT 查询失败"), pit.getMessage());

        // 旧非 PIT batchQuery 仍保持历史容错行为（不被本次改动扩大为崩溃）。
        var legacy = kline.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d2,
            KLineStore.ADJUST_QFQ);
        assertNotNull(legacy);
    }

    // ── A6: 缺锚仍剔除且正常锚保留 ─────────────────────────────

    @Test
    void pitBatchQueryExcludesCodesMissingAnchorAndKeepsAnchoredOnes() {
        LocalDate d1 = LocalDate.of(2025, 2, 3);
        LocalDate d2 = LocalDate.of(2025, 2, 4);
        LocalDate d3 = LocalDate.of(2025, 2, 5);
        String noAnchor = "600011";
        String withAnchor = "600012";
        BigDecimal p = new BigDecimal("10.0000");
        var raw = new ArrayList<KLineBar>();
        for (LocalDate d : List.of(d1, d2, d3)) {
            raw.add(new KLineStore.Bar(d, p, p, p, p, 1_000L, new BigDecimal("10000"),
                KLineStore.ADJUST_NONE));
        }
        kline.upsert(raw, noAnchor, Market.CN, KLineStore.Period.DAILY,
            KLineStore.ADJUST_NONE);
        kline.upsert(raw, withAnchor, Market.CN, KLineStore.Period.DAILY,
            KLineStore.ADJUST_NONE);
        // 只给 withAnchor 因子；noAnchor 无任何锚（anchorFactors 中缺失）。
        factorStore.upsertFactors(withAnchor, Market.CN, List.of(
            new AdjustmentFactorStore.Factor(d1, BigDecimal.ONE),
            new AdjustmentFactorStore.Factor(d2, BigDecimal.ONE),
            new AdjustmentFactorStore.Factor(d3, BigDecimal.ONE)));

        // PIT 严格失败：缺锚不再静默剔除，抛 FactorCoverageException。
        assertThrows(KLineStore.FactorCoverageException.class,
            () -> kline.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d3,
                KLineStore.ADJUST_QFQ, d3),
            "PIT QFQ 缺锚必须显式抛 FactorCoverageException");
        // 非 PIT legacy 路径保持旧容错：剔除缺锚代码、保留有锚代码。
        var legacy = kline.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d3,
            KLineStore.ADJUST_QFQ);
        assertTrue(legacy.codes().contains(withAnchor));
        assertFalse(legacy.codes().contains(noAnchor));
    }
}
