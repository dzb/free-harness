package com.jujin.harness.backtest;

import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.data.KLineBar;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


class KLineCacheManagerTest {

    @Test void testEvictionAtCapacity() {
        KLineCacheManager.clear();
        // 填充 5000 条（达到上限）
        for (int i = 0; i < 5000; i++) {
            KLineCacheManager.put("STOCK" + i, List.of(dummyBar()));
        }
        assertEquals(5000, KLineCacheManager.size());

        // 再加一条，触发 maybeEvict 清除一半 → ~2500 条
        KLineCacheManager.put("OVERFLOW", List.of(dummyBar()));
        assertTrue(KLineCacheManager.size() < 4500, "应在超限后触发淘汰");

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
        return new KlineStore.Bar(LocalDate.of(2026, 1, 1),
            java.math.BigDecimal.TEN, java.math.BigDecimal.TEN,
            java.math.BigDecimal.TEN, java.math.BigDecimal.TEN, 1000L, java.math.BigDecimal.TEN);
    }
}
