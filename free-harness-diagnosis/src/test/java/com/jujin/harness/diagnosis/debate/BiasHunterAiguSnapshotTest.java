package com.jujin.harness.diagnosis.debate;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.store.KLineStore;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * BiasHunter 诊断快照必须直接来自 {@code AiguFramework} 的 {@code AiguAssessment}，
 * 而不是自己手写量价/52 周/路线图判断 — 否则诊断与策略口径会各说各话。
 */
class BiasHunterAiguSnapshotTest {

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
    void emptyOrNullBarsYieldNoSection() {
        assertNull(BiasHunter.aiguSnapshot(null));
        assertNull(BiasHunter.aiguSnapshot(List.of()));
    }

    @Test
    void tooFewBarsExplainsInsteadOfGuessing() {
        String s = BiasHunter.aiguSnapshot(series(30));
        assertNotNull(s);
        assertTrue(s.contains("数据不足"), s);
        assertTrue(s.contains("30"), s);
    }

    @Test
    void snapshotComesFromAiguFrameworkAssessment() {
        String s = BiasHunter.aiguSnapshot(series(260));
        assertNotNull(s, "260 根 K 线应能得出框架结论");

        // 统一来源的标记：综合结论 + 基元 + 波浪，而不是旧的手写片段
        assertTrue(s.contains("艾古框架: "), s);
        assertTrue(s.contains("基元: P="), s);
        assertTrue(s.contains("上方筹码="), s);
        assertTrue(s.contains("52周位置="), s);
        assertTrue(s.contains("波浪: "), s);
        assertTrue(s.contains("仓位系数: "), s);
    }

    @Test
    void sectionsOnlyCarryFrameworkEvidenceLabels() {
        String s = BiasHunter.aiguSnapshot(series(260));
        assertNotNull(s);

        // 触发/否决/黄牌/空头镜像/观察 只能作为框架规则输出出现；
        // 文本里若出现旧的「路线图/量能分布」手写标题，说明回退发生了
        assertFalse(s.contains("量能分布"), s);
        assertFalse(s.contains("路线图"), s);

        for (String line : s.lines().toList()) {
            if (line.strip().startsWith("⚡触发:") || line.strip().startsWith("⛔否决:")
                    || line.strip().startsWith("⚠黄牌:") || line.strip().startsWith("⚠空头镜像:")) {
                assertTrue(line.contains("—"), "规则输出应带 detail: " + line);
            }
        }
    }
}
