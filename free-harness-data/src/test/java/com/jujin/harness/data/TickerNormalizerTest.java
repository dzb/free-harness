package com.jujin.harness.data;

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

    // ── US ─────────────────────────────────────────────────
    @Test void usPlain()      { assertEquals("AAPL", TickerNormalizer.normalize("AAPL")); }
    @Test void usLower()      { assertEquals("TSLA", TickerNormalizer.normalize("tsla")); }
    @Test void usWithDot()    { assertEquals("BABA", TickerNormalizer.normalize("BABA.N")); }

    // ── HK ─────────────────────────────────────────────────
    @Test void hk5digit()     { assertEquals("00700", TickerNormalizer.normalize("00700")); }
    // 审计 5.3：裸 3-4 位 HK 码曾被判 CN 后清空
    @Test void hkBareShort()  { assertEquals("00700", TickerNormalizer.normalize("0700")); }
    @Test void hkBare3()      { assertEquals("00700", TickerNormalizer.normalize("700")); }
    // 审计 5.2：分级股 "BRK.B" 曾被截断成错代码 BRK
    @Test void usDottedClass(){ assertEquals("BRK-B", TickerNormalizer.normalize("BRK.B", Market.US)); }
    @Test void usSourceFormRoundTrip(){
        assertEquals("BRK.B", TickerNormalizer.toSourceUs(TickerNormalizer.normalize("BRK.B", Market.US)));
        assertEquals("AAPL", TickerNormalizer.toSourceUs("AAPL"));
    }
    @Test void cn6digitStillCn(){ assertEquals("000001", TickerNormalizer.normalize("000001")); }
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
