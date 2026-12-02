package com.jujin.harness.backtest.engine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 回测期离线标记：进入后全线程可见，关闭后恢复。 */
class BacktestContextTest {

    @Test
    void offlineFlagIsProcessWideAndRestoredOnClose() {
        assertFalse(BacktestContext.offline());
        try (var ignored = BacktestContext.enter()) {
            assertTrue(BacktestContext.offline());
        }
        assertFalse(BacktestContext.offline());
    }

    @Test
    void nestedEnterKeepsFlagUntilLastClose() {
        try (var outer = BacktestContext.enter()) {
            try (var inner = BacktestContext.enter()) {
                assertTrue(BacktestContext.offline());
            }
            assertTrue(BacktestContext.offline(), "嵌套关闭一层仍处于回测期");
        }
        assertFalse(BacktestContext.offline());
    }
}
