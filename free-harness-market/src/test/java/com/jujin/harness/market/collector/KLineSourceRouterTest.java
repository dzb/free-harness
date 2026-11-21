package com.jujin.harness.market.collector;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 深补选源：腾讯优先，限流/禁用切东财，两者都不可用则等待。 */
class KLineSourceRouterTest {

    @Test
    void tencentPreferredWhenUsable() {
        var r = KLineSourceRouter.choose(true, true);
        assertEquals(KLineSourceRouter.Source.TENCENT, r.source());
        assertTrue(r.usable());
    }

    @Test
    void blockedTencentFallsBackToEastmoney() {
        var r = KLineSourceRouter.choose(false, true);
        assertEquals(KLineSourceRouter.Source.EASTMONEY, r.source());
        assertTrue(r.reason().contains("腾讯"), r.reason());
    }

    @Test
    void bothUnavailableMeansWait() {
        var r = KLineSourceRouter.choose(false, false, false);
        assertNull(r.source());
        assertFalse(r.usable());
        assertTrue(r.reason().contains("都不可用"), r.reason());
    }

    @Test
    void tickflowIsLastResortOnly() {
        assertEquals(KLineSourceRouter.Source.TENCENT,
            KLineSourceRouter.choose(true, true, true).source(), "腾讯优先");
        assertEquals(KLineSourceRouter.Source.EASTMONEY,
            KLineSourceRouter.choose(false, true, true).source(), "东财次之");
        assertEquals(KLineSourceRouter.Source.TICKFLOW,
            KLineSourceRouter.choose(false, false, true).source(), "腾讯/东财都不可用才用 TickFlow");
        assertNull(KLineSourceRouter.choose(false, false, false).source());
    }

    @Test
    void forcedSourceOnlyWhenItselfUsable() {
        assertEquals(KLineSourceRouter.Source.TICKFLOW,
            KLineSourceRouter.force("tickflow", true, true, true).source());
        assertEquals(KLineSourceRouter.Source.EASTMONEY,
            KLineSourceRouter.force("EASTMONEY", true, true, true).source(), "大小写不敏感");
        assertNull(KLineSourceRouter.force("tickflow", true, true, false),
            "强制源自身不可用 → 回落自动路由");
        assertNull(KLineSourceRouter.force("bogus", true, true, true), "非法值忽略");
        assertNull(KLineSourceRouter.force("", true, true, true));
    }

    @Test
    void capabilityDeclarations() {
        assertTrue(KLineSourceRouter.supportsDeep("tencent"));
        assertTrue(KLineSourceRouter.supportsDeep("eastmoney"));
        assertFalse(KLineSourceRouter.supportsDeep("sina"), "新浪 ~500 根不能当深源");
        assertFalse(KLineSourceRouter.supportsDeep("hithink"), "同花顺 ~420 天不能当深源");
        assertTrue(KLineSourceRouter.supportsDeep("tickflow"));
        assertFalse(KLineSourceRouter.supportsBars("tickflow", 2001), "TickFlow 单次上限 2000");
        assertFalse(KLineSourceRouter.supportsBars("sina", 1_700), "深度不足 → 不允许兜底");
        assertTrue(KLineSourceRouter.supportsBars("eastmoney", 1_700));
        assertFalse(KLineSourceRouter.supportsDeep("unknown"));
    }

    @Test
    void beijingExchangeCapability() {
        // 腾讯北交所实测只回最新 1 根（2026-11-21 bj920021 请求 2019 起仍 1 根）→ 不是深源
        assertFalse(KLineSourceRouter.supportsMarket("tencent", "920021"));
        assertFalse(KLineSourceRouter.supportsMarket("tickflow", "920021"));
        assertFalse(KLineSourceRouter.supportsMarket("eastmoney", "920021"),
            "东财 secid m=0 理论支持但 2026-11-21 封禁期未实测 → 暂拒绝");
        assertTrue(KLineSourceRouter.supportsMarket("sina", "920021"), "新浪 bj 前缀可浅取");
        assertTrue(KLineSourceRouter.supportsMarket("tencent", "600519"));
        assertTrue(KLineSourceRouter.supportsMarket("eastmoney", "000001"));
        assertFalse(KLineSourceRouter.supportsMarket("unknown", "600519"));
    }
}
