package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** GoalValidation 默认关闭、边界与 JSON round-trip。 */
class GoalValidationTest {

    @Test
    void defaultIsDisabledTestPreset() {
        var v = GoalValidation.disabled();
        assertFalse(v.enabled());
        assertEquals(GoalValidation.Kind.TEST, v.kind());
        assertEquals(".", v.cwd());
        assertEquals(300, v.timeoutSeconds());
        assertEquals("", v.lastStatus());
    }

    @Test
    void timeoutBoundaries() {
        assertThrows(IllegalArgumentException.class, () -> new GoalValidation(
            true, GoalValidation.Kind.TEST, ".", 29, "", "", 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new GoalValidation(
            true, GoalValidation.Kind.TEST, ".", 601, "", "", 0, 0));
        new GoalValidation(true, GoalValidation.Kind.BUILD, ".", 30, "", "", 0, 0);
        new GoalValidation(true, GoalValidation.Kind.BUILD, ".", 600, "", "", 0, 0);
    }

    @Test
    void jsonRoundTripPreservesLastResult() {
        var v = new GoalValidation(true, GoalValidation.Kind.BUILD, "sub", 120,
            GoalValidation.STATUS_PASSED, "ok", 1_700_000_000_000L, 1234L);
        var parsed = GoalValidation.fromJson(
            JsonUtils.parseObject(JsonUtils.toJson(v.toMap())));
        assertEquals(v, parsed);
    }

    @Test
    void badDataFallsBackToDisabled() {
        assertFalse(GoalValidation.fromJson(JsonUtils.parseObject(
            "{\"enabled\":true,\"kind\":\"shell\",\"timeoutSeconds\":1}")).enabled());
        assertFalse(GoalValidation.fromJson(JsonUtils.parseObject(
            "{\"enabled\":true,\"timeoutSeconds\":9999}")).enabled());
        assertEquals(GoalValidation.disabled(), GoalValidation.fromJson(null));
    }

    @Test
    void withConfigKeepsLastResult() {
        var v = GoalValidation.disabled().withResult("failed", "boom", 10L, 20L)
            .withConfig(true, GoalValidation.Kind.BUILD, "svc", 60);
        assertTrue(v.enabled());
        assertEquals(GoalValidation.Kind.BUILD, v.kind());
        assertEquals("failed", v.lastStatus());
        assertEquals("boom", v.lastDetail());
        assertEquals(60, v.timeoutSeconds());
    }
}
