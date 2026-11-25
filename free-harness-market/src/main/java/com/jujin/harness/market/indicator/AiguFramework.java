package com.jujin.harness.market.indicator;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.indicator.AiguAssessment.Action;
import com.jujin.harness.market.indicator.AiguSignal.AiguRule;
import com.jujin.harness.market.indicator.AiguSignal.AiguSide;

import java.util.ArrayList;
import java.util.List;

/**
 * 艾古量化框架 — 把"公理 → 基元 → 规则 → 过滤 → 结论"串成唯一判定入口。
 *
 * <pre>
 *   基元（AiguContext：P/箱体/量比/RSI/抛压地图/波浪）
 *        ↓
 *   买入规则 R1-R8 + 空头镜像
 *        ↓
 *   否决/过滤（R1、空头逆击、出货日、加速赶顶、上方抛压）
 *        ↓
 *   AiguAssessment（ENTER/WATCH/AVOID + 置信度 + 是否离场）
 * </pre>
 *
 * <p><b>状态无关</b>：本类不读持仓、不读账户、不读市况；同样的 bars 永远得到同样的
 * assessment。持仓语义（是否退出）由调用方用 {@link AiguAssessment#exitSignal()} 决定。
 *
 * <p><b>与旧实现的关系</b>：`AiguConfig.calibrated()` 下逐规则复刻
 * {@link AiguSignalDetector} 的既有阈值与启用集合，保证重构可回归对比。
 */
public final class AiguFramework {

    private final AiguConfig config;

    public AiguFramework(AiguConfig config) {
        this.config = config != null ? config : AiguConfig.calibrated();
    }

    public AiguConfig config() { return config; }

    /** 判定最后一根K线。 */
    public AiguAssessment evaluate(List<? extends KLineBar> bars) {
        if (bars == null || bars.size() < config.filters().minBars()) {
            return AiguAssessment.empty("数据不足（需要 ≥" + config.filters().minBars() + " 根）");
        }
        var ctx = AiguContext.compute(bars, config.primitives());
        if (!ctx.valid()) return AiguAssessment.empty("上下文无效");

        int last = ctx.index();
        var triggers = new ArrayList<AiguSignal>();
        var watchers = new ArrayList<AiguSignal>();
        var vetoes = new ArrayList<AiguSignal>();
        var cautions = new ArrayList<AiguSignal>();
        var shorts = new ArrayList<AiguSignal>();

        // ── 买入规则（R2 优先，与旧触发链一致）──
        AiguSignal r2 = AiguRules.r2(bars, ctx, config);
        AiguSignal r4 = r2 == null ? AiguRules.r4(bars, ctx, config) : null;
        AiguSignal r8 = r2 == null && r4 == null ? AiguRules.r8(bars, ctx, config) : null;
        if (r2 != null) triggers.add(r2);
        if (r4 != null) triggers.add(r4);
        if (r8 != null) triggers.add(r8);

        // ── 原文其余规则：默认只观察；配置打开后才允许独立触发 ──
        addOrWatch(triggers, watchers, AiguRules.r3(bars, ctx, config), AiguRule.R3_SHAKEOUT_DONE);
        var r5 = AiguRules.r5(bars, ctx, config);
        var r6 = AiguRules.r6(bars, ctx, config);
        var r7 = AiguRules.r7(bars, ctx, config);
        addOrWatch(triggers, watchers, r6, AiguRule.R6_IPO_PATTERN);
        addOrWatch(triggers, watchers, r7, AiguRule.R7_STRONG_BULL);

        // R5 三浪末端单独不买：只有与 R2/R8 逆击同时出现才作为加强项
        if (r5 != null) {
            watchers.add(r5);
            if (!triggers.isEmpty()) {
                var base = triggers.get(0);
                double boosted = Math.min(100, base.confidence() + 8);
                triggers.set(0, new AiguSignal(base.rule(), base.side(), boosted,
                    base.barIndex(), base.detail() + " + R5三浪末端"));
            }
        }

        // 当前最强触发（软/硬判定都按它分级：强标准形态允许带黄牌入场，
        // 弱残余信号则一票否决——"宁可放空"针对的是模棱两可的形态）
        double bestTrigger = 0;
        for (var s : triggers) bestTrigger = Math.max(bestTrigger, s.confidence());

        // ── 硬否决：优先级高于一切触发 ──
        if (config.filters().bearishStrikeVeto()) add(vetoes, AiguRules.bearishStrike(bars, ctx));
        if (config.filters().distributionVeto()) add(vetoes, AiguRules.distributionDay(bars, ctx));
        add(vetoes, AiguRules.r1(bars, ctx, config));

        // ── Phase 1 黄牌-only 消融：风险只扣置信度/仓位，永不否决 ──
        if (config.filters().cautionOnly()) {
            add(cautions, AiguRules.accelTop(bars, ctx));
            add(cautions, AiguRules.shortExhaustion(bars, ctx, config));
            add(cautions, overheadPressure(ctx, config, last));
        } else {
            // ── 黄牌（软风险）：强触发下只降置信度/仓位，不直接否决 ──
            if (config.filters().accelTopVeto()) {
                var accel = AiguRules.accelTop(bars, ctx);
                if (accel != null) {
                    if (bestTrigger < 45) vetoes.add(accel); else cautions.add(accel);
                }
            }

            // ── 空头镜像：反转/双顶硬否决；多头耗尽在强触发下降级为黄牌 ──
            if (config.filters().shortMirror()) {
                add(shorts, AiguRules.shortReversal(bars, ctx, config));
                add(shorts, AiguRules.shortDoubleTop(bars, ctx, config));
                var exhaust = AiguRules.shortExhaustion(bars, ctx, config);
                if (exhaust != null) {
                    if (bestTrigger < 45) shorts.add(exhaust); else cautions.add(exhaust);
                }
            }

            // ── 路线侦察：Phase 2 弱市档只记黄牌；否则弱触发否决/强触发降档 ──
            if (config.filters().overheadCautionOnly()) {
                add(cautions, overheadPressure(ctx, config, last));
            } else if (config.filters().overheadVeto()) {
                var pressure = overheadPressure(ctx, config, last);
                if (pressure != null) {
                    if (bestTrigger < 45) vetoes.add(pressure); else cautions.add(pressure);
                }
            }
        }

        // ── 结论 ──
        Action action;
        if (!vetoes.isEmpty() || !shorts.isEmpty()) action = Action.AVOID;
        else if (!triggers.isEmpty()) action = Action.ENTER;
        else if (!watchers.isEmpty()) action = Action.WATCH;
        else action = Action.NONE;

        double confidence = 0;
        if (action == Action.ENTER) {
            double raw = 0;
            for (var s : triggers) raw = Math.max(raw, s.confidence());
            confidence = Math.max(0, raw - Math.min(30, cautions.size() * 10.0));
        }
        double scale = EntrySizing.scaleFor(confidence);

        boolean exit = false;
        String exitReason = "";
        if (config.filters().exitOnVeto() && !vetoes.isEmpty()) {
            exit = true;
            exitReason = vetoes.get(0).rule().label();
        } else if (config.filters().exitOnShort() && !shorts.isEmpty()) {
            exit = true;
            exitReason = shorts.get(0).rule().label();
        }

        return new AiguAssessment(ctx, List.copyOf(triggers), List.copyOf(watchers),
            List.copyOf(vetoes), List.copyOf(cautions), List.copyOf(shorts),
            action, confidence, scale, exit, exitReason,
            summary(action, triggers, watchers, vetoes, cautions, shorts, ctx, confidence));
    }

