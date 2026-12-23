package com.jujin.harness.factor.dsl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** FactorDslParams 参数校验契约：bool Number NaN/Infinity 直接调用不得转为 1.0。 */
class FactorDslParamsContractTest {

    @TempDir
    Path dir;

    private static final String BF =
        "factor bf { params: { b: bool = false; } value: if($b, close, volume); }";

    @Test
    void convertRejectsNonFiniteBoolNumbers() {
        var parsed = FactorDslParser.parse(BF);
        var check = FactorDslChecker.check(parsed);
        assertTrue(check.ok(), String.valueOf(check.errors()));

        for (double bad : List.of(Double.NaN, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY)) {
            var e = assertThrows(IllegalArgumentException.class, () ->
                FactorDslParams.convert(parsed, check.windowParams(), Map.of("b", bad)),
                "bool 参数 Number=" + bad + " 必须拒绝");
            assertTrue(e.getMessage().contains("有限数"), e.getMessage());
        }
        assertEquals(Map.of("b", 0.0), FactorDslParams.convert(parsed,
            check.windowParams(), Map.of("b", 0)));
        assertEquals(Map.of("b", 1.0), FactorDslParams.convert(parsed,
            check.windowParams(), Map.of("b", 1)));
        assertEquals(Map.of("b", 1.0), FactorDslParams.convert(parsed,
            check.windowParams(), Map.of("b", true)));
    }

    @Test
    void validateRejectsNonFiniteBoolNumbers() throws Exception {
        var registry = new FactorDslRegistry(dir.resolve("reg"));
        assertTrue(registry.createDraft("bf", "bf", "", BF, List.of(), "u").ok());
        assertTrue(registry.markValidated("bf", 1, "v").ok());
        var artifact = registry.resolve("custom:bf@1");

        for (double bad : List.of(Double.NaN, Double.POSITIVE_INFINITY)) {
            var e = assertThrows(IllegalArgumentException.class, () ->
                FactorDslParams.validate(artifact, Map.of("b", bad)));
            assertTrue(e.getMessage().contains("有限数"), e.getMessage());
        }
        assertEquals(Map.of("b", 1.0), FactorDslParams.validate(artifact, Map.of("b", 1)));
    }

    @Test
    void staticCheckRejectsOutOfRangeParameterDefault() {
        var parsed = FactorDslParser.parse(
            "factor bad_default { params: { w: int = 500 [1, 250]; } value: ts_mean(close, $w); }");
        var report = FactorDslChecker.check(parsed);
        assertFalse(report.ok());
        assertTrue(report.errors().stream().anyMatch(e -> "PARAM_OUT_OF_RANGE".equals(e.code())),
            report.errors().toString());
    }
}
