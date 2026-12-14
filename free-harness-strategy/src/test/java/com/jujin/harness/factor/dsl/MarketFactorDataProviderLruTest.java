package com.jujin.harness.factor.dsl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Provider 缓存有界：淘汰最久未用，不无限增长。 */
class MarketFactorDataProviderLruTest {

    @Test
    void lruBoundedAndAccessOrder() {
        var lru = new MarketFactorDataProvider.LruMap<String, Integer>(3);
        lru.put("a", 1);
        lru.put("b", 2);
        lru.put("c", 3);
        assertEquals(1, lru.get("a"));   // 访问 a → b 成为最久未用
        lru.put("d", 4);
        assertEquals(3, lru.size());
        assertNull(lru.get("b"), "最久未用条目应被淘汰");
        assertNotNull(lru.get("a"));
        assertNotNull(lru.get("c"));
        assertNotNull(lru.get("d"));
    }
}
