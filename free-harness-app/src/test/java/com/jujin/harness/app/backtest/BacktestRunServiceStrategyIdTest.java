package com.jujin.harness.app.backtest;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 插件 id 必须先于评分别名解析，否则 aigu2 会被静默跑成 aigu。 */
class BacktestRunServiceStrategyIdTest {

    private static final List<String> PLUGINS =
        List.of("momentum", "value", "garp", "aigu", "aigu2");

    @Test
    void exactPluginIdWins() {
        assertEquals("aigu2", BacktestRunService.canonicalStrategyId("aigu2", PLUGINS));
        assertEquals("aigu", BacktestRunService.canonicalStrategyId("aigu", PLUGINS));
    }

    @Test
    void aliasesStillFallBackToCanonicalProfile() {
        assertEquals("aigu", BacktestRunService.canonicalStrategyId("艾古", PLUGINS));
        assertEquals("momentum", BacktestRunService.canonicalStrategyId("trend", PLUGINS));
    }

    @Test
    void unknownIdFailsFastInsteadOfSilentlyRunningValue() {
        assertThrows(IllegalArgumentException.class,
            () -> BacktestRunService.canonicalStrategyId("unknown", PLUGINS),
            "未知策略 id 不得静默回落 VALUE");
    }
}
