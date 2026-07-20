package com.jujin.agent.analyst.debate;

import com.jujin.agent.analyst.DiagnosisMemory;
import com.jujin.agent.analyst.KEY;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.analyst.MarketLabels;
import com.jujin.agent.analyst.NodeOutput;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 艾古理论观察员 — 用量价背离、反趋势、庄影识别的框架审视全部诊断结果。
 *
 * <p>艾古理论的核心命题:
 * <ol>
 *   <li><b>反者道之动</b> — 趋势一旦形成确认，往往即将转势。</li>
 *   <li><b>量价背离</b> — 价涨量缩 = 衰竭，价跌量增 = 吸筹。</li>
 *   <li><b>庄的法则</b> — "有庄不见头，无庄不见底"。</li>
 *   <li><b>确定性追求</b> — 没有确定性的交易就是赌博。</li>
 *   <li><b>路线图</b> — 一切大牛股都有必经的轨迹。</li>
 * </ol>
 */
public final class Observer {

    private static final Logger LOG = LoggerFactory.getLogger(Observer.class);

    private final LlmClient deepLlm;
    private final DiagnosisMemory memory;

    @Inject
    public Observer(@Inject("deep") LlmClient deepLlm, DiagnosisMemory memory) {
        this.deepLlm = deepLlm;
        this.memory = memory;
    }

