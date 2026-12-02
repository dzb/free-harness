package com.jujin.harness.strategy;

import com.jujin.harness.backtest.engine.BacktestContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 回测期 FactorEngine 不得触发基本面补数（联网 + 写库）。 */
class FactorEngineOfflineTest {

    @Test
    void refreshDisabledDuringBacktestAndRestoredAfter() {
        assertTrue(FactorEngine.shouldRefreshFundamentals(), "正常评分允许补数");
        try (var ignored = BacktestContext.enter()) {
            assertFalse(FactorEngine.shouldRefreshFundamentals(), "回测期禁止补数");
        }
        assertTrue(FactorEngine.shouldRefreshFundamentals(), "回测结束恢复");
    }
}
