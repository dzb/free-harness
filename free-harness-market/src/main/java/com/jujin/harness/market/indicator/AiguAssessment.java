package com.jujin.harness.market.indicator;

import com.jujin.harness.market.indicator.AiguSignal.AiguRule;

import java.util.List;

/**
 * 艾古框架的一次完整判定 — 基元 + 信号 + 否决 + 结论。
 *
 * <p>调用方（策略/评分/诊断）只看本对象，不再各自拼规则：
 * <ul>
 *   <li>{@link #action()} — 对**新开仓**的结论</li>
 *   <li>{@link #triggers()} / {@link #watchers()} — 触发与仅观察的买入信号</li>
 *   <li>{@link #vetoes()} / {@link #shortSignals()} — 否决与空头镜像</li>
 *   <li>{@link #exitSignal()} — 持仓是否应当日离场（受配置开关控制）</li>
 * </ul>
 */
public record AiguAssessment(
    AiguContext context,
    List<AiguSignal> triggers,
    List<AiguSignal> watchers,
    List<AiguSignal> vetoes,
    List<AiguSignal> cautions,
    List<AiguSignal> shortSignals,
    Action action,
    double confidence,
    double positionScale,
    boolean exitSignal,
    String exitReason,
    String summary
) {

    public enum Action { ENTER, WATCH, AVOID, NONE }

    public static AiguAssessment empty(String reason) {
        return new AiguAssessment(AiguContext.empty(), List.of(), List.of(), List.of(),
            List.of(), List.of(), Action.NONE, 0, 0, false, "", reason);
    }

    /** 是否有可入场的触发（否决优先，命中否决时恒为 false）。 */
    public boolean triggered() { return action == Action.ENTER; }

    public boolean vetoed() { return !vetoes.isEmpty() || !shortSignals.isEmpty(); }

    /** 入场时机评分：无触发或被否决 → 0。 */
    public double entryTimingScore() { return triggered() ? confidence : 0; }

    /** 置信度最高的触发信号。 */
    public AiguSignal bestTrigger() {
        AiguSignal best = null;
        for (var s : triggers) if (best == null || s.confidence() > best.confidence()) best = s;
        return best;
    }

    public boolean hasRule(AiguRule rule) {
        for (var s : triggers) if (s.rule() == rule) return true;
        for (var s : watchers) if (s.rule() == rule) return true;
        return false;
    }

    /** 软性风险（黄牌）的合计扣分，0-30。 */
    public double cautionPenalty() { return Math.min(30, cautions.size() * 10.0); }

    /** 某条规则的最高置信度（触发/观察/否决都算），未命中返回 0。 */
    public double confidenceOf(AiguRule rule) {
        double max = 0;
        for (var s : triggers) if (s.rule() == rule) max = Math.max(max, s.confidence());
        for (var s : watchers) if (s.rule() == rule) max = Math.max(max, s.confidence());
        for (var s : vetoes) if (s.rule() == rule) max = Math.max(max, s.confidence());
        for (var s : shortSignals) if (s.rule() == rule) max = Math.max(max, s.confidence());
        return max;
    }

    public boolean hasVeto(AiguRule rule) {
        for (var s : vetoes) if (s.rule() == rule) return true;
        for (var s : shortSignals) if (s.rule() == rule) return true;
        return false;
    }

    /** 复盘/日志用的单行摘要。 */
    public String describe() {
        if (action == Action.AVOID) {
            var v = vetoes.isEmpty() ? shortSignals.get(0) : vetoes.get(0);
            return "否决:" + v.rule().label();
        }
        if (action == Action.ENTER) {
            var b = bestTrigger();
            return b == null ? "触发" : b.rule().label();
        }
        if (action == Action.WATCH) {
            return "观察:" + watchers.get(0).rule().label();
        }
        return "无信号";
    }
}
