package com.jujin.freeway.agent.data;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TickerNormalizerTest {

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

    @Test void blank()        { assertEquals("", TickerNormalizer.normalize("")); }
    @Test void tooShort()     { assertEquals("", TickerNormalizer.normalize("12345")); }
}
