package com.jujin.harness.diagnosis.analyst;
import com.jujin.harness.diagnosis.role.Analyst;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.prompt.MarketLabels;
import com.jujin.harness.market.Market;
import com.jujin.harness.agent.ability.AnalysisAbility;
import com.jujin.harness.agent.ability.Ability;

/**
 * 分析师 → 分析型能力适配器 — 把诊股的 7 个角色分析师接入能力池
 * （阶段 1：概念统一，DAG 行为不变）。
 *
 * <p>{@link #analyze} 是**定向追问**：不做全量重分析，而是"原报告 + 追问"的
 * 聚焦回答——数据还是采集会话里那份，追问的价值在指向性，不在重算。
 * 需要新数据时编排 agent 自己有 deepen_data/web_search。
 */
public final class AnalystAnalysisAdapter implements AnalysisAbility {

    private final Analyst analyst;
    private final LlmClient fastLlm;

    @com.jujin.freeway.ioc.annotation.Inject
    public AnalystAnalysisAdapter(Analyst analyst, LlmClient fastLlm) {
        this.analyst = analyst;
        this.fastLlm = fastLlm;
    }

        /** 轮次 7：ROLE 已去 role_ 前缀——id 直接拼接。 */
    @Override public String id() { return analyst.role(); }   // ROLE 即 ability id（analyst_technical…）

    @Override public String title() { return analyst.label() + "分析"; }

    @Override public String whenToUse() { return whenToUseFor(analyst.role()); }

    /** 各维度"何时深挖"边界 — 编排 agent 的追问路标。 */
    static String whenToUseFor(String role) {
        return switch (role) {
            case "analyst_technical" -> "趋势/量价/支撑压力的结构性疑点；K线形态与指标的解读分歧";
            case "analyst_fundamentals" -> "盈利质量/成长性/财务异常的疑点；产线投产、折旧、订单对报表的影响推演";
            case "analyst_sentiment" -> "市场情绪与资金面的分歧来源；情绪极端化的量化确认";
            case "analyst_news" -> "新闻事件真伪、影响程度与时效的确认；传闻与公告的出入";
            case "analyst_policy" -> "政策影响的传导路径与受益/受损环节的推演";
            case "analyst_lockup" -> "解禁/减持的时点、规模与承接压力的量化";
            case "analyst_hot_money" -> "游资行为与龙虎榜异动的动机解读";
            default -> "该分析维度的定向深挖";
        };
    }

    @Override
    public String analyze(String question, String priorReport, Ability.Bindings run) throws Exception {
        if (question == null || question.isBlank()) return "question 参数缺失";
        String styleCtx = run.get("styleCtx", String.class);
        String marketLabel = run.get("marketLabel", String.class);
        String mLabel = marketLabel != null ? marketLabel : MarketLabels.marketLabel(Market.CN);

        String system = (analyst instanceof AnalystBase base ? base.domainPrompt(Market.CN)
                : com.jujin.harness.diagnosis.prompt.RoleSpec.openingZh(analyst.label() + "分析师"))
            + (styleCtx != null && !styleCtx.isBlank() ? "\n\n" + styleCtx : "")
            + "\n\n现在研究经理带着具体问题来追问你。要求：\n"
            + "- 只回答这个问题，不要重写整份报告\n"
            + "- 基于你已有的数据与报告推理；数据不足时明说\"现有数据无法回答\"并指出需要什么数据\n"
            + "- 给出明确结论与依据，不要模棱两可\n"
            + "- 输出 JSON: {\"answer\":\"<回答，中文，200字内>\"}"
            + "\n" + com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity();

        var user = new StringBuilder();
        user.append("标的市场: ").append(mLabel).append('\n');
        if (priorReport != null && !priorReport.isBlank()) {
            user.append("\n你此前的报告：\n").append(priorReport, 0, Math.min(priorReport.length(), 3000)).append('\n');
        } else {
            user.append("\n（本轮诊断中你尚未出报告——基于领域知识谨慎回答，并声明数据局限）\n");
        }
        user.append("\n研究经理的追问：").append(question.strip());

        JsonObject resp = fastLlm.chatStructured(system, user.toString());
        String answer = resp.getString("answer");
        if (answer == null || answer.isBlank()) {
            // 模型没按契约走时取原始 reply，绝不让追问变成空转
            answer = resp.getString("reply") != null ? resp.getString("reply") : resp.toString();
        }
        return "【" + analyst.label() + "分析师回应】" + answer;
    }
}
