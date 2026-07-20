package com.jujin.agent.data;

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
    @Test void qualified()    { assertEquals("sh600519", TickerNormalizer.qualified("600519")); }

    // ── US ─────────────────────────────────────────────────
    @Test void usPlain()      { assertEquals("AAPL", TickerNormalizer.normalize("AAPL")); }
    @Test void usLower()      { assertEquals("TSLA", TickerNormalizer.normalize("tsla")); }
    @Test void usWithDot()    { assertEquals("BABA", TickerNormalizer.normalize("BABA.N")); }

    // ── HK ─────────────────────────────────────────────────
    @Test void hk5digit()     { assertEquals("00700", TickerNormalizer.normalize("00700")); }
    @Test void hkShortYahoo() { assertEquals("00700", TickerNormalizer.normalize("0700.HK")); }
    @Test void hkShortYahoo2(){ assertEquals("09988", TickerNormalizer.normalize("9988.HK")); }
    @Test void hkPrefix()     { assertEquals("00700", TickerNormalizer.normalize("HK00700")); }

    // ── Market detection ───────────────────────────────────
    @Test void detectCN()     { assertEquals(Market.CN, Market.detect("600519")); }
    @Test void detectUS()     { assertEquals(Market.US, Market.detect("AAPL")); }
    @Test void detectHK()     { assertEquals(Market.HK, Market.detect("00700")); }
    @Test void detectHKDot()  { assertEquals(Market.HK, Market.detect("0700.HK")); }

    // ── Cross-market helpers ───────────────────────────────
    @Test void toYahooUS()    { assertEquals("AAPL", TickerNormalizer.toYahoo("AAPL", Market.US)); }
    @Test void toYahooHK()    { assertEquals("700.HK", TickerNormalizer.toYahoo("00700", Market.HK)); }

    // ── Edge cases ─────────────────────────────────────────
    @Test void blank()        { assertEquals("", TickerNormalizer.normalize("")); }
    @Test void cnTooShort()   { assertEquals("", TickerNormalizer.normalize("12345")); }
}
