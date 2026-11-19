package com.jujin.harness.market.collector;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 首启让路闸：默认不影响既有行为，可由 app 层开关。 */
class FirstRunGateTest {

    @AfterEach
    void reset() {
        FirstRunGate.setPending(false);
    }

    @Test
    void defaultsToNotPending() {
        assertFalse(FirstRunGate.pending(), "未设置时不得影响单模块运行/测试");
    }

    @Test
    void toggles() {
        FirstRunGate.setPending(true);
        assertTrue(FirstRunGate.pending());
        FirstRunGate.setPending(false);
        assertFalse(FirstRunGate.pending());
    }
}
