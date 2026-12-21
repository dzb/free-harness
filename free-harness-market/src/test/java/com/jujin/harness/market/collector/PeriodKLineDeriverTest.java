package com.jujin.harness.market.collector;
import com.jujin.harness.market.collector.PeriodKLineDeriver;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KLineStore;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 周/月线派生回归测试 — 幻影行清理、跨年 ISO 周键、窗口边界残 bar。
 * 对应 2026-09 审计发现的三类存量损坏（600519 单月 5 根"月线"等）。
 */
class PeriodKLineDeriverTest {

    private static Database db;
    private static KLineStore store;
    private static final Market CN = Market.CN;

    /** 2025-12-01(一) ~ 2026-01-09(五) 的全部工作日（含元旦 — 派生不感知休市，仅日线聚合）。 */
    private static final List<LocalDate> TRADING_DAYS = tradingDays();

    private static List<LocalDate> tradingDays() {
        var out = new ArrayList<LocalDate>();
        for (LocalDate d = LocalDate.of(2025, 12, 1); !d.isAfter(LocalDate.of(2026, 1, 9)); d = d.plusDays(1)) {
            if (d.getDayOfWeek().getValue() <= 5) out.add(d);
        }
        return out;
    }

    private static KLineBar dailyBar(LocalDate d) {
        BigDecimal c = new BigDecimal(100 + d.getDayOfYear());
        return new KLineStore.Bar(d, c, c.add(BigDecimal.ONE), c.subtract(BigDecimal.ONE),
            c, 1000L, new BigDecimal("1e6"));
    }

    @BeforeAll
    static void setUp() {
        String url = "jdbc:sqlite:" + java.nio.file.Path.of(
            System.getProperty("java.io.tmpdir"), "periods-" + System.nanoTime() + ".db")
            + "?busy_timeout=10000";
        db = Database.create(PoolConfig.defaults(url, "sa", ""));
        store = new KLineStore(db, new AdjustmentFactorStore(db));
    }

    @AfterAll
    static void tearDown() {
        db.close();
    }

