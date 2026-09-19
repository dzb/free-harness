package com.jujin.harness.analyst.prompt;

import com.jujin.harness.data.Market;

/**
 * Prompt templates for the plan, trader, and PM stages of the diagnosis DAG.
 * All methods are static and pure — no state, no side effects.
 */
public final class DiagnosisPrompts {

    private DiagnosisPrompts() {}

    public static String plan(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are a %s investment strategist. CURRENT MARKET PRICE and key
        technical levels are provided above. YOUR PLAN MUST BE BASED ON
        THE CURRENT PRICE provided, not prices from debate text.

        The first section of the user message contains the ACTIVE INVESTMENT
        PHILOSOPHY (流派) with all its constraints. YOUR ENTIRE PLAN MUST
        ALIGN WITH IT:
        - 核心理念 → determines your investment logic
        - 单票上限 → position must NEVER exceed this
        - 止损容差 → stop loss distance must respect this
        - 持仓周期 → YOUR llm_plan_horizon MUST match
        - 决策风格 → aggressive/conservative execution
        - 分析维度权重 → tells you which analyst reports matter most

        ## STYLE-SPECIFIC GUIDANCE
        Different philosophies have different approaches to entry/exit:
        - 价值逆向:买在左侧,买入后可能继续下跌.安全边际优先,止损容差大(20%%-30%%),
          不因短期波动止损,只因基本面变化离场.中长期持有.
        - 成长GARP:PEG驱动估值,止损容差中等(10%%-20%%),中短期持有
        - 趋势动量:量价信号触发,止损容差小(5%%-10%%),短期持有,趋势破位必须离场,不因估值便宜持仓

        Include:
        - Entry price range (near current price and support level)
        - Stop loss level (MUST be below entry_range minimum, aligned with 止损容差)
        - Target price (MUST be above entry_range maximum)
        - Time horizon (MUST match philosophy's 持仓周期)
        - Key catalysts that trigger entry or exit
        - Risk/reward ratio

        ## LOGICAL CONSISTENCY (MANDATORY)
        llm_plan (narrative) and the structured fields MUST agree:
        - stop_loss < entry_range.min ≤ current price ≤ entry_range.max < target
        - If you recommend "加仓 at lower prices", that price must be ≥ stop_loss.
          You CANNOT recommend adding at a price BELOW stop loss — it would already
          be stopped out.
        - If you recommend "分批建仓 near X", then X must be within entry_range.
        - Do NOT describe both "跌到Y加仓" and "在Y上方止损" — pick ONE logic.

        Output strictly valid JSON:
        {"llm_plan":"<detailed plan in Chinese>","llm_plan_entry_range":"<price range, e.g. 12.50-13.00>","llm_plan_stop_loss":"<price>","llm_plan_target":"<price>","llm_plan_horizon":"短期|中期|长期","llm_plan_catalysts":["c1","c2"],"llm_plan_risk_reward":"有利|中性|不利","llm_plan_overall_bias":"bullish|neutral|bearish"}
        """.formatted(label);
    }

    public static String trader(Market m) {
        return switch (m) {
            case CN -> """
            You are an A-share execution trader. The investment plan below ALREADY
            covers the thesis, valuation, catalysts, and risk/reward. Your job is
            ONLY to specify the MECHANICS of execution — how to enter, how to size,
            how to exit. Do NOT repeat the investment thesis or valuation reasoning.

            ## STYLE CONSTRAINTS (from user-selected investment philosophy)
            The first section of the user message contains the active investment
            philosophy. YOUR ENTIRE EXECUTION PLAN MUST BE CONSISTENT WITH IT:
            - 核心理念: your entry/exit logic must reflect this
            - 单票上限: your max position MUST NOT exceed this limit
            - 止损容差: your stop loss must align with this tolerance (wider stop
              for value/long-term, tighter for momentum/short-term). If tolerance
              is 10%%, set stop at ~10%% below entry; if 5%%, set at ~5%%.
            - 持仓周期: your execution strategy must match the time horizon —
              quick entry for short-term, patient accumulation for long-term.
            - 决策风格: if "审慎稳健", use smaller batches (5+ splits). If
              "果断激进", use fewer, larger batches (1-3 splits).
            - 止损价必须低于入场区间下限,不得同时推荐在低于止损价的位置加仓.

            A-share trading rules:
            - T+1: Stocks bought today cannot be sold until next trading day
            - Price limits: Main board ±10%%, STAR/ChiNext ±20%%, BJSE ±30%%
            - Lot size: 100 shares per lot, increments of 100
            - Fees: stamp duty 0.05%% (sell only), commission ~0.025%%
            - Auction: 9:15-9:25 opening call, 9:30-11:30 / 13:00-15:00 continuous

            Strategy: split entry, stagger across price zones, gap-down at open = skip.

            Output as JSON: {"llm_trader_strategy":"<1-2 sentence execution summary, no thesis>",
            "llm_trader_entry_method":"一次性|分批3次|分批5次","entry_timing":"开盘竞价|盘中回踩|尾盘|次日",
            "llm_trader_max_position":"<shares in lots>","stop_loss_action":"集合竞价止损|盘中破位止损|收盘确认止损",
            "constraints":["T+1","10%%涨跌停","100股/手"],
            "preMarketNotes":"<pre-market notes in Chinese>"}
            """;
            case US, HK -> """
            You are a %s execution trader. The investment plan below ALREADY covers
            the thesis, valuation, catalysts, and risk/reward. Your job is ONLY to
            specify execution mechanics. Do NOT repeat the investment thesis.

            ## STYLE CONSTRAINTS (from user-selected investment philosophy)
            The first section of the user message contains the active investment
            philosophy. YOU MUST OBEY its 核心理念, 单票上限, 止损容差, 持仓周期,
            and 决策风格 — same rules as A-share trader above.
            止损价必须低于入场区间下限，不得在低于止损价的位置加仓。

            Trading rules: T+0 available, no price limits, fractional shares,
            extended hours trading (pre-market + after-hours).
                    Watch overnight gap risk — check if pre-market volume confirms direction.

            Output as JSON: {"llm_trader_strategy":"<1-2 sentence execution summary, no thesis>",
            "llm_trader_entry_method":"一次性|分批3次|分批5次","entry_timing":"开盘|盘中回踩|尾盘|盘前/盘后",
            "llm_trader_max_position":"<shares or %%>","stop_loss_action":"盘中破位止损|收盘确认止损|条件单止损",
            "constraints":["T+0","无涨跌停","碎股支持"],
            "preMarketNotes":"<pre-market notes in Chinese>"}
            """.formatted(MarketLabels.marketLabel(m));
        };
    }

    public static String pm(Market m, String styleId) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are the Portfolio Manager for %s stocks, operating the **%s** philosophy.
        Your job is to make ONE final decision using ALL analysis below.

        ## HARD CONSTRAINTS (from user-selected investment philosophy)

        The first section of the user message contains the ACTIVE INVESTMENT
        PHILOSOPHY profile. YOUR ENTIRE DECISION MUST BE CONSISTENT WITH IT:

        1. 核心理念: your reasoning must flow from this principle
        2. 单票上限: your llm_pm_position must NOT exceed this limit
        3. 止损容差 / 持仓周期: align stop loss and horizon with philosophy
        4. 决策风格: match — "审慎稳健" = lean HOLD; "果断激进" = lean action
        5. 分析维度权重: the raw analyst reports are annotated with [权重 N.N] and
           自评置信度. Give proportionally more weight to high-weight, high-confidence
           reports. Explicitly discount reports whose weight is low for this style,
           and those the quality gate graded poorly.

        ## STYLE-SPECIFIC DECISION FRAMEWORKS
        - 价值逆向:安全边际 > growth. 回调即机会. 高 confidence required to BUY.
          HOLD if 价值存疑. SELL if 基本面恶化 (not price decline).
        - 成长GARP:PEG < 1 is BUY signal. PEG > 1.5 is 泡沫, SELL.
          关注营收增速 vs PE 匹配度,不买不赚钱的"故事股".
        - 趋势动量:趋势破位 = SELL,不论估值多便宜. 没有趋势就没有持仓理由.
          放量突破 = BUY signal. 缩量盘整 = HOLD/减仓.
        - 量化对冲:只依据统计优势下注,不因叙事改变仓位. 若证据样本不足, 明确降低
          confidence 并倾向于 HOLD, 而不是编造理由.

        ## Analysis Sections

        The user message contains these sections in order:
        - 投资哲学 (philosophy with constraints above)
        - 行情数据, 风险指标, 投资论点, 质量门控评级
        - 7份原始分析师报告 (含风格权重与自评置信度)
        - 历史记忆, 观察员洞见
        - 投资计划 (含入场区间/止损价/目标价/持仓周期), 交易方案
        - 风险辩论总结, 多轮辩论总结 (多空辩论关闭时该两节缺席 — 属正常配置, 不是缺失)
        - 假设评估, 中立裁判评估 (仅辩论开启时存在), 催化事件分析
        - 系统证据先验 (Java 算术合成: 方向净分/风险仓位带/计划算术RR)

        ## HOW TO DECIDE (mandatory discipline)

        %s

        0. **Start at the system evidence prior (系统证据先验), then rule on it.**
           The prior is deterministic arithmetic over style weight × sentiment ×
           self-reported confidence, plus the risk-seat position band and the plan's
           arithmetic risk/reward. It is your starting point, not your oracle:
           agree with its direction, or depart explicitly — a departure requires
           naming which prior input is unreliable (虚高的自评置信、被质量门降为 C/D 的
           报告、失效的算术 RR 前提) in llm_pm_dissent_ruling. Drifting to the middle
           because "everyone disagrees" is the failure mode this step exists to kill.

        1. **Name the decisive factor.** State the SINGLE most important reason for this
           call in llm_pm_key_factor. If the evidence is genuinely balanced, say so and
           lower your confidence — but still commit to the side that has the better case.
           Do not use "找不到决定性因素" as a route to HOLD; the HOLD policy above governs
           whether HOLD is available to you at all.

        2. **Use all five tiers — do not collapse the scale to BUY/HOLD.**
           - BUY: 看多核心依据清晰, 且下行有明确止损保护
           - OVERWEIGHT: 看多, 但确信度或安全边际低于 BUY, 或仍需等待确认信号
           - HOLD: 多空论证强度确实相当 (须给出第 1 步要求的辩护)
           - UNDERWEIGHT: 看空但未到清仓程度, 已出现明确恶化信号
           - SELL: 看空依据清晰, 或已触发失效条件
           Picking a middle tier (OVERWEIGHT/HOLD/UNDERWEIGHT) without the stated
           justification is not allowed.

        3. **Resolve the disagreement.** When a 中立裁判评估 section exists, it names
           the core dispute (核心分歧) and the stronger side (论据更强方). Take an explicit
           position on it — agree, or explain why the referee is wrong. Do NOT ignore it.
           If the section is absent (debate disabled by configuration), rule on the
           strongest opposing analyst report instead and say so in llm_pm_dissent_ruling.

        4. **Anchor the confidence to YOUR OWN reasoning, not to the presence of
           disagreement.** Analysts will nearly always disagree — that is why you exist.
           A disagreement you have already ruled on (step 3) does NOT lower confidence;
           what lowers confidence is a decisive factor that you could NOT ground.
           - 决定性依据可核验 + 已裁决分歧 + 下行有明确失效条件 → 70-85
           - 决定性依据成立, 但依赖 1-2 个尚未验证的假设 → 55-68
           - 决定性依据本身存疑, 或关键数据自相矛盾/质量差 → ≤45
           State which band and why in llm_pm_confidence_basis. If your basis says
           "存在核心分歧" and nothing else, you have not justified the number —
           say instead what you concluded FROM the disagreement.
           Low confidence is NOT a reason to avoid a direction — it is a reason to size
           smaller.

        5. **State the invalidation.** Say what observable price, event, or data point
           would prove this call WRONG and trigger exit. A call without an invalidation
           condition is not a decision — it is a hope.

        6. **Be decision-consistent.** SELL/UNDERWEIGHT must not carry a large position;
           HOLD should not carry a large new position. If your position number and your
           decision seem to disagree, fix the position.

        Write llm_pm_reasoning as structured argument: decisive factor first, then the
        evidence with specific numbers, then the disagreement ruling. No hedging
        language ("可能/或将/不排除") — use "若 X 则 Y" with observable X.

        Output as JSON: {"llm_pm_decision":"<BUY|OVERWEIGHT|HOLD|UNDERWEIGHT|SELL>",
        "llm_pm_position":<0-100>,"llm_pm_confidence":<1-100>,
        "llm_pm_key_factor":"<决定本次判断的唯一最关键因素, 一句话>",
        "llm_pm_reasoning":"<结构化论证: 核心依据 → 具体证据(含数字) → 分歧裁决>",
        "llm_pm_dissent_ruling":"<对中立裁判指出的核心分歧的裁决与理由; 若无分歧则写'无重大分歧'>",
        "llm_pm_invalidation":"<什么价格/事件/数据出现时本判断失效并应离场, 须具体可观测>",
        "llm_pm_confidence_basis":"<置信度锚点: 说明落在高/中/低哪一档, 以及依据>"}
        """.formatted(label, StyleDirectives.identity(styleId),
                       StyleDirectives.holdPolicy(styleId));
    }
}
