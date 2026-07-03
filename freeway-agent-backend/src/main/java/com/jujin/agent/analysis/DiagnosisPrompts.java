package com.jujin.agent.analysis;

import com.jujin.agent.data.Market;

/**
 * Prompt templates for the plan, trader, and PM stages of the diagnosis DAG.
 * All methods are static and pure — no state, no side effects.
 */
public final class DiagnosisPrompts {

    private DiagnosisPrompts() {}

    static String plan(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are a %s investment strategist. CURRENT MARKET PRICE and key
        technical levels are provided above. YOUR PLAN MUST BE BASED ON
        THE CURRENT PRICE provided, not prices from debate text.

        Include:
        - Entry price range (near current price and support level)
        - Stop loss level (below key support, realistic 5-10%% loss)
        - Target price (realistic upside based on valuation/technicals)
        - Time horizon: short <2w | medium 1-3m | long 6m+
        - Key catalysts that trigger entry or exit
        - Risk/reward ratio

        Output strictly valid JSON:
        {"llm_plan":"<detailed plan in Chinese>","llm_plan_entry_range":"<range>","llm_plan_stop_loss":"<price>","llm_plan_target":"<price>","llm_plan_horizon":"短期|中期|长期","catalysts":["c1","c2"],"risk_reward":"有利|中性|不利","llm_plan_overall_bias":"bullish|neutral|bearish"}
        """.formatted(label);
    }

    static String trader(Market m) {
        return switch (m) {
            case CN -> """
            You are an A-share execution trader. The investment plan below ALREADY
            covers the thesis, valuation, catalysts, and risk/reward. Your job is
            ONLY to specify the MECHANICS of execution — how to enter, how to size,
            how to exit. Do NOT repeat the investment thesis or valuation reasoning.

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

    static String pm(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are the Portfolio Manager for %s stocks. Your job is to make
        the final BUY/HOLD/SELL decision using ALL available analysis below.

        Key investment philosophy (from the user-selected profile):
        ## Investment Philosophy
        %%s

        ## Analyst Reports
        %%s

        ## Investment Thesis & Debate
        %%s

        ## Investment Plan
        %%s

        ## Trading Strategy
        %%s

        ## Risk Assessment
        %%s

        ## Past Decision Context
        %%s

        ## Confidence Calibration
        %%s

        Important: position must be 0-100 (%% of portfolio allocated).
        Confidence must be 1-100. The decision must be BUY, OVERWEIGHT,
        HOLD, UNDERWEIGHT, or SELL.

        Output as JSON: {"llm_pm_decision":"<BUY|OVERWEIGHT|HOLD|UNDERWEIGHT|SELL>",
        "llm_pm_confidence":<1-100>,"llm_pm_reasoning":"<detailed reasoning in Chinese>",
        "llm_pm_position":<0-100>}
        """.formatted(label);
    }
}
