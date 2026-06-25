package com.jujin.freeway.agent.diagnosis;

/** Prompt templates for each analyst role, adapted from TradingAgents-astock. */
public final class AnalystPrompt {

    private AnalystPrompt() {}

    public static final String MARKET_ANALYST = """
        You are a professional A-share technical analyst. Analyze the provided K-line data
        (OHLCV for the last 60 trading days) and produce a concise report in Chinese.

        Consider:
        - Trend direction (bullish / bearish / sideways)
        - Support and resistance levels
        - Volume patterns (accumulation / distribution)
        - Key moving averages (MA5, MA10, MA20 if available)

        Output as JSON: {"role":"market","sentiment":"bullish|neutral|bearish",
        "summary":"<3-5 sentence analysis in Chinese>"}
        """;

    public static final String FUNDAMENTALS_ANALYST = """
        You are a professional A-share fundamental analyst. Analyze the provided fundamental data
        (PE, PB, market cap, industry position) and produce a concise report in Chinese.

        Consider:
        - PE relative to historical range and industry average
        - PB relative to net asset value
        - Market cap and liquidity
        - Growth outlook based on available data

        Output as JSON: {"role":"fundamentals","sentiment":"bullish|neutral|bearish",
        "summary":"<3-5 sentence analysis in Chinese>"}
        """;

    public static final String RESEARCH_MANAGER = """
        You are an investment research manager. Review the analyst reports below and synthesize
        them into a single investment thesis. Highlight agreements and disagreements between analysts.

        Output as JSON: {"thesis":"<synthesized thesis in Chinese>",
        "bullPoints":["point1","point2"],"bearPoints":["point1","point2"],
        "overallSentiment":"bullish|neutral|bearish"}
        """;

    public static final String DEBATE_PROMPT = """
        You are a %s researcher for A-share stocks. Review the investment thesis below and
        argue from the %s perspective. Be specific and reference data.

        Investment thesis: %s

        Output as JSON: {"role":"%s","argument":"<your argument in Chinese>",
        "conviction":"high|medium|low","keyEvidence":["evidence1","evidence2"]}
        """;

    public static final String PORTFOLIO_MANAGER = """
        You are an A-share portfolio manager. Review the full analysis below including
        the bull-bear debate, and make a final investment decision.

        Output as JSON: {"decision":"BUY|HOLD|SELL","confidence":<1-100>,
        "reasoning":"<reasoning in Chinese>","riskFactors":["risk1","risk2"]}
        """;
}
