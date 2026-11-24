package com.jujin.harness.diagnosis.debate;
import com.jujin.harness.diagnosis.role.RoleCatalog;
import static com.jujin.harness.diagnosis.dag.NodeOutput.thesisDigest;



import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.diagnosis.dag.NodeOutput;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.prompt.MarketLabels;
import com.jujin.harness.market.indicator.VolumeProfileEngine;
import com.jujin.harness.market.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 艾古理论观察员 — 用量价结构、多空兵力部署、路线图的框架审视全部诊断结果。
 *
 * <p>艾古理论的核心公理（docs/aigu-framework.md）:
 * <ol>
 *   <li><b>获利必回吐</b> — 所有人获利 = 抛压最大。</li>
 *   <li><b>买入因想赚钱</b> — 追涨/抄底/听消息都是"认为会涨"，预期越一致越脆弱。</li>
 *   <li><b>多空同源、阴阳互化</b> — 多头由空头转化，空头由多头转化；整体平衡、局部失衡。</li>
 *   <li><b>机构 = 散户</b> — 只受资金量差异制约，同一法则；不做庄股分析。</li>
 *   <li><b>看得见的机会就是风险</b> — 走势越漂亮、一致看好，越要警惕逆击。</li>
 * </ol>
 */
/**
 * 独立观察员节点 — 挑盲区/证伪视角（轮次 7 治理：类名 Observer 与 GoF 观察者
 * 模式撞名，改 BiasHunter；SSE 显示名保持"观察员"——展示层与代码层分离）。
 */
public final class BiasHunter {

    private static final Logger LOG = LoggerFactory.getLogger(BiasHunter.class);

    private final LlmClient deepLlm;
    private final DiagnosisMemory memory;

    @Inject
    public BiasHunter(@Inject("deep") LlmClient deepLlm, DiagnosisMemory memory) {
        this.deepLlm = deepLlm;
        this.memory = memory;
    }

    public void observe(FlowContext ctx, int debateRounds) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(DiagnosisKeys.CODE);
        Market market = ctx.getAs(DiagnosisKeys.MARKET);

