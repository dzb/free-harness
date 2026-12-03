package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.indicator.AiguAssessment;
import com.jujin.harness.market.indicator.AiguConfig;
import com.jujin.harness.market.indicator.AiguFramework;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.KLineStore;
import java.time.LocalDate;
import java.util.List;

/**
 * 艾古框架诊断能力 — 把 {@link AiguFramework} 的完整判定暴露给 agent。
 *
 * <p>只读工具：给一个代码（可选历史日期/预设），返回结论、基元、压力、箱体、波浪、
 * 仓位系数、离场信号，以及触发/否决/黄牌/空头镜像/观察项。与策略、BiasHunter 诊断
 * 共用同一个 {@link AiguAssessment}，不是另写一套指标。
 */
public final class AiguDiagnosisAbility implements Ability {

    private static final int MAX_DETAIL = 180;

    private final KLineStore klineStore;
    private final StockInfoIndex stockIndex;

    @Inject
    public AiguDiagnosisAbility(KLineStore klineStore, StockInfoIndex stockIndex) {
        this.klineStore = klineStore;
        this.stockIndex = stockIndex;
    }

    @Override public String id() { return "aigu-framework"; }

    @Override public String title() { return "艾古框架诊断"; }

    @Override public String whenToUse() {
        return "需要按艾古五公理/规则审视一只股票的量价结构时用：获利盘 P、上方筹码、箱体、波浪、"
            + "触发/否决/黄牌/空头镜像、仓位系数与离场信号。仅诊断，不是交易指令。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(ToolDef.builder("aigu_diagnose")
            .description("按艾古框架诊断一只 A 股：结论（建仓/观察/回避）、基元（P/上方筹码/量比/RSI/"
                + "52周位置/ATR）、最近上方 HVN、箱体、波浪、仓位系数、离场信号，以及触发/否决/"
                + "黄牌/空头镜像/观察项。默认 framework 预设；需要历史日期时传 asOf。")
            .param("code", "6 位股票代码")
            .param("asOf", "可选，YYYY-MM-DD；默认用本地最新交易日，不能晚于最新数据", false)
            .param("preset", "可选，framework|calibrated|calibrated-pressure|theory，默认 framework", false)
            .readOnly().timeoutMs(15_000)
            .executor(args -> diagnose(args))
            .build());
    }

    private String diagnose(JsonObject args) {
        String code = DataUtils.codeArg(args);
        if (code == null) return "code 参数缺失或非法（需要 6 位 A 股代码）";
        if (klineStore == null) return "K线存储不可用";

        String presetRaw = args.getString("preset");
        var config = configFor(presetRaw);
        if (config == null) return "preset 仅支持 calibrated|framework|theory（默认 framework）";

        LocalDate asOf;
        String rawDate = args.getString("asOf");
        if (rawDate != null && !rawDate.isBlank()) {
            try {
                asOf = LocalDate.parse(rawDate.trim());
            } catch (Exception e) {
                return "asOf 需为 YYYY-MM-DD";
            }
        } else {
            asOf = klineStore.latestDate(code, Market.CN, KLineStore.Period.DAILY)
                .orElse(TimeUtils.nowCn());
        }

        List<KLineBar> bars;
        try {
            bars = klineStore.query(code, Market.CN, KLineStore.Period.DAILY,
                asOf.minusDays(460), asOf.plusDays(1), KLineStore.ADJUST_QFQ);
        } catch (Exception e) {
            return code + " 读取日线失败: " + e.getMessage();
        }
        if (bars == null) bars = List.of();
        bars = bars.stream().filter(b -> !b.date().isAfter(asOf)).toList();
        String preset = presetRaw == null || presetRaw.isBlank()
            ? "framework" : presetRaw.trim().toLowerCase();
        if (bars.size() < 60) {
            return code + " 艾古框架诊断 @" + asOf + "（" + preset + " 预设）\n"
                + "数据不足: 本地日线仅 " + bars.size() + " 根（需要 ≥60）\n"
                + "source=kline_daily asOf=" + asOf + " bars=" + bars.size()
                + " degraded=true（先 data_status / 补采）";
        }
        AiguAssessment a = new AiguFramework(config).evaluate(bars);
        if (a.context() == null || !a.context().valid()) {
            return code + " 艾古框架诊断 @" + asOf + " 失败: " + a.summary()
                + "\nsource=kline_daily asOf=" + asOf + " bars=" + bars.size() + " degraded=true";
        }
        StockIdentity id = stockIndex != null ? stockIndex.getIdentity(code) : null;
        String name = id != null ? id.name() : code;
        return format(code, name, asOf, preset, a, bars.size());
    }

    /** 预设解析；未知返回 null（调用方给出错误，不静默换预设）。 */
    static AiguConfig configFor(String raw) {
        if (raw == null || raw.isBlank()) return AiguConfig.framework();
        return switch (raw.trim().toLowerCase()) {
            case "calibrated" -> AiguConfig.calibrated();
            case "framework" -> AiguConfig.framework();
            case "calibrated-pressure", "calibrated+pressure" -> AiguConfig.calibratedPressure();
            case "theory" -> AiguConfig.theory();
            default -> null;
        };
    }

    /** 纯格式化（包内可见，便于单测）。 */
    static String format(String code, String name, LocalDate asOf, String preset,
                         AiguAssessment a, int bars) {
        var c = a.context();
        var sb = new StringBuilder();
        sb.append(code).append(' ').append(name).append(" 艾古框架诊断 @").append(asOf)
            .append("（").append(preset).append(" 预设，日线 ").append(bars).append(" 根）\n");
        sb.append("结论: ").append(actionLabel(a.action())).append(" | ")
            .append(a.summary()).append('\n');
        sb.append("仓位系数: ").append(Math.round(a.positionScale() * 100)).append('%');
        if (a.exitSignal()) sb.append(" | 离场信号: ").append(clip(a.exitReason()));
        sb.append('\n');
        sb.append(("基元: P=%.0f%%(%s) | 上方筹码=%.0f%% | 下方获利=%.0f%% | 量比=%.2fx | RSI=%.0f"
                + " | 52周位置=%.0f%% | ATR=%.1f%%\n").formatted(
            c.profitRatio() * 100, c.profitRising() ? "升" : "降",
            c.pressure().overheadRatio() * 100, c.pressure().belowRatio() * 100,
            c.volRatio(), c.rsi(), c.pos52w() * 100, c.atrPct() * 100));
        var p = c.pressure();
        if (p.valid() && p.nearestHvnDistance() > 0) {
            sb.append("压力: 最近上方 HVN +%.1f%%（占 %.1f%%）\n"
                .formatted(p.nearestHvnDistance() * 100, p.nearestHvnShare() * 100));
        }
        if (c.box() != null) {
            sb.append("箱体: [%.2f, %.2f] 宽度 %.1f%%\n"
                .formatted(c.box().low(), c.box().high(), c.box().width() * 100));
        }
        var w = c.wave();
        sb.append("波浪: ").append(w == null || !w.clear() ? "数不清"
            : w.threeWaveDown() ? "三浪下跌末端"
            : w.threeWaveUp() ? "三浪上涨" : "清晰摆动").append('\n');
        appendSignals(sb, "⚡触发", a.triggers(), true);
        appendSignals(sb, "⛔否决", a.vetoes(), false);
        appendSignals(sb, "⚠黄牌", a.cautions(), false);
        appendSignals(sb, "⚠空头镜像", a.shortSignals(), false);
        if (!a.watchers().isEmpty()) {
            sb.append("观察: ").append(a.watchers().get(0).rule().label());
            if (a.watchers().size() > 1) sb.append(" 等 ").append(a.watchers().size()).append(" 项");
            sb.append('\n');
        }
        sb.append("source=kline_daily asOf=").append(asOf)
            .append(" bars=").append(bars).append(" degraded=false\n");
        return sb.toString();
    }

    private static void appendSignals(StringBuilder sb, String label,
                                      List<com.jujin.harness.market.indicator.AiguSignal> signals,
                                      boolean withConfidence) {
        for (var s : signals) {
            sb.append(label).append(": ").append(s.rule().label());
            if (withConfidence) sb.append(' ').append(Math.round(s.confidence())).append("/100");
            String detail = clip(s.detail());
            if (!detail.isBlank()) sb.append(" — ").append(detail);
            sb.append('\n');
        }
    }

    private static String actionLabel(AiguAssessment.Action action) {
        return switch (action) {
            case ENTER -> "建仓";
            case WATCH -> "观察";
            case AVOID -> "回避";
            case NONE -> "无结论";
        };
    }

    private static String clip(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').strip();
        return t.length() <= MAX_DETAIL ? t : t.substring(0, MAX_DETAIL) + "…";
    }
}