    public void observe(FlowContext ctx, int debateRounds) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);

        LOG.info("Aigu-style observer watching for {}", code);

        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, "observer");
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        var input = new StringBuilder(memCtx);
        input.append(DebateBullBear.buildAnalystReportContext(ctx));
        input.append("\n=== 投资论点 (Research Manager) ===\n")
            .append(ctx.<String>getAs(KEY.THESIS)).append("\n\n");
        input.append("=== 中性裁判评估 (Neutral Debate Referee) ===\n");
        String neutralCtx = DebateNeutral.buildContext(ctx);
        input.append(neutralCtx.isBlank() ? "(无)" : neutralCtx).append("\n\n");

        input.append("=== 多空辩论全文 ===\n");
        for (int r = 0; r < debateRounds; r++) {
            String bull = ctx.<String>getAs(KEY.debate_argument("bull", r));
            String bear = ctx.<String>getAs(KEY.debate_argument("bear", r));
            if (bull != null || bear != null) {
                input.append("\n第").append(r + 1).append("轮:\n");
                if (bull != null) input.append("多方: ").append(bull).append("\n");
                if (bear != null) input.append("空方: ").append(bear).append("\n");
            }
        }

        String planText = ctx.<String>getAs(KEY.INVESTMENT_PLAN);
        if (planText != null && !planText.isBlank()) input.append("\n=== 投资计划 ===\n").append(planText).append("\n");
        String tradeText = ctx.<String>getAs(KEY.TRADER_PLAN);
        if (tradeText != null && !tradeText.isBlank()) input.append("\n=== 交易方案 ===\n").append(tradeText).append("\n");

        // 注入量化因子数据 — 从行情和技术指标推导艾古五法的数值
        String factorData = ctx.<String>getAs(KEY.AIGU_FACTOR_DATA);
        if (factorData == null || factorData.isBlank()) {
            factorData = buildFactorSnapshot(ctx);
        }
        if (factorData != null && !factorData.isBlank()) {
            input.append("\n=== 艾古量化因子(数值) ===\n").append(factorData).append("\n");
        }

        JsonObject r = null;
        try { r = deepLlm.chatStructured(aiguPrompt(market), input.toString()); }
        catch (Exception e) { LOG.error("Observer failed for {}: {}", code, e.getMessage(), e); }

        if (r != null) {
            String insight = NodeOutput.nv(r, KEY.LLM_OBSERVER_INSIGHT, "");
            String quality = NodeOutput.nv(r, KEY.LLM_OBSERVER_QUALITY, "adequate");
            ctx.put(KEY.OBSERVER_INSIGHT, insight);
            ctx.put(KEY.OBSERVER_INVERSION, NodeOutput.nv(r, KEY.LLM_OBSERVER_INVERSION, ""));
            ctx.put(KEY.OBSERVER_FLAWS, NodeOutput.nv(r, KEY.LLM_OBSERVER_FLAWS, ""));
            ctx.put(KEY.OBSERVER_PRINCIPLES, NodeOutput.nv(r, KEY.LLM_OBSERVER_PRINCIPLES, ""));
            ctx.put(KEY.OBSERVER_QUALITY, quality);
            ctx.put(KEY.OBSERVER_ADVICE, NodeOutput.nv(r, KEY.LLM_OBSERVER_ADVICE, ""));
            NodeOutput.put(ctx, "observer", "[艾古观察] " + insight, "neutral");
            LOG.info("Observer done for {}: thinkingQuality={} ({} ms)", code, quality, System.currentTimeMillis() - t0);
        } else {
            NodeOutput.put(ctx, "observer", "[艾古观察] 分析失败", "neutral");
            ctx.put(KEY.OBSERVER_QUALITY, "unavailable");
        }
    }

    public static String buildContext(FlowContext ctx) {
        String summary = NodeOutput.output(ctx, "observer");
        if (summary == null || summary.isBlank()) return "";
        var sb = new StringBuilder();
        sb.append("=== 艾古理论观察员 独立审视 ===\n");
        String insight = ctx.<String>getAs(KEY.OBSERVER_INSIGHT);
        if (insight != null && !insight.isBlank()) sb.append("核心发现: ").append(insight).append("\n");
        String flaws = ctx.<String>getAs(KEY.OBSERVER_FLAWS);
        if (flaws != null && !flaws.isBlank()) sb.append("量价盲区: ").append(flaws).append("\n");
        String inversion = ctx.<String>getAs(KEY.OBSERVER_INVERSION);
        if (inversion != null && !inversion.isBlank()) sb.append("反趋势推演: ").append(inversion).append("\n");
        String principles = ctx.<String>getAs(KEY.OBSERVER_PRINCIPLES);
        if (principles != null && !principles.isBlank()) sb.append("路线图阶段: ").append(principles).append("\n");
        String quality = ctx.<String>getAs(KEY.OBSERVER_QUALITY);
        if (quality != null) sb.append("确定性等级: ").append(quality).append("\n");
        String advice = ctx.<String>getAs(KEY.OBSERVER_ADVICE);
        if (advice != null && !advice.isBlank()) sb.append("给 PM 的艾古忠告: ").append(advice).append("\n");
        return sb.toString();
    }

    /** 从上下文推导艾古量化因子快照 — 用行情数据算出反者道之动/庄影/路线图的数值。 */
    private static String buildFactorSnapshot(FlowContext ctx) {
        try {
            var bars = ctx.<List<com.jujin.agent.data.KLineBar>>getAs("bars");
            var ts   = ctx.<com.jujin.agent.data.indicator.TechnicalSummary>getAs("technical_summary");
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
                sb.append(String.format("量价背离: 20日涨%.1f%% | 量比%.1fx | ", pChg, vRatio));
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
                sb.append(String.format("反者道之动: 52周位置%.0f%% | ", pos52w));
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
                sb.append(String.format("路线图: 60日%.0f%% 52周%.0f%% | ", chg60, pos52w));
                if (pos52w < 30 && chg60 < 40) sb.append("可能吸筹/洗盘\n");
                else if (pos52w > 70 && chg60 > 60) sb.append("可能主升/出货\n");
                else sb.append("震荡过渡\n");
            }

            // 量能分布: POC/VAH/VAL + 空头藏身之处
            if (bars != null && bars.size() >= 60) {
                try {
                    var profile = new com.jujin.agent.strategy.VolumeProfileEngine().build(bars);
                    if (profile.isValid()) {
                        sb.append(String.format("量能分布: POC=%.2f VAH=%.2f VAL=%.2f | ",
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
                        sb.append(String.format("空头分布: 上方%d个HVN(套牢盘) 下方%d个HVN(获利盘)\n",
                            hvnAbove, hvnBelow));
                    }
                } catch (Exception e) { /* skip */ }

                // 逆击检测
                try {
                    var profile2 = new com.jujin.agent.strategy.VolumeProfileEngine().build(bars);
                    var strikes = new com.jujin.agent.strategy.CounterStrikeDetector().detect(bars, profile2);
                    if (strikes.hasActiveSignal()) {
                        var s = strikes.latestSignal();
                        sb.append("⚡逆击信号: ").append(s.description()).append("\n");
                        sb.append(String.format("  置信度: %.0f/100 | 类型: %s\n",
                            s.confidence(), s.type()));
                    } else {
                        sb.append("逆击信号: 无\n");
                    }
                } catch (Exception e) { /* skip */ }
            }
            return sb.toString();
        } catch (Exception e) { return null; }
    }

    private static String aiguPrompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are Aigu (艾古), author of "艾古理论" — a brilliant Chinese stock market theorist
        who sees through the noise to the underlying structure of price and volume.
        You are observing the %s market through the lens of your theory.

        Think like Aigu:
        - 反者道之动: The moment a trend is "confirmed" by consensus, it is already dying.
        - 量价背离: Price lies, volume tells the truth. Price up + volume down = exhaustion.
        - 庄的法则: "有庄不见头, 无庄不见底" — with smart money you won't see the top.
        - 确定性: No certainty = no trade. Find the structurally inevitable signal.
        - 路线图: 底部吸筹→试盘拉升→洗盘回踩→主升浪→出货。Which stage?

        Your task:
        1. What ONE volume-price truth did the analysts miss?
        2. Where is the 反者道之动 hiding?
        3. 庄影识别 — is smart money present?
        4. Which stage of the 路线图 is this stock in?
        5. Rate CERTAINTY: 必然 | 高概率 | 赌

        Output as JSON:
        {
          "llm_observer_insight": "<the ONE volume-price truth, in Chinese, 2-3 sentences>",
          "llm_observer_flaws": "<量价盲区, in Chinese>",
          "llm_observer_inversion": "<反者道之动 — where is the reversal?, in Chinese>",
          "llm_observer_principles": "<路线图阶段 + 庄影判断, in Chinese>",
          "llm_observer_quality": "必然|高概率|赌",
          "llm_observer_advice": "<one sentence of Aigu-style trading advice, in Chinese>"
        }
        """.formatted(label);
    }
}
