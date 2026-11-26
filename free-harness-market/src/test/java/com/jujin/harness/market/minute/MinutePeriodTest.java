package com.jujin.harness.market.minute;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MinutePeriodTest {

    @Test
    void parsesCommonSpellings() {
        assertEquals(MinutePeriod.M1, MinutePeriod.parse("1m"));
        assertEquals(MinutePeriod.M5, MinutePeriod.parse("m5"));
        assertEquals(MinutePeriod.M15, MinutePeriod.parse("15M"));
        assertEquals(MinutePeriod.M30, MinutePeriod.parse("30"));
        assertEquals(MinutePeriod.M60, MinutePeriod.parse(" m60 "));
    }

    @Test
    void unknownOrBlankIsNull() {
        assertNull(MinutePeriod.parse(null));
        assertNull(MinutePeriod.parse(""));
        assertNull(MinutePeriod.parse("7m"));
        assertNull(MinutePeriod.parse("day"));
    }

    @Test
    void keysMatchTencentPeriods() {
        assertEquals("m1", MinutePeriod.M1.key());
        assertEquals("m60", MinutePeriod.M60.key());
    }
}
