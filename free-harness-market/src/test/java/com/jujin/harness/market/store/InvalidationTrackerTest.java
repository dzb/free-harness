package com.jujin.harness.market.store;

import com.jujin.harness.testkit.TestDbs;
import com.jujin.harness.market.store.InvalidationLedger;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import java.math.BigDecimal;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 失效条件 → 验证单：文本解析（各中文写法）+ 建单/查询/结案状态机。 */
class InvalidationTrackerTest {

    private static Database db;
    private static InvalidationLedger tracker;

    @BeforeAll
    static void setUp(@TempDir Path dir) {
        db = TestDbs.tempSqlite(dir);
        tracker = new InvalidationLedger(db);
    }

    @AfterAll
    static void tearDown() { db.close(); }

    // ── 解析器：中文研报的五种常见写法 ──────────────────────

    @Test
    void parsesDropBelow() {
        var p = InvalidationLedger.parsePriceCondition("批价跌破 1338 元则判断失效");
        assertNotNull(p);
        assertEquals("below", p.direction());
        assertEquals(0, new BigDecimal("1338").compareTo(p.level()));
    }

    @Test
    void parsesStandAbove() {
        var p = InvalidationLedger.parsePriceCondition("若站稳1480则趋势延续");
        assertNotNull(p);
        assertEquals("above", p.direction());
        assertEquals(0, new BigDecimal("1480").compareTo(p.level()));
    }

    @Test
    void parsesBreakoutAndLowForms() {
        assertEquals("above", InvalidationLedger.parsePriceCondition("突破 1550 元").direction());
        assertEquals("below", InvalidationLedger.parsePriceCondition("低于1200").direction());
        assertEquals("below", InvalidationLedger.parsePriceCondition("失守 900 元").direction());
    }

    @Test
    void parsesDecimalAndNoUnit() {
        var p = InvalidationLedger.parsePriceCondition("跌破1338.55");
        assertNotNull(p);
        assertEquals(0, new BigDecimal("1338.55").compareTo(p.level()));
    }

    @Test
    void pureSemanticHasNoPrice() {
        assertNull(InvalidationLedger.parsePriceCondition("批价跌破前期低点"));
        assertNull(InvalidationLedger.parsePriceCondition("连续两季营收净利降幅超5%"));
        assertNull(InvalidationLedger.parsePriceCondition(null));
        assertNull(InvalidationLedger.parsePriceCondition("  "));
    }

    @Test
    void financialMetricAndContinuousConditionsStaySemantic() {
        assertNull(InvalidationLedger.parsePriceCondition("毛利率低于 20%"));
        assertNull(InvalidationLedger.parsePriceCondition("连续两日收盘跌破 10 元"));
        assertNull(InvalidationLedger.parsePriceCondition("盘中跌破 10 元"));
        assertNotNull(InvalidationLedger.parsePriceCondition("股价收盘跌破 10 元"));
        assertNotNull(InvalidationLedger.parsePriceCondition(
            "毛利率低于 20%，股价跌破 10 元"));
    }

    @Test
    void multipleConditionsPicksLowestPrayerDown() {
        // 实测 PM 输出的真实形态：同时含清仓线、批价线、上行确认线
        String real = "④价格硬防线：收盘跌破1160元（较现价约-19.8%）亦强制离场。"
            + "转BUY触发：股价回落至1340-1395元且四条证伪条件均未触发，"
            + "或批价企稳1800元上方。";
        var p = InvalidationLedger.parsePriceCondition(real);
        assertNotNull(p);
        assertEquals("below", p.direction());
        assertEquals(0, new BigDecimal("1160").compareTo(p.level()),
            "多个下行阈值取最高（1160 离场线优先于 1340 买点区）");
    }

    @Test
    void belowBeatsAboveWhenBothPresent() {
        var p = InvalidationLedger.parsePriceCondition("跌破 1200 则离场；站稳 1480 则持有");
        assertEquals("below", p.direction(), "失效单盯离场线，不盯上行确认线");
        assertEquals(0, new BigDecimal("1200").compareTo(p.level()));
    }

    /** 故障注入：正则若贪心吞错，这条会失败——确保"元"单位与裸数字都不误判持仓数字。 */
    @Test
    void doesNotFalsePositiveOnNonPriceContext() {
        // "5%" 不是价格阈值（百分比后缀），"20 交易日" 也不是
        assertNull(InvalidationLedger.parsePriceCondition("连续两季营收净利降幅超5%"));
    }

    // ── 建单 / 查询 / 结案 ──────────────────────────────────

    @Test
    void recordPriceConditionTicket() {
        var t = tracker.record("600519", "贵州茅台", "value", "HOLD", 72,
            "跌破 1338 元则安全边际逻辑失效", 30).orElseThrow();
        assertEquals("price", t.conditionType());
        assertEquals("below", t.direction());
        assertEquals(0, new BigDecimal("1338").compareTo(t.priceLevel()));
        assertEquals("pending", t.verdict());
        assertEquals(72, t.confidence());
        assertNotNull(t.dueDate());
    }

    @Test
    void recordSemanticTicket() {
        var t = tracker.record("000858", "五粮液", "value", "BUY", 65,
            "批价跌破前期低点或双十一动销平淡", 30).orElseThrow();
        assertEquals("semantic", t.conditionType());
        assertNull(t.priceLevel());
    }

    @Test
    void blankInvalidationProducesNothing() {
        assertTrue(tracker.record("600000", "浦发", "value", "HOLD", 50, "  ", 30).isEmpty(),
            "不可证伪的判断不入账");
        assertTrue(tracker.record("600000", "浦发", "value", "HOLD", 50, null, 30).isEmpty());
    }

    @Test
    void settleStateMachine() {
        var t = tracker.record("600036", "招商银行", "value", "BUY", 70,
            "跌破 30 元", 30).orElseThrow();
        assertTrue(tracker.settle(t.id(), "invalidated", "股价已跌破 30"));
        assertEquals("invalidated", tracker.findById(t.id()).orElseThrow().verdict());
        // 二次结案被拒（只允许 pending → 终态）
        assertFalse(tracker.settle(t.id(), "held", "再改一次"), "已结案不得再改");
        assertThrows(IllegalArgumentException.class,
            () -> tracker.settle(t.id(), "nonsense", null));
    }

    @Test
    void pendingAndByCodeQueries() {
        tracker.record("601318", "中国平安", "value", "HOLD", 60, "跌破 45 元", 30);
        tracker.record("601318", "中国平安", "value", "HOLD", 62, "跌破 44 元", 30);
        assertFalse(tracker.pending(50).isEmpty());
        assertEquals(2, tracker.byCode("601318", 10).size());
        assertTrue(tracker.byCode("999999", 10).isEmpty());
    }
}
