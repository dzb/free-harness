package com.jujin.harness.market;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TickerNormalizerTest {

    // ── CN (A-share) ──────────────────────────────────────
    @Test void pureCode()     { assertEquals("688017", TickerNormalizer.normalize("688017")); }
    @Test void shPrefix()     { assertEquals("600519", TickerNormalizer.normalize("SH600519")); }
    @Test void lowerPrefix()  { assertEquals("600519", TickerNormalizer.normalize("sh600519")); }
    @Test void dotSuffix()    { assertEquals("688017", TickerNormalizer.normalize("688017.SH")); }
    @Test void lowerDotSfx()  { assertEquals("688017", TickerNormalizer.normalize("688017.sh")); }
    @Test void szPrefix()     { assertEquals("000858", TickerNormalizer.normalize("SZ000858")); }

    @Test void marketPrefixSh() { assertEquals("sh", TickerNormalizer.marketPrefix("600519")); }
    @Test void marketPrefixSz() { assertEquals("sz", TickerNormalizer.marketPrefix("000858")); }
    @Test void marketPrefixBj() { assertEquals("bj", TickerNormalizer.marketPrefix("832000")); }
    // 审计 5.1：BJ 新段 920/43 与 SH-B 900 曾被两套 marketPrefix 判错
    @Test void marketPrefixBj920() { assertEquals("bj", TickerNormalizer.marketPrefix("920001")); }
    @Test void marketPrefixBj43()  { assertEquals("bj", TickerNormalizer.marketPrefix("430047")); }
    @Test void marketPrefixShB()   { assertEquals("sh", TickerNormalizer.marketPrefix("900901")); }
    @Test void marketPrefixSzB()   { assertEquals("sz", TickerNormalizer.marketPrefix("200011")); }
    @Test void qualified()    { assertEquals("sh600519", TickerNormalizer.qualified("600519")); }

    @Test void cn6digitStillCn(){ assertEquals("000001", TickerNormalizer.normalize("000001")); }

    // ── Edge cases ─────────────────────────────────────────
    @Test void blank()        { assertEquals("", TickerNormalizer.normalize("")); }
    @Test void cnTooShort()   { assertEquals("", TickerNormalizer.normalize("12345")); }
    // 多市场移除后：非 6 位代码一律视为无效，不再猜测市场
    @Test void usTickerRejected() { assertEquals("", TickerNormalizer.normalize("AAPL")); }
    @Test void hkCodeRejected()   { assertEquals("", TickerNormalizer.normalize("00700")); }
    @Test void detectAlwaysCn()   { assertEquals(Market.CN, Market.detect("AAPL"));
                                    assertEquals(Market.CN, Market.detect("00700")); }
}
