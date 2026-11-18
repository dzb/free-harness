package com.jujin.harness.backtest;
import com.jujin.harness.backtest.engine.KLineCacheManager;

import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.KLineBar;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * KLineCacheManager LRU 行为（审计 F-5：旧 CHM"最旧一半"注释与真实驱逐语义不符，
 * 实际驱逐任意条目、热数据被误杀）。现在：容量恒 ≤5000，驱逐最久未使用，get 刷新热度。
 */
class KLineCacheManagerTest {

    @Test void capacityBoundedAndEvictsLeastRecentlyUsed() {
        KLineCacheManager.clear();
        for (int i = 0; i < 5000; i++) {
            KLineCacheManager.put("STOCK" + i, List.of(dummyBar()));
        }
        assertEquals(5000, KLineCacheManager.size());

        KLineCacheManager.put("OVERFLOW", List.of(dummyBar()));
        assertEquals(5000, KLineCacheManager.size(), "容量硬上限 = 5000，逐条驱逐而非抖动式清半");
        assertNotNull(KLineCacheManager.get("OVERFLOW"));
        assertNull(KLineCacheManager.get("STOCK0"), "最久未使用的队首被驱逐");

        KLineCacheManager.clear();
    }

    @Test void getRefreshesRecency() {
        KLineCacheManager.clear();
        for (int i = 0; i < 5000; i++) {
            KLineCacheManager.put("S" + i, List.of(dummyBar()));
        }
        // 触碰最旧条目 → 它变热，下次驱逐应落在 S1
        assertNotNull(KLineCacheManager.get("S0"));
        KLineCacheManager.put("NEW", List.of(dummyBar()));
        assertNotNull(KLineCacheManager.get("S0"), "刚被 get 过的条目不得被驱逐（access-order 证据）");
        assertNull(KLineCacheManager.get("S1"), "未被触碰的次旧条目被驱逐");
        KLineCacheManager.clear();
    }

    @Test void testGetAndPut() {
        KLineCacheManager.clear();
        assertNull(KLineCacheManager.get("NONEXIST"));

        KLineCacheManager.put("AAPL", List.of(dummyBar()));
        assertNotNull(KLineCacheManager.get("AAPL"));

        KLineCacheManager.clear();
        assertEquals(0, KLineCacheManager.size());
    }

    private static KLineBar dummyBar() {
        return new KLineStore.Bar(LocalDate.of(2026, 1, 1),
            java.math.BigDecimal.TEN, java.math.BigDecimal.TEN,
            java.math.BigDecimal.TEN, java.math.BigDecimal.TEN, 1000L, java.math.BigDecimal.TEN);
    }
}
