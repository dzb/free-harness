package com.jujin.harness.factor.dsl;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 因子 DSL 文法/优先级/拒绝链式比较/注释/params/normalize/资源上限。 */
class FactorDslParserTest {

    private static final String OK = """
        # 注释
        factor my_factor {
            description: "测试";
            params: {
                window: int [5, 60];
                scale: float;
            }
            value: 0.4 * (-ts_std(return_1d, $window)) + not (close == open);
            normalize: zscore;
            min_history: 120;
            tags: ["a", "b"];
        }
        """;

    private static FactorAst.ParsedFactor parse(String src) {
        return FactorDslParser.parse(src);
    }

    private static void assertCode(String code, Runnable r) {
        var e = assertThrows(FactorAst.DslException.class, r::run);
        assertEquals(code, e.code, e.getMessage());
    }

    @Test
    void parsesMetadataParamsAndComments() {
        var f = parse(OK);
        assertEquals("my_factor", f.id());
        assertEquals("测试", f.description());
        assertEquals("zscore", f.normalize());
        assertEquals(120, f.minHistory());
        assertEquals(java.util.List.of("a", "b"), f.tags());
        assertTrue(f.value() instanceof FactorAst.Binary);
        assertEquals(2, f.params().size(), "params 声明必须被保留");
        assertEquals("int", f.params().get(0).type());
    }

    @Test
    void notBindsLooserThanEquality() {
        // not a == b 解析为 not (a == b)
        var f = parse("""
            factor f {
                value: not close == open;
            }
            """);
        var e = f.value();
        if (e instanceof FactorAst.Unary u) {
            assertEquals("not", u.op());
            assertEquals("==", ((FactorAst.Binary) u.operand()).op());
        } else {
            var b = (FactorAst.Binary) e;
            assertEquals("not", b.op());
            assertEquals("==", ((FactorAst.Binary) b.right()).op());
        }
    }

    @Test
    void documentedParamDefaultsAreParseable() {
        // 文档文法：window: int = 20 [5, 60];
        var f = parse("""
            factor f {
                params: { window: int = 20 [5, 60]; }
                value: close;
            }
            """);
        assertEquals(20.0, f.params().get(0).defaultValue());
    }

    @Test
    void chainedComparisonIsRejected() {
        assertCode("PARSE_ERROR", () -> parse("""
            factor f {
                value: close < open < volume;
            }
            """));
    }

    @Test
    void commentsBothStyles() {
        var f = parse("""
            // 行注释
            factor f {
                value: close;  # 尾注释
            }
            """);
        assertEquals("f", f.id());
        assertTrue(f.value() instanceof FactorAst.Field);
        assertEquals("close", ((FactorAst.Field) f.value()).name());
    }

    @Test
    void normalizeOnlyRankOrZscore() {
        assertCode("TYPE_ERROR", () -> parse("""
            factor f {
                value: close;
                normalize: none;
            }
            """));
    }

    @Test
    void duplicateValueAndMissingValueRejected() {
        assertCode("PARSE_ERROR", () -> parse("""
            factor f {
                value: close;
                value: open;
            }
            """));
        assertCode("PARSE_ERROR", () -> parse("""
            factor f {
                description: "x";
            }
            """));
    }

    @Test
    void resourceLimits() {
        assertCode("LIMIT_EXCEEDED", () -> parse("factor big {\n value: close;\n}"
            + " ".repeat(FactorDslParser.MAX_SOURCE_BYTES)));

        String deep = "factor f { value: " + "-".repeat(40) + "close; }";
        assertCode("LIMIT_EXCEEDED", () -> parse(deep));

        String many = "factor f { value: close + " + "close + ".repeat(300) + "close; }";
        assertCode("LIMIT_EXCEEDED", () -> parse(many));
    }

    @Test
    void deepNestingIsLimitNotStackOverflow() {
        String parens = "factor f { value: " + "(".repeat(5_000) + "close"
            + ")".repeat(5_000) + "; }";
        assertCode("LIMIT_EXCEEDED", () -> parse(parens));

        String calls = "factor f { value: " + "abs(".repeat(5_000) + "close"
            + ")".repeat(5_000) + "; }";
        assertCode("LIMIT_EXCEEDED", () -> parse(calls));
    }

    @Test
    void arityErrorsUseInvalidArgument() {
        for (String value : List.of("abs()", "clip(close)", "clip(close, 1)",
            "winsorize(close)", "is_null()", "if(true, close)")) {
            var f = parse("factor f { value: " + value + "; }");
            var report = FactorDslChecker.check(f);
            assertFalse(report.ok(), value);
            assertTrue(report.errors().stream().anyMatch(e ->
                    "INVALID_ARGUMENT".equals(e.code())),
                value + " → " + report.errors());
        }
    }

    @Test
    void boolParamCanGuardIf() {
        var f = parse("""
            factor f {
                params: { b: bool = false; }
                value: if($b, close, open);
            }
            """);
        assertTrue(FactorDslChecker.check(f).ok(),
            FactorDslChecker.check(f).errors().toString());
    }

    @Test
    void factorValueMustBeNumericAndIfBranchesMustAgree() {
        for (String value : List.of("close > open", "if(close > open, close, true)")) {
            var report = FactorDslChecker.check(parse("factor f { value: " + value + "; }"));
            assertFalse(report.ok(), value);
            assertTrue(report.errors().stream().anyMatch(e -> "TYPE_ERROR".equals(e.code())),
                value + " → " + report.errors());
        }
    }

    @Test
    void stringEscapesAndBadEscape() {
        var f = parse("""
            factor f {
                description: "a\\"b\\\\c\\n";
                value: close;
            }
            """);
        assertEquals("a\"b\\c\n", f.description());
        assertCode("PARSE_ERROR", () -> parse("""
            factor f { description: "\\q"; value: close; }
            """));
    }
}
