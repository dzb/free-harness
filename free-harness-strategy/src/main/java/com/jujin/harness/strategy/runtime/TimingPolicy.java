package com.jujin.harness.strategy.runtime;

/**
 * 择时哲学 — 应对层, 按风格分化。
 *
 * <p>DIRECTIONAL(动量跟趋势) / CONTRARIAN(价值逆向) / NEUTRAL(GARP保底仓) /
 * TREND_AWARE(动量趋势研判, 弱势空仓)。
 * 每策略的具体哲学由该策略自己的 params 构造, 本类型仅提供客观换算。
 */
public record TimingPolicy(
    TimingMode mode,
    double[] directionalBands,   // DIRECTIONAL/NEUTRAL: {t5,t3,t1, minSlot}
    double   contrarianDeepBear, // CONTRARIAN: 60日回撤>此值=深熊开仓窗口 默认0.25
    double   contrarianMild,     // 轻度回撤阈值 默认0.15
    int[]    contrarianSlots     // {常态, 轻度, 深熊} 目标仓位 默认 {3,4,5}
) {

    public enum TimingMode { DIRECTIONAL, CONTRARIAN, NEUTRAL, TREND_AWARE }

    /** 由市场状态分 + 60日回撤深度 → 目标持仓数。 */
    public int targetCount(double timingScore, double drawdownDepth) {
        return switch (mode) {
            // DIRECTIONAL: 4档+保底1只。75→5, 60→3, 40→1, else→1(永不空仓)
            case DIRECTIONAL -> {
                int[] targets = {5, 3, 1, 1};
                for (int i = 0; i < directionalBands.length && i < targets.length; i++) {
                    if (timingScore >= directionalBands[i]) yield targets[i];
                }
                yield 1; // 永不空仓
            }
            // TREND_AWARE: 趋势强势满仓,弱势空仓。65→5, 50→3, 40→1, else→0
            case TREND_AWARE -> {
                int[] targets = {5, 3, 1, 0};
                for (int i = 0; i < directionalBands.length && i < targets.length; i++) {
                    if (timingScore >= directionalBands[i]) yield targets[i];
                }
                yield 0; // 弱趋势→空仓等待
            }
            case NEUTRAL     -> slotFor(timingScore, 65, 35, 20, 3, 3);  // GARP: ≥3只分散
            case CONTRARIAN  -> {
                // 逆向: 回撤越深→越多; 常态不下于3
                if (drawdownDepth > contrarianDeepBear) yield contrarianSlots[2]; // 深熊5
                if (drawdownDepth > contrarianMild)    yield contrarianSlots[1]; // 轻度4
                yield contrarianSlots[0];                                            // 常态3
            }
        };
    }

    private static int slotFor(double score, double t5, double t3, double t1,
                                int t1Slot, int floor) {
        if (score >= t5) return 5;
        if (score >= t3) return 3;
        if (score >= t1) return t1Slot;
        return floor;
    }
}