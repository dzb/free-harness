package com.jujin.harness.diagnosis.dag;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LlmNumberParserTest {
    @Test void parseInt_isLooseAndClamped() {
        assertEquals(75, LlmNumberParser.parseInt("75%", 50, 1, 100));
        assertEquals(86, LlmNumberParser.parseInt("85.5", 50, 1, 100));
        assertEquals(14, LlmNumberParser.parseInt("约13.5元", 50, 0, 100));
        assertEquals(0,  LlmNumberParser.parseInt("-5", 50, 0, 100));
        assertEquals(100, LlmNumberParser.parseInt("200", 50, 0, 100));
        assertEquals(50, LlmNumberParser.parseInt("高", 50, 1, 100), "无数值回默认");
        assertEquals(50, LlmNumberParser.parseInt(null, 50, 1, 100));
    }
    @Test void numbersIn_extractsRange() {
        var v = LlmNumberParser.numbersIn("12.50-13.00");
        assertEquals(2, v.size());
        assertEquals(12.5, v.get(0), 1e-9);
        assertEquals(13.0, v.get(1), 1e-9);
    }
}
