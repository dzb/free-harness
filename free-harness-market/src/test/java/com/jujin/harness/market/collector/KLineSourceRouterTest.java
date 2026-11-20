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
        var r = KLineSourceRouter.choose(false, false);
        assertNull(r.source());
        assertFalse(r.usable());
        assertTrue(r.reason().contains("都不可用"), r.reason());
    }

    @Test
    void capabilityDeclarations() {
        assertTrue(KLineSourceRouter.supportsDeep("tencent"));
        assertTrue(KLineSourceRouter.supportsDeep("eastmoney"));
        assertFalse(KLineSourceRouter.supportsDeep("sina"), "新浪 ~500 根不能当深源");
        assertFalse(KLineSourceRouter.supportsDeep("hithink"), "同花顺 ~420 天不能当深源");
        assertFalse(KLineSourceRouter.supportsBars("sina", 1_700), "深度不足 → 不允许兜底");
        assertTrue(KLineSourceRouter.supportsBars("eastmoney", 1_700));
        assertFalse(KLineSourceRouter.supportsDeep("unknown"));
    }
}
