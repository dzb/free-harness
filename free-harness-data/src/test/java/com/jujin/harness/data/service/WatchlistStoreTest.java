package com.jujin.harness.data.service;

import com.jujin.harness.data.Market;
import java.util.LinkedHashSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 自选清单存储：首次默认种子；显式清空必须保持为空（审计 B1②：删空必复活）。 */
class WatchlistStoreTest {

    @TempDir
    java.nio.file.Path tmp;
    private WatchlistStore store;

    @BeforeEach
    void setUp() {
        store = new WatchlistStore(tmp);
    }

    @Test
    void firstLoadSeedsDefaults() {
        var stocks = store.load(Market.CN);
        assertFalse(stocks.isEmpty(), "无文件时播种默认自选");
    }

    @Test
    void explicitEmptyIsRespected() {
        store.save(Market.CN, new LinkedHashSet<>(java.util.List.of("600519")));
        assertEquals(1, store.load(Market.CN).size());
        store.save(Market.CN, new LinkedHashSet<>());   // 显式清空（前端删掉最后一只）
        assertTrue(store.load(Market.CN).isEmpty(), "清空后不得回退默认种子");
    }
}
