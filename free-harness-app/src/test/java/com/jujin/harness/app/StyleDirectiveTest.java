package com.jujin.harness.app;

import com.jujin.harness.diagnosis.prompt.StyleDirectives;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


/**
 * The pipeline must actually reinterpret its analysis per investment philosophy.
 *
 * <p>Regression origin: only the fundamentals analyst consulted the style; the
 * other six produced byte-identical prompts under value/momentum/garp/quant, so
 * switching style changed nothing downstream.
 */
class StyleDirectiveTest {

    private static final List<String> STYLES = List.of("value", "momentum", "garp", "quant");

    @Test
    void everyStyleGetsADistinctAnalystLens() {
        var lenses = STYLES.stream().map(StyleDirectives::analystLens).toList();
        assertEquals(STYLES.size(), lenses.stream().distinct().count(),
            "each philosophy must yield a distinct analyst lens");
        for (String lens : lenses) {
            assertTrue(lens.contains("必答"), "lens must state mandatory questions: " + lens);
            assertFalse(lens.isBlank());
        }
    }

    @Test
    void unknownStyleFallsBackToValueRatherThanBlank() {
        String fallback = StyleDirectives.analystLens("does-not-exist");
        assertEquals(StyleDirectives.analystLens("value"), fallback);
        // null / blank must also be safe
        assertEquals(StyleDirectives.analystLens("value"), StyleDirectives.analystLens(null));
        assertEquals(StyleDirectives.analystLens("value"), StyleDirectives.analystLens("  "));
    }

    @Test
    void styleAliasesResolveToTheSameLens() {
        // "growth" is documented as an alias of garp; "trend" of momentum.
        assertEquals(StyleDirectives.analystLens("garp"), StyleDirectives.analystLens("growth"));
        assertEquals(StyleDirectives.analystLens("momentum"), StyleDirectives.analystLens("trend"));
    }

    @Test
    void argumentDisciplineDemandsNumbersAndFalsification() {
        String d = StyleDirectives.argumentDiscipline();
        assertTrue(d.contains("具体数值"), "must require concrete numbers");
        assertTrue(d.contains("可证伪"), "must require a falsification signal");
    }

    @Test
    void evidenceDimensionsDifferPerStyle() {
        assertEquals(STYLES.size(),
            STYLES.stream().map(StyleDirectives::evidenceDimensions).distinct().count());
    }

    /**
     * HOLD must be a style-conditional tier, not a global default. A momentum/quant
     * mandate is "lean action"; letting the PM retreat to HOLD there contradicts the
     * philosophy and collapses the 5-tier scale into BUY/HOLD.
     */
    @Test
    void holdAvailabilityIsStyleConditional() {
        assertFalse(StyleDirectives.holdIsAvailable("momentum"), "momentum must not permit HOLD as a tier");
        assertFalse(StyleDirectives.holdIsAvailable("quant"), "quant must not permit HOLD as a tier");
        assertTrue(StyleDirectives.holdIsAvailable("value"));
        assertTrue(StyleDirectives.holdIsAvailable("garp"));
        // unknown styles fall back to value semantics
        assertTrue(StyleDirectives.holdIsAvailable("nonsense"));
    }

    @Test
    void holdPolicyDiffersPerStyleAndForbidsRetreat() {
        assertEquals(STYLES.size(),
            STYLES.stream().map(StyleDirectives::holdPolicy).distinct().count(),
            "each philosophy needs its own HOLD stance");
        // value/garp permit HOLD but demand justification
        assertTrue(StyleDirectives.holdPolicy("value").contains("必须辩护"));
        assertTrue(StyleDirectives.holdPolicy("garp").contains("PEG"), "garp's HOLD bar is PEG-driven");
        // momentum/quant must not offer HOLD as an escape hatch
        assertTrue(StyleDirectives.holdPolicy("momentum").contains("不得"));
        assertTrue(StyleDirectives.holdPolicy("quant").contains("方向"));
    }
}