    /** 每个测试独立 code，避免派生行互相污染。 */
    private static String seed(String code) {
        var bars = TRADING_DAYS.stream().map(PeriodKLineDeriverTest::dailyBar).toList();
        store.upsert(bars, code, CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        return code;
    }

    private static TreeMap<LocalDate, KLineBar> weeklyByKey(String code) {
        var map = new TreeMap<LocalDate, KLineBar>();
        for (var b : store.query(code, CN, KLineStore.Period.WEEKLY,
            LocalDate.of(2025, 1, 1), LocalDate.of(2027, 1, 1), KLineStore.ADJUST_NONE)) {
            map.put(b.date(), b);
        }
        return map;
    }

    private static List<KLineBar> monthlyAll(String code) {
        return store.query(code, CN, KLineStore.Period.MONTHLY,
            LocalDate.of(2025, 1, 1), LocalDate.of(2027, 1, 1), KLineStore.ADJUST_NONE);
    }

    private static long distinctIsoWeeks(List<LocalDate> days) {
        return days.stream().map(d -> d.minusDays(d.getDayOfWeek().getValue() - 1L)).distinct().count();
    }

    @Test
    void derive_producesOneBarPerPeriod_andHealsPhantomsAcrossRuns() {
        String code = seed("600901");
        // 模拟每日采集：连续 3 天以推进的 to 增量派生 — 每 ISO 周始终恰好一根
        PeriodKLineDeriver.derive(store, code, CN,
            LocalDate.of(2025, 12, 1), LocalDate.of(2026, 1, 6));   // to=周二 → 当周残 bar 键 01-06
        PeriodKLineDeriver.derive(store, code, CN,
            LocalDate.of(2025, 12, 2), LocalDate.of(2026, 1, 7));   // to=周三 → 键漂移 01-07，旧 01-06 必须被删
        PeriodKLineDeriver.derive(store, code, CN,
            LocalDate.of(2025, 12, 3), LocalDate.of(2026, 1, 8));   // to=周四
        var toJan8 = TRADING_DAYS.stream().filter(d -> !d.isAfter(LocalDate.of(2026, 1, 8))).toList();
        assertEquals(distinctIsoWeeks(toJan8), weeklyByKey(code).size(),
            "每 ISO 周恰好一根，不得残留当周历史幻影键");
        assertEquals(2, monthlyAll(code).size(), "2025-12 与 2026-01 各恰好一根（修复前单月逐日累加多根）");
    }

    @Test
    void yearBoundaryWeek_notMergedOrSplit() {
        String code = seed("600902");
        PeriodKLineDeriver.derive(store, code, CN,
            LocalDate.of(2025, 12, 1), LocalDate.of(2026, 1, 9));
        var bar = weeklyByKey(code).get(LocalDate.of(2026, 1, 2));
        assertNotNull(bar, "2025-12-29~2026-01-02 同属一个 ISO 周，应聚合为单一 2026-01-02 周 bar");
        assertEquals(dailyBar(LocalDate.of(2025, 12, 29)).open(), bar.open(),
            "open = 跨年周第一个交易日开盘（旧 yyyy-'W'ww 键会并入年初旧周或分裂）");
        assertEquals(dailyBar(LocalDate.of(2026, 1, 2)).close(), bar.close());
        assertEquals(5 * 1000L, bar.volume(), "12-29/30/31 + 01-01/02 五根合成日线量能合并");
        assertEquals(0, new BigDecimal("5000000").compareTo(bar.amount()),
            "周线 amount 应合并五根日线成交额（P0 口径对齐）");
    }

    @Test
    void midWeekWindow_doesNotTruncateBoundaryPeriod() {
        String code = seed("600903");
        PeriodKLineDeriver.derive(store, code, CN,
            LocalDate.of(2025, 12, 1), LocalDate.of(2026, 1, 9));
        var fullWeekOpen = weeklyByKey(code).get(LocalDate.of(2026, 1, 2)).open();
        // 模拟从周中段切入的增量窗口（旧实现会把边界完整周覆盖成 1-4 天残 bar）
        PeriodKLineDeriver.derive(store, code, CN,
            LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 9));
        assertEquals(fullWeekOpen, weeklyByKey(code).get(LocalDate.of(2026, 1, 2)).open(),
            "窗口起点回补到周一，边界周 bar 不得被残化覆盖");

        // 月线：窗口从周中切入时，已完成的 12 月 bar 不受触碰
        var decOpen = monthlyAll(code).stream()
            .filter(b -> b.date().getMonthValue() == 12).findFirst().orElseThrow().open();
        PeriodKLineDeriver.derive(store, code, CN,
            LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 9));
        var jan = monthlyAll(code);
        assertEquals(2, jan.size(), "1 月窗口不新增/丢失 12 月 bar");
        assertEquals(decOpen, jan.stream()
            .filter(b -> b.date().getMonthValue() == 12).findFirst().orElseThrow().open(),
            "1 月窗口不得篡改已完成的 12 月月 bar");
    }

    @Test
    void holidayShortWeek_isRetained() {
        // 旧实现 <3 根剔除 — 模拟春节周只有 2 个交易日
        var days = List.of(
            LocalDate.of(2026, 2, 2), LocalDate.of(2026, 2, 3),           // 第 1 周 2 天
            LocalDate.of(2026, 2, 9), LocalDate.of(2026, 2, 10),
            LocalDate.of(2026, 2, 11));                                    // 第 2 周 3 天
        var bars = days.stream().map(PeriodKLineDeriverTest::dailyBar).toList();
        var summary = com.jujin.harness.market.indicator.TechnicalSummary.computeWeekly(bars);
        assertNotNull(summary);
        assertEquals(2, summary.bars().size(), "2 个交易日的节假日周必须保留为合法周 bar");
        assertEquals(LocalDate.of(2026, 2, 3), summary.bars().get(0).date());
    }
}