    // ── 内部 ──

    private void addOrWatch(List<AiguSignal> triggers, List<AiguSignal> watchers,
                            AiguSignal signal, AiguRule rule) {
        if (signal == null) return;
        if (config.triggerEnabled(rule)) triggers.add(signal);
        else watchers.add(signal);
    }

    private static void add(List<AiguSignal> list, AiguSignal signal) {
        if (signal != null) list.add(signal);
    }

    /** 上方近处套牢盘信号；未命中返回 null（硬否决与黄牌共用同一口径）。 */
    private static AiguSignal overheadPressure(AiguContext ctx, AiguConfig config, int last) {
        var f = config.filters();
        if (!ctx.overheadNear(f.overheadNearPct(), f.overheadShareMin())) return null;
        double share = ctx.pressure().nearestHvnShare();
        double dist = ctx.pressure().nearestHvnDistance();
        double conf = 55 + Math.min(25, share * 300)
            + Math.min(20, (f.overheadNearPct() - dist) / f.overheadNearPct() * 40);
        return new AiguSignal(AiguRule.OVERHEAD_PRESSURE, AiguSide.BEAR,
            Math.min(100, conf), last,
            "上方 " + pct(dist) + " 处有 HVN（占总量 " + pct(share) + "）");
    }

    private static String summary(Action action, List<AiguSignal> triggers,
                                  List<AiguSignal> watchers, List<AiguSignal> vetoes,
                                  List<AiguSignal> cautions, List<AiguSignal> shorts,
                                  AiguContext ctx, double conf) {
        var sb = new StringBuilder(action.name());
        if (action == Action.ENTER && !triggers.isEmpty()) {
            var best = triggers.get(0);
            for (var s : triggers) if (s.confidence() > best.confidence()) best = s;
            sb.append(" ").append(best.rule().label()).append(" ").append(Math.round(conf));
            if (!cautions.isEmpty()) {
                sb.append(" ⚠").append(cautions.size()).append("项风险");
            }
        } else if (action == Action.AVOID) {
            var v = !vetoes.isEmpty() ? vetoes.get(0) : shorts.get(0);
            sb.append(" ").append(v.rule().label());
            if (!vetoes.isEmpty()) sb.append(" | 否决 ").append(vetoes.size());
        } else if (action == Action.WATCH) {
            sb.append(" ").append(watchers.get(0).rule().label());
        }
        sb.append(" | P=").append(Math.round(ctx.profitRatio() * 100)).append("%");
        if (ctx.pressure().valid()) {
            sb.append(" 上方筹码=").append(Math.round(ctx.pressure().overheadRatio() * 100)).append("%");
        }
        return sb.toString();
    }

    private static String pct(double v) { return String.format("%.1f%%", v * 100); }
}
