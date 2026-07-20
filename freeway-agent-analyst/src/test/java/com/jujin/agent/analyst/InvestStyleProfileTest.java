package com.jujin.agent.analyst;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link InvestStyleProfile#of(String)} 别名解析与回退。
 *
 * <p>诊断引擎以此值选择分析模版与仓位上限,解析必须严格正确。
 */
class InvestStyleProfileTest {

    @Test
    void of_byCanonicalId() {
        assertEquals("momentum", InvestStyleProfile.of("momentum").id());
        assertEquals("value", InvestStyleProfile.of("value").id());
        assertEquals("garp", InvestStyleProfile.of("garp").id());
        assertEquals("quant", InvestStyleProfile.of("quant").id());
    }

    @Test
    void of_aliasTrendToMomentum() {
        assertEquals("momentum", InvestStyleProfile.of("trend").id());
    }

    @Test
    void of_aliasGrowthToGarp() {
        assertEquals("garp", InvestStyleProfile.of("growth").id());
        assertEquals("garp", InvestStyleProfile.of("garp").id());
    }

    @Test
    void of_aliasValueContrarian() {
        assertEquals("value", InvestStyleProfile.of("valuecontrarian").id());
    }

    @Test
    void of_aliasQuantitative() {
        assertEquals("quant", InvestStyleProfile.of("quantitative").id());
    }

    @Test
    void of_caseInsensitive() {
        assertEquals("momentum", InvestStyleProfile.of("MOMENTUM").id());
        assertEquals("value", InvestStyleProfile.of("VALUE").id());
        assertEquals("garp", InvestStyleProfile.of("Garp").id());
        assertEquals("momentum", InvestStyleProfile.of("Trend").id());
    }

    @Test
    void of_nullAndBlankFallbackToValue() {
        assertEquals("value", InvestStyleProfile.of(null).id());
        assertEquals("value", InvestStyleProfile.of("").id());
        assertEquals("value", InvestStyleProfile.of("  ").id());
    }

    @Test
    void of_unknownFallbackToValue() {
        assertEquals("value", InvestStyleProfile.of("nonexistent").id());
    }

    @Test
    void factoryDefaults() {
        assertNotNull(InvestStyleProfile.defaultProfile());
        assertEquals("value", InvestStyleProfile.defaultProfile().id());
    }

    /** LlmClientFake 证明端口边界可测。 */
    @Test
    void llmClientFake_returnsFixedResponse() throws Exception {
        var fake = LlmClientFake.of("{\"decision\":\"BUY\",\"position\":\"80\"}");
        var result = fake.chatStructured("prompt", "msg");
        assertEquals("BUY", result.getString("decision"));
        assertEquals("80", result.getString("position"));
    }
}
