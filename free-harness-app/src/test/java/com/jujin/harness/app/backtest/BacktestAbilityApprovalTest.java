package com.jujin.harness.app.backtest;

import com.jujin.harness.agent.ability.Ability;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 计算 job 免审；真正的高成本网格标定仍保留 alwaysAsk 硬闸。 */
class BacktestAbilityApprovalTest {

    @Test
    void computeJobsAreAutoAllowedButCalibrationGridStaysHardAsk() {
        var a = new BacktestAbility(null, null, null, Path.of("."));
        assertTrue(a.autoAllow("submit_backtest", false));
        assertTrue(a.autoAllowHeavy("submit_backtest", false));
        assertTrue(a.autoAllow("propose_experiment", false));
        assertTrue(a.autoAllow("save_calibration", false));
        assertFalse(a.autoAllow("submit_calibration", false));
        assertFalse(a.autoAllowHeavy("submit_calibration", false));
        var calibration = a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("submit_calibration")).findFirst().orElseThrow();
        assertTrue(calibration.alwaysAsk(), "大规模网格标定仍逐次确认");
    }
}
