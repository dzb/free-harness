package com.jujin.harness.market.health;

import com.jujin.harness.market.collect.CollectSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 东财封禁窗口（2026-11-21）：东财按**单接口签名级**封（本机实测 `kline/get` 与
 * 行业 `clist?fs=m:90+t:2` 被封，同 host 其它接口正常）；参考项目记录过更重的 IP 级
 * 20+ 小时封禁态。两者都不能沿用其它源的 5 分钟恢复窗口——反复重探可能延长封禁。
 *
 * <ul>
 *   <li>东财默认 6 小时（{@code collect.eastmoney.banWindowMs} 可配）</li>
 *   <li>窗口到期后重探仍失败 → 指数顺延 12h → 24h（封顶）</li>
 *   <li>其它源仍 5 分钟；台账按 (source, op) 分槽，封一个接口不连坐同 host 其它接口</li>
 * </ul>
 */
class EastmoneyBanWindowTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private static final long H = 3_600_000L;

    @BeforeEach
    void setUp() {
        CollectSettings.resetBackfillTuningForTests();
        SourceHealth.resetForTests();
        SourceHealth.setClockForTests(now::get);
    }

    @AfterEach
    void tearDown() {
        SourceHealth.setClockForTests(null);
        CollectSettings.resetBackfillTuningForTests();
        SourceHealth.resetForTests();
    }

    private static void failEm() {
        SourceHealth.record("eastmoney", "kline_day", false, 10, "RemoteDisconnected");
    }

    private static long windowOf(String source, String op) {
        return ((Number) SourceHealth.snapshot().stream()
            .filter(r -> source.equals(r.get("source")) && op.equals(r.get("op")))
            .findFirst().orElseThrow().get("recoveryWindowMs")).longValue();
    }

    @Test
    void defaultSixHourWindow() {
        failEm(); failEm(); failEm();
        assertFalse(SourceHealth.available("eastmoney", "kline_day"));
        assertEquals(6 * H, windowOf("eastmoney", "kline_day"), "东财默认 6 小时");

        now.addAndGet(5 * H);   // 5h：旧 5 分钟窗口早该放行，但东财仍应被封着
        assertFalse(SourceHealth.available("eastmoney", "kline_day"),
            "5 小时内不得重探（会延长 IP 封禁）");

        now.addAndGet(H + 1);   // 6h+：到期可重探
        assertTrue(SourceHealth.available("eastmoney", "kline_day"));
    }

    @Test
    void failedProbeAfterWindowDoublesTo12Then24Hours() {
        failEm(); failEm(); failEm();

        now.addAndGet(6 * H + 1);
        assertTrue(SourceHealth.available("eastmoney", "kline_day"), "窗口到期");
        failEm();   // 重探仍失败 → 顺延
        assertEquals(12 * H, windowOf("eastmoney", "kline_day"), "6h → 12h");
        assertFalse(SourceHealth.available("eastmoney", "kline_day"));

        now.addAndGet(12 * H + 1);
        assertTrue(SourceHealth.available("eastmoney", "kline_day"));
        failEm();
        assertEquals(24 * H, windowOf("eastmoney", "kline_day"), "12h → 24h");

        now.addAndGet(24 * H + 1);
        assertTrue(SourceHealth.available("eastmoney", "kline_day"));
        failEm();
        assertEquals(24 * H, windowOf("eastmoney", "kline_day"), "封顶 24h，不再增长");
    }

    @Test
    void failuresInsideWindowDoNotEscalate() {
        failEm(); failEm(); failEm();
        // 窗口内（被错误重探）的失败不算"到期后仍失败"，不能加倍
        now.addAndGet(H);
        failEm(); failEm();
        assertEquals(6 * H, windowOf("eastmoney", "kline_day"));
    }

    @Test
    void successResetsWindowToBase() {
        failEm(); failEm(); failEm();
        now.addAndGet(6 * H + 1);
        failEm();
        assertEquals(12 * H, windowOf("eastmoney", "kline_day"));

        SourceHealth.record("eastmoney", "kline_day", true, 5, null);
        assertEquals(6 * H, windowOf("eastmoney", "kline_day"), "恢复后窗口回到基础值");
        assertTrue(SourceHealth.available("eastmoney", "kline_day"));
    }

    @Test
    void configurableWindow() {
        CollectSettings.setEastmoneyBanWindowMs(2 * H);
        failEm(); failEm(); failEm();
        assertEquals(2 * H, windowOf("eastmoney", "kline_day"));
        now.addAndGet(H);
        assertFalse(SourceHealth.available("eastmoney", "kline_day"));
        now.addAndGet(H + 1);
        assertTrue(SourceHealth.available("eastmoney", "kline_day"));
    }

    @Test
    void otherSourcesStillFiveMinutes() {
        SourceHealth.record("sina", "kline_day", false, 10, "e1");
        SourceHealth.record("sina", "kline_day", false, 10, "e2");
        SourceHealth.record("sina", "kline_day", false, 10, "e3");
        assertEquals(SourceHealth.RECOVERY_WINDOW_MS, windowOf("sina", "kline_day"));
        now.addAndGet(SourceHealth.RECOVERY_WINDOW_MS + 1);
        assertTrue(SourceHealth.available("sina", "kline_day"));
    }

    /**
     * 接口签名封禁 ≠ datacenter-web 不可用：两处域名独立可达，分开登记、互不影响。
     * （2026-11-21 实测：kline/get 与行业 clist 被阻断时，datacenter-web 返回 200。）
     */
    @Test
    void datacenterHealthIsIndependentFromInterfaceBan() {
        failEm(); failEm(); failEm();   // push2his /api/qt/stock/kline/get 被封
        SourceHealth.record("eastmoney-datacenter", "fundamentals", true, 30, null);

        assertFalse(SourceHealth.available("eastmoney", "kline_day"), "kline 接口签名长窗口封禁");
        assertTrue(SourceHealth.available("eastmoney-datacenter", "fundamentals"),
            "datacenter-web 独立可达，必须仍可用");
        assertNotEquals(SourceHealth.RECOVERY_WINDOW_MS, windowOf("eastmoney", "kline_day"));
        assertEquals(SourceHealth.RECOVERY_WINDOW_MS,
            windowOf("eastmoney-datacenter", "fundamentals"), "datacenter 用普通窗口");
    }

    /**
     * 接口签名封禁 ≠ 同 source 其它 op 不可用（实测同 host 的 trends2/fflow 接口 200）：
     * 台账按 (source, op) 分槽，封禁只影响被记录失败的那个 op。
     */
    @Test
    void klineBanDoesNotAffectOtherEastmoneyOps() {
        failEm(); failEm(); failEm();
        SourceHealth.record("eastmoney", "fundflow", true, 20, null);

        assertFalse(SourceHealth.available("eastmoney", "kline_day"), "仅 kline op 不可用");
        assertTrue(SourceHealth.available("eastmoney", "fundflow"),
            "同一 source 的其它 op（资金流）不得被 kline 封禁连坐");
    }
}
