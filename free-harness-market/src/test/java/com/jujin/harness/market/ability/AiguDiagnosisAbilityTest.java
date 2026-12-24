package com.jujin.harness.market.ability;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.indicator.AiguConfig;
import com.jujin.harness.market.indicator.AiguFramework;
import com.jujin.harness.market.store.KLineStore;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AiguDiagnosisAbilityTest {

    private static List<KLineBar> series(int n) {
        var out = new ArrayList<KLineBar>(n);
        LocalDate d = LocalDate.of(2024, 1, 2);
        for (int i = 0; i < n; i++) {
            double close = 10 + 0.01 * i + Math.sin(i / 5.0) * 0.3;
            var c = BigDecimal.valueOf(close).setScale(2, RoundingMode.HALF_UP);
            var open = c.multiply(new BigDecimal("0.995")).setScale(2, RoundingMode.HALF_UP);
            var high = c.multiply(new BigDecimal("1.02")).setScale(2, RoundingMode.HALF_UP);
            var low = c.multiply(new BigDecimal("0.98")).setScale(2, RoundingMode.HALF_UP);
            long vol = 1_000_000L + i * 1_000L;
            out.add(new KLineStore.Bar(d, open, high, low, c, vol,
                c.multiply(BigDecimal.valueOf(vol)), KLineStore.ADJUST_QFQ));
            d = d.plusDays(1);
        }
        return out;
    }

    @Test
    void presetSelectionIsExplicit() {
        assertEquals(AiguConfig.framework().filters().shortMirror(),
            AiguDiagnosisAbility.configFor(null).filters().shortMirror(),
            "默认 framework 预设");
        assertEquals(AiguConfig.framework().filters().shortMirror(),
            AiguDiagnosisAbility.configFor("framework").filters().shortMirror());
        assertEquals(AiguConfig.calibrated().primitives().pressureLookback(),
            AiguDiagnosisAbility.configFor("calibrated").primitives().pressureLookback());
        var pressure = AiguDiagnosisAbility.configFor("calibrated-pressure");
        assertEquals(250, pressure.primitives().pressureLookback());
        assertEquals(AiguConfig.calibrated().filters(), pressure.filters(),
            "calibrated-pressure 只加抛压图，过滤开关必须与 calibrated 完全一致");
        assertEquals(AiguConfig.calibrated().rules(), pressure.rules());
        assertNull(AiguDiagnosisAbility.configFor("unknown"));
    }

    @Test
    void toolIsReadOnlyAndNamed() {
        var ability = new AiguDiagnosisAbility(null, null);
        assertTrue(ability.autoAllowHeavy("aigu_diagnose", true), "单股只读诊断不再逐次审批");
        var tool = ability.tools(Ability.Bindings.NONE).get(0);
        assertEquals("aigu_diagnose", tool.name());
        assertTrue(tool.readOnly());
    }

    @Test
    void formatCarriesUnifiedAssessmentEvidence() {
        var bars = series(260);
        var a = new AiguFramework(AiguConfig.framework()).evaluate(bars);
        String text = AiguDiagnosisAbility.format("600519", "贵州茅台",
            LocalDate.of(2024, 9, 17), "framework", a, bars.size());

        assertTrue(text.contains("600519 贵州茅台 艾古框架诊断"));
        assertTrue(text.contains("结论: "));
        assertTrue(text.contains("仓位系数: "));
        assertTrue(text.contains("基元: P="));
        assertTrue(text.contains("上方筹码="));
        assertTrue(text.contains("52周位置="));
        assertTrue(text.contains("source=kline_daily asOf=2024-09-17"));
        assertTrue(text.contains("degraded=false"));
    }
}
