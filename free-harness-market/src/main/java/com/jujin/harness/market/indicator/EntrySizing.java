package com.jujin.harness.market.indicator;

/**
 * 入场仓位档位 — 框架 {@code positionScale} 与策略最终仓位的**唯一档位来源**。
 *
 * <p>阈值（60/45）与倍率（1.0/0.7/0.5）只在这里定义，调用方不再各写一套 if/else：
 * <ul>
 *   <li>框架：{@code positionScale = scaleFor(assessment.confidence())}</li>
 *   <li>策略：{@code 首仓比例 × scaleFor(entryTimingScore)}（20cm 股再减半）</li>
 * </ul>
 *
 * <p><b>为什么有两个输入</b>：框架不知道策略侧的综合排名分（那是策略资产），
 * 所以框架档只反映"信号置信度"；策略的 ETS 混合了排名分与置信度，是最终下单依据。
 * 两者共用同一档位语义，避免阈值在两处漂移。Phase 2 若要让仓位直接跟随框架档，
 * 用 {@link #min(double, double)} 取更保守的一档，不要复制阈值。
 */
public final class EntrySizing {

    /** 高置信档下限。 */
    public static final double HIGH_SCORE = 60.0;
    /** 中置信档下限。 */
    public static final double MID_SCORE = 45.0;

    public static final double HIGH_SCALE = 1.0;
    public static final double MID_SCALE = 0.7;
    public static final double LOW_SCALE = 0.5;

    private EntrySizing() {}

    /** 按评分（信号置信度或 ETS）取仓位倍率。 */
    public static double scaleFor(double score) {
        if (score >= HIGH_SCORE) return HIGH_SCALE;
        if (score >= MID_SCORE) return MID_SCALE;
        return LOW_SCALE;
    }

    /** 两个倍率取更保守的一档（接入框架档位时用，避免双重分档）。 */
    public static double min(double a, double b) {
        return Math.min(a, b);
    }
}