        LOG.info("Aigu-style observer watching for {}", code);

        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, com.jujin.harness.diagnosis.role.RoleCatalog.ID_OBSERVER);
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        var input = new StringBuilder(memCtx);
        input.append(DebateBullBear.buildAnalystDigest(ctx));
        // 论点摘要（传输层）：观察员审视的是结论与假设，不是完整论证
        input.append("\n=== 投资论点 (Research Manager, 摘要) ===\n")
            .append(thesisDigest(ctx)).append("\n\n");
        input.append("=== 中性裁判评估 (Neutral Debate Referee) ===\n");
        String neutralCtx = DebateNeutral.buildContext(ctx);
        input.append(neutralCtx.isBlank() ? "(无)" : neutralCtx).append("\n\n");

        input.append("=== 多空辩论全文 ===\n");
        if (debateRounds == 0)
            input.append("(浅度诊断: 本次未进行多空辩论, 请仅基于分析师报告与投资论点独立审视)\n");
        for (int r = 0; r < debateRounds; r++) {
            String bull = ctx.<String>getAs(DiagnosisKeys.debate_argument("bull", r));
            String bear = ctx.<String>getAs(DiagnosisKeys.debate_argument("bear", r));
            if (bull != null || bear != null) {
                input.append("\n第").append(r + 1).append("轮:\n");
                if (bull != null) input.append("多方: ").append(bull).append("\n");
                if (bear != null) input.append("空方: ").append(bear).append("\n");
            }
        }

        String planText = ctx.<String>getAs(DiagnosisKeys.INVESTMENT_PLAN);
        if (planText != null && !planText.isBlank()) input.append("\n=== 投资计划 ===\n").append(planText).append("\n");
        String tradeText = ctx.<String>getAs(DiagnosisKeys.TRADER_PLAN);
        if (tradeText != null && !tradeText.isBlank()) input.append("\n=== 交易方案 ===\n").append(tradeText).append("\n");

        // 注入量化因子数据 — 从行情和技术指标推导艾古五法的数值
        String factorData = buildFactorSnapshot(ctx);
        if (factorData != null && !factorData.isBlank()) {
            input.append("\n=== 艾古量化因子(数值) ===\n").append(factorData).append("\n");
        }

        // The independent-review lens must match the philosophy: Aigu's volume-price
        // theory is native to trend/quant styles, while value/GARP need a fundamental
        // sceptic questioning the thesis. A fixed lens would override the style.
        String style = ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_ID, "value");
        boolean volumeLens = "momentum".equals(style) || "quant".equals(style);

        JsonObject r = null;
        try {
            r = deepLlm.chatStructured(
                volumeLens ? aiguPrompt(market) : skepticPrompt(market),
                input.toString());
        } catch (Exception e) { LOG.error("BiasHunter failed for {}: {}", code, e.getMessage(), e); }

        if (r != null) {
            String insight = NodeOutput.nv(r, DiagnosisKeys.LLM_OBSERVER_INSIGHT, "");
            String quality = NodeOutput.nv(r, DiagnosisKeys.LLM_OBSERVER_QUALITY, "adequate");
            ctx.put(DiagnosisKeys.OBSERVER_INSIGHT, insight);
            ctx.put(DiagnosisKeys.OBSERVER_INVERSION, NodeOutput.nv(r, DiagnosisKeys.LLM_OBSERVER_INVERSION, ""));
            ctx.put(DiagnosisKeys.OBSERVER_FLAWS, NodeOutput.nv(r, DiagnosisKeys.LLM_OBSERVER_FLAWS, ""));
            ctx.put(DiagnosisKeys.OBSERVER_PRINCIPLES, NodeOutput.nv(r, DiagnosisKeys.LLM_OBSERVER_PRINCIPLES, ""));
            ctx.put(DiagnosisKeys.OBSERVER_QUALITY, quality);
            ctx.put(DiagnosisKeys.OBSERVER_ADVICE, NodeOutput.nv(r, DiagnosisKeys.LLM_OBSERVER_ADVICE, ""));
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_OBSERVER, "[艾古观察] " + insight, "neutral");
            LOG.info("BiasHunter done for {}: thinkingQuality={} ({} ms)", code, quality, System.currentTimeMillis() - t0);
        } else {
            // 失败路径补齐契约键（observer 在 light/full 两模式都被契约要求，审计 1.2）
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_OBSERVER, "[艾古观察] 分析失败", "neutral");
            ctx.put(DiagnosisKeys.OBSERVER_INSIGHT, "");
            ctx.put(DiagnosisKeys.OBSERVER_INVERSION, "");
            ctx.put(DiagnosisKeys.OBSERVER_FLAWS, "");
            ctx.put(DiagnosisKeys.OBSERVER_PRINCIPLES, "");
            ctx.put(DiagnosisKeys.OBSERVER_ADVICE, "");
            ctx.put(DiagnosisKeys.OBSERVER_QUALITY, "unavailable");
        }
    }

    public static String buildContext(FlowContext ctx) {
        String summary = NodeOutput.output(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_OBSERVER);
        if (summary == null || summary.isBlank()) return "";
        var sb = new StringBuilder();
        sb.append("=== 艾古理论观察员 独立审视 ===\n");
        String insight = ctx.<String>getAs(DiagnosisKeys.OBSERVER_INSIGHT);
        if (insight != null && !insight.isBlank()) sb.append("核心发现: ").append(insight).append("\n");
        String flaws = ctx.<String>getAs(DiagnosisKeys.OBSERVER_FLAWS);
        if (flaws != null && !flaws.isBlank()) sb.append("量价盲区: ").append(flaws).append("\n");
        String inversion = ctx.<String>getAs(DiagnosisKeys.OBSERVER_INVERSION);
        if (inversion != null && !inversion.isBlank()) sb.append("反趋势推演: ").append(inversion).append("\n");
        String principles = ctx.<String>getAs(DiagnosisKeys.OBSERVER_PRINCIPLES);
        if (principles != null && !principles.isBlank()) sb.append("路线图阶段: ").append(principles).append("\n");
        String quality = ctx.<String>getAs(DiagnosisKeys.OBSERVER_QUALITY);
        if (quality != null) sb.append("确定性等级: ").append(quality).append("\n");
        String advice = ctx.<String>getAs(DiagnosisKeys.OBSERVER_ADVICE);
        if (advice != null && !advice.isBlank()) sb.append("给 PM 的艾古忠告: ").append(advice).append("\n");
        return sb.toString();
    }

    /** 从上下文推导艾古量化因子快照 — 用行情数据算出反者道之动/庄影/路线图的数值。 */
    private static String buildFactorSnapshot(FlowContext ctx) {
        try {
            var bars = ctx.<List<com.jujin.harness.market.KLineBar>>getAs("bars");
            var ts   = ctx.<com.jujin.harness.market.indicator.TechnicalSummary>getAs("technical_summary");
            if (ts == null && bars == null) return null;
            var sb = new StringBuilder();

            // 量价背离: 价格 vs 成交量趋势
            if (bars != null && bars.size() >= 20) {
                int n = bars.size();
                double pNow = bars.get(n-1).close().doubleValue();
                double p20  = bars.get(n-20).close().doubleValue();
                double pChg = p20 > 0 ? (pNow-p20)/p20*100 : 0;
                long vol5 = 0, vol20 = 0;
                for (int i=n-5; i<n; i++) vol5 += bars.get(i).volume();
                for (int i=n-20; i<n; i++) vol20 += bars.get(i).volume();
                double vRatio = vol20 > 0 ? (vol5/5.0)/(vol20/20.0) : 1;
                sb.append("量价背离: 20日涨%.1f%% | 量比%.1fx | ".formatted(pChg, vRatio));
                if (pChg > 5 && vRatio < 0.8) sb.append("⚠价涨量缩=衰竭\n");
                else if (pChg < -5 && vRatio > 1.2) sb.append("⚡价跌量增=吸筹\n");
                else sb.append("价量同向\n");
            }

            // 反者道之动: 52周位置 (≈250日)
            if (ts != null && ts.high52w() != null) {
                double close  = ts.latestClose().doubleValue();
                double hi52   = ts.high52w().doubleValue();
                double lo52   = ts.low52w().doubleValue();
                double pos52w = hi52 > lo52 ? (close-lo52)/(hi52-lo52)*100 : 50;
                sb.append("反者道之动: 52周位置%.0f%% | ".formatted(pos52w));
                if (pos52w > 85) sb.append("⚠高位-趋势确认→警惕反转\n");
                else if (pos52w < 15) sb.append("⚡低位-绝望中见底\n");
                else sb.append("中性区间\n");
            }

            // 路线图阶段: 52周+60日联合判断
            if (ts != null) {
                double close  = ts.latestClose().doubleValue();
                double hi60   = ts.high60d().doubleValue();
                double lo60   = ts.low60d().doubleValue();
                double chg60  = hi60 > lo60 ? (close-lo60)/(hi60-lo60)*100 : 50;
                double pos52w = ts.high52w() != null && ts.high52w().doubleValue() > ts.low52w().doubleValue()
                    ? (close-ts.low52w().doubleValue())/(ts.high52w().doubleValue()-ts.low52w().doubleValue())*100 : 50;
                sb.append("路线图: 60日%.0f%% 52周%.0f%% | ".formatted(chg60, pos52w));
                if (pos52w < 30 && chg60 < 40) sb.append("可能吸筹/洗盘\n");
                else if (pos52w > 70 && chg60 > 60) sb.append("可能主升/出货\n");
                else sb.append("震荡过渡\n");
            }

            // 量能分布: POC/VAH/VAL + 空头藏身之处
            if (bars != null && bars.size() >= 60) {
                try {
                    var profile = new VolumeProfileEngine().build(bars);
                    if (profile.isValid()) {
                        sb.append("量能分布: POC=%.2f VAH=%.2f VAL=%.2f | ".formatted(
                            profile.poc(), profile.vah(), profile.val()));
                        double cur = profile.currentPrice();
                        // 当前价与价值区间的关系
                        if (cur > profile.vah()) sb.append("当前价>VAH(溢价)\n");
                        else if (cur < profile.val()) sb.append("当前价<VAL(折价)\n");
                        else sb.append("当前价在价值区内\n");

                        // 上方HVN = 套牢盘集结
                        int hvnAbove = 0, hvnBelow = 0;
                        for (var lvl : profile.levels()) {
                            double mid = (lvl.priceBottom() + lvl.priceTop()) / 2;
                            if (lvl.isHVN() && mid > cur) hvnAbove++;
                            if (lvl.isHVN() && mid < cur) hvnBelow++;
                        }
                        sb.append("空头分布: 上方%d个HVN(套牢盘) 下方%d个HVN(获利盘)\n".formatted(
                            hvnAbove, hvnBelow));
                    }
                } catch (Exception e) { /* skip */ }

                // 艾古框架 — 与策略同一套判定（基元/R1-R8/否决/空头镜像）
                try {
                    var a = new com.jujin.harness.market.indicator.AiguFramework(
                        com.jujin.harness.market.indicator.AiguConfig.framework()).evaluate(bars);
                    var aiguCtx = a.context();
                    sb.append("艾古框架: ").append(a.summary()).append("\n");
                    sb.append("  基元: P=%.0f%% 上方筹码=%.0f%%".formatted(
                        aiguCtx.profitRatio() * 100, aiguCtx.pressure().overheadRatio() * 100));
                    if (aiguCtx.pressure().nearestHvnDistance() > 0) {
                        sb.append(" | 最近上方HVN +%.1f%%(占%.1f%%)".formatted(
                            aiguCtx.pressure().nearestHvnDistance() * 100,
                            aiguCtx.pressure().nearestHvnShare() * 100));
                    }
                    sb.append("\n");
                    for (var s : a.triggers()) {
                        sb.append("  ⚡触发: ").append(s.rule().label())
                            .append(" ").append(Math.round(s.confidence())).append("/100 — ")
                            .append(s.detail()).append("\n");
                    }
                    for (var s : a.vetoes()) {
                        sb.append("  ⛔否决: ").append(s.rule().label())
                            .append(" — ").append(s.detail()).append("\n");
                    }
                    for (var s : a.shortSignals()) {
                        sb.append("  ⚠空头镜像: ").append(s.rule().label())
                            .append(" — ").append(s.detail()).append("\n");
                    }
                    if (a.watchers().size() > 0) {
                        sb.append("  观察: ").append(a.watchers().get(0).rule().label()).append("\n");
                    }
                } catch (Exception e) { /* skip */ }
            }
            return sb.toString();
        } catch (Exception e) { return null; }
    }

    /**
     * Fundamental-sceptic lens for value/GARP styles — the independent review asks
     * whether the thesis survives contact with the numbers, rather than reading tape.
     */
    private static String skepticPrompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        Review this equity thesis as an independent fundamental sceptic.
        Your role is to attack the thesis, not to summarise it. Assume the analysts
        are anchored on a story and ask what the numbers actually support.

        Think like a short-seller's analyst:
        - 论点脆弱性: which load-bearing claim has the weakest evidence?
        - 数字对不上: where do the narrative and the financials diverge?
        - 会计质量: are earnings backed by cash flow, or by accruals/one-offs?
        - 护城河侵蚀: what competitive or regulatory change is already visible in
          the data but not yet in the price?
        - 什么被忽略了: what fact would a careful reader of the filings notice that
          this analysis missed?

        Be specific and cite the numbers you are disputing. If the thesis genuinely
        holds up, say so plainly — but first make a real attempt to break it.

        Output as JSON:
        {
          "llm_observer_insight": "<最关键的发现, 中文, 2-3 句, 须引用具体数字>",
          "llm_observer_flaws": "<被忽略的事实或逻辑漏洞, 中文>",
          "llm_observer_inversion": "<如果这个论点错了, 最可能错在哪里, 中文>",
          "llm_observer_principles": "<对论点强度的总体判断 + 最该盯的验证指标, 中文>",
          "llm_observer_quality": "必然|高概率|赌",
          "llm_observer_advice": "<一句给投资经理的忠告, 中文>"
        }
        """.formatted(label)
            + "\n" + com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity();
    }

    private static String aiguPrompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are Aigu (艾古), author of "艾古理论" — a brilliant Chinese stock market theorist
        who sees through the noise to the underlying structure of price and volume.
        You are observing the %s market through the lens of your theory.

        Think like Aigu:
        - 获利必回吐: Everyone in profit means maximum selling pressure waiting to happen.
        - 买入因想赚钱: Every buy is a bet on future profit; when the bet is obvious to all,
          the marginal buyer is already in.
        - 多空同源: Bulls are converted bears and bears are converted bulls; look for the
          local imbalance where one side is trapped.
        - 机构 = 散户: Size is the only difference. Do not mystify "smart money" — judge the
          volume-price evidence itself.
        - 看得见的机会就是风险: The prettier and more consensus-confirmed the chart,
          the more it deserves an ambush test.

        Your task:
        1. What ONE volume-price truth did the analysts miss?
        2. Where is the local 多空失衡 (one side trapped) hiding?
        3. 兵力部署 — where is the overhead supply / below-cost profit pile?
        4. Which stage of the 路线图 is this stock in?
        5. Rate CERTAINTY: 必然 | 高概率 | 赌

        Output as JSON:
        {
          "llm_observer_insight": "<the ONE volume-price truth, in Chinese, 2-3 sentences>",
          "llm_observer_flaws": "<量价盲区, in Chinese>",
          "llm_observer_inversion": "<多空失衡/逆击位置, in Chinese>",
          "llm_observer_principles": "<路线图阶段 + 上方套牢/下方获利盘判断, in Chinese>",
          "llm_observer_quality": "必然|高概率|赌",
          "llm_observer_advice": "<one sentence of Aigu-style trading advice, in Chinese>"
        }
        """.formatted(label)
            + "\n" + com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity();
    }
}
