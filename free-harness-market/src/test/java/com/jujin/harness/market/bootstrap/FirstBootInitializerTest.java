package com.jujin.harness.market.bootstrap;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 首次自举判定单测 — 只测"该不该跑、跑哪几阶段"的纯判定逻辑。
 *
 * <p>真正的回填要拉全市场外部 API（小时级），不在单测里跑；这里钉住的是判据边界：
 * 空库必须触发、有数据必须不触发（防每次重启都全量回填）。</p>
 */
class FirstBootInitializerTest {

    // ── 判定边界（纯函数）──────────────────────────────────

    @Test
    void emptyDbTriggersAllFourPhases() {
        var phases = FirstBootInitializer.plan(0);
        assertEquals(java.util.Set.of("fundamentals", "news", "fundflow", "announcements"), phases);
    }

    @Test
    void thresholdBoundaryExact() {
        // 999 行 → 仍算空（阈值 1000）
        assertFalse(FirstBootInitializer.plan(999).isEmpty(), "低于阈值必须触发");
        // 1000 行 → 不触发（防每次重启都全量回填）
        assertTrue(FirstBootInitializer.plan(1000).isEmpty(), "达到阈值不得再触发");
    }

    @Test
    void populatedDbDoesNotRefill() {
        assertTrue(FirstBootInitializer.plan(140_000).isEmpty(),
            "已有 14 万行基本面的部署绝不能被自举重跑");
    }

    // ── 开关语义 ────────────────────────────────────────────

    @Test
    void skipSwitchIsHonored() {
        // 无容器构造（依赖为 null）时，skip 开关必须在触碰任何 store 之前短路返回
        System.setProperty("freeway.data.firstboot.skip", "true");
        try {
            var init = new FirstBootInitializer(null, null, null);
            assertEquals(java.util.Set.of(), init.initializeIfEmpty(),
                "skip=true 时必须空返回且不触碰依赖");
        } finally {
            System.clearProperty("freeway.data.firstboot.skip");
        }
    }

    @Test
    void skipSwitchDefaultsOff() {
        assertFalse(Boolean.getBoolean("freeway.data.firstboot.skip"),
            "缺省必须不跳过（发布包依赖它自举）");
    }

    @Test
    void firstRunGateDefersBeforeTouchingBackfill() {
        // 首启未完成（/setup 快速模式待跑）时必须让路，且在触碰 backfill 之前短路——
        // 否则全市场自举会占住单飞回填，用户点「开始准备」永远 409（2026-11-19 实测）
        com.jujin.harness.market.collector.FirstRunGate.setPending(true);
        try {
            var init = new FirstBootInitializer(null, null, null);
            assertEquals(java.util.Set.of(), init.initializeIfEmpty(),
                "首启未完成时必须空返回且不触碰依赖");
        } finally {
            com.jujin.harness.market.collector.FirstRunGate.setPending(false);
        }
    }
}
