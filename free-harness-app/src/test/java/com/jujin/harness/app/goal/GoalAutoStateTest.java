package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 自动策略：默认值、校验范围、派生与 JSON 往返。 */
class GoalAutoStateTest {

    private static final long NOW = 1_700_000_000_000L;

    @Test
    void defaultsAreDisabledWithDocumentedBudgets() {
        var state = GoalAutoState.disabled();
        assertFalse(state.enabled());
        assertEquals(5 * 60_000L, state.intervalMs());
        assertEquals(10, state.maxRounds());
        assertEquals(2 * 60 * 60_000L, state.maxDurationMs());
        assertEquals(3, state.maxConsecutiveErrors());
        assertEquals(3, state.maxStagnantRounds());
        assertEquals(GoalAutoState.STATUS_NEVER, state.lastStatus());
    }

    @Test
    void enabledNowStartsFreshBudgetAndRunsImmediately() {
        var enabled = GoalAutoState.disabled().enabledNow(NOW, 7L);
        assertTrue(enabled.enabled());
        assertEquals(NOW, enabled.startedAt());
        assertEquals(NOW, enabled.nextRunAt());
        assertEquals(NOW + enabled.maxDurationMs(), enabled.deadlineAt());
        assertEquals(0, enabled.roundsUsed());
        assertEquals(7L, enabled.lastGoalVersion());
    }

    @Test
    void stoppedClearsNextRunButKeepsCounters() {
        var state = new GoalAutoState(true, 60_000, 5, 3, 0, NOW, 0, NOW + 1, NOW,
            2, 4, 1, 2, 9L, GoalAutoState.STATUS_FAILED, "boom");
        var stopped = state.stopped(NOW + 10);
        assertFalse(stopped.enabled());
        assertEquals(0, stopped.nextRunAt());
        assertEquals(3, stopped.roundsUsed());
        assertEquals(2, stopped.consecutiveErrors());
        assertEquals("boom", stopped.lastError());
    }

    @Test
    void withPolicyKeepsEnabledStateAndRecomputesDeadline() {
        var state = GoalAutoState.disabled().enabledNow(NOW, 1L);
        var tuned = state.withPolicy(10 * 60_000L, 4, 30 * 60_000L, NOW + 1_000);
        assertTrue(tuned.enabled());
        assertEquals(10 * 60_000L, tuned.intervalMs());
        assertEquals(4, tuned.maxRounds());
        assertEquals(NOW + 30 * 60_000L, tuned.deadlineAt(), "deadline 从 startedAt 重算");
        assertEquals(state.nextRunAt(), tuned.nextRunAt(), "策略调整不动下次时间");
        assertTrue(tuned.durationExhausted(NOW + 30 * 60_000L));
    }

    @Test
    void validatesRanges() {
        assertThrows(IllegalArgumentException.class, () -> state(0, 10, 0));
        assertThrows(IllegalArgumentException.class, () -> state(1441 * 60_000L, 10, 0));
        assertThrows(IllegalArgumentException.class, () -> state(60_000, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> state(60_000, 101, 0));
        assertThrows(IllegalArgumentException.class, () -> state(60_000, 10, -1));
        assertThrows(IllegalArgumentException.class,
            () -> state(60_000, 10, (GoalAutoState.MAX_DURATION_MINUTES + 1) * 60_000L));
        assertThrows(IllegalArgumentException.class, () -> new GoalAutoState(false,
            60_000, 10, -1, 0, 0, 0, 0, 0, 0, 3, 0, 3, 0, "never", ""));
        assertThrows(IllegalArgumentException.class, () -> new GoalAutoState(false,
            60_000, 10, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3, 0, "never", ""));
    }

    @Test
    void jsonRoundTripAndTolerantParsing() {
        var state = GoalAutoState.disabled().enabledNow(NOW, 3L);
        var parsed = GoalAutoState.fromJson(
            JsonUtils.parseObject(JsonUtils.toJson(state.toMap())));
        assertNotNull(parsed);
        assertEquals(state, parsed);

        assertNull(GoalAutoState.fromJson(null));
        var missing = GoalAutoState.fromJson(JsonUtils.parseObject("{\"enabled\":true}"));
        assertNotNull(missing);
        assertEquals(GoalAutoState.DEFAULT_INTERVAL_MS, missing.intervalMs());
        assertNull(GoalAutoState.fromJson(JsonUtils.parseObject(
            "{\"enabled\":true,\"intervalMs\":1}")), "越界值解析失败，由调用方回落默认");
    }

    private static GoalAutoState state(long intervalMs, int maxRounds, long maxDurationMs) {
        return new GoalAutoState(false, intervalMs, maxRounds, 0, maxDurationMs, 0, 0, 0, 0,
            0, 3, 0, 3, 0, "never", "");
    }
}
