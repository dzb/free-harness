package com.jujin.harness.app.boot;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 首启预置自选（docs/first-run.md §4）：默认、配置覆盖、非法/未知过滤与回退。 */
class DefaultWatchlistTest {

    @Test
    void defaultsWhenNoOverride() {
        var codes = DefaultWatchlist.resolve(null, Set.of());
        assertEquals(10, codes.size());
        assertEquals("600519", codes.get(0));
        assertEquals("600900", codes.get(9));
    }

    @Test
    void overrideParsesDedupesAndFilters() {
        var codes = DefaultWatchlist.resolve(
            " 600519, 000001 ,600519,bad,12345,688981 ",
            Set.of("600519", "000001", "688981"));
        assertEquals(java.util.List.of("600519", "000001", "688981"), codes);
    }

    @Test
    void unknownCodesDroppedWhenIndexKnown() {
        var codes = DefaultWatchlist.resolve("600519,999999", Set.of("600519"));
        assertEquals(java.util.List.of("600519"), codes);
    }

    @Test
    void allInvalidOverrideFallsBackToDefaults() {
        var codes = DefaultWatchlist.resolve("not-a-code", Set.of());
        assertEquals(10, codes.size(), "配置打错不应导致首启无股可选");
    }

    @Test
    void fallbackAlsoObeysKnownIndex() {
        var codes = DefaultWatchlist.resolve("999999", Set.of("600519", "600036"));
        assertEquals(java.util.List.of("600519", "600036"), codes);
    }
}
