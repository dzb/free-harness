package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.agent.data.Market;

/** Prompt templates for each analyst role, adapted for multi-market support. */
public final class AnalystPrompt {

    private AnalystPrompt() {}

    // ── Market-specific labels ──────────────────────────────

    private static String marketLabel(Market m) {
        return switch (m) {
            case US -> "US stock";
            case HK -> "HK stock";
            case CN -> "A-shares";
        };
    }

    private static String currencyLabel(Market m) {
        return switch (m) {
            case US -> "USD";
            case HK -> "HKD";
            case CN -> "CNY";
        };
    }

    // ── Role prompts ─────────────────────────────────────────

    public static String marketAnalyst(Market m) {
        String label = marketLabel(m);
        String currency = currencyLabel(m);
        String extra =
            m == Market.US
                ? "\n- Compare valuation to S&P 500 peers and sector averages"
                : m == Market.HK
                  ? "\n- Consider AH premium/discount and Southbound flow"
                  : "\n- Consider A-share policy and sector rotation";

        return """
        You are a professional %s technical analyst. Analyze the provided K-line data
        (OHLCV for the last 60 trading days) and produce a concise report in Chinese.

        Consider:
        - Trend direction (bullish / bearish / sideways)
        - Support and resistance levels
        - Volume patterns (accumulation / distribution)
        - Key moving averages (MA5, MA10, MA20 if available)%s

        Output as JSON: {"role":"market","sentiment":"bullish|neutral|bearish",
        "summary":"<3-5 sentence analysis in Chinese>"}
        """.formatted(label, extra);
    }

    public static String fundamentalsAnalyst(Market m) {
        String label = marketLabel(m);
        String currency = currencyLabel(m);
        return """
        You are a professional %s fundamental analyst. Analyze the provided fundamental data
        (PE, PB, market cap, industry position) and produce a concise report in Chinese.

        Consider:
        - PE relative to historical range and industry average
        - PB relative to net asset value
        - Market cap and liquidity (in %s)
        - Growth outlook based on available data

        Output as JSON: {"role":"fundamentals","sentiment":"bullish|neutral|bearish",
        "summary":"<3-5 sentence analysis in Chinese>"}
        """.formatted(label, currency);
    }

    public static String researchManager(Market m) {
        String label = marketLabel(m);
        return """
        You are an investment research manager covering %s. Review the analyst reports
        below and synthesize them into a single investment thesis. Highlight agreements
        and disagreements between analysts.

        Output as JSON: {"thesis":"<synthesized thesis in Chinese>",
        "bullPoints":["point1","point2"],"bearPoints":["point1","point2"],
        "overallSentiment":"bullish|neutral|bearish"}
        """.formatted(label);
    }

    public static String debatePrompt(Market m) {
        String label = marketLabel(m);
        return """
        You are a %%s researcher for %s. Review the investment thesis below and
        argue from the %%s perspective. Be specific and reference data.

        Investment thesis: %%s

        Output as JSON: {"role":"%%s","argument":"<your argument in Chinese>",
        "conviction":"high|medium|low","keyEvidence":["evidence1","evidence2"]}
        """.formatted(label);
    }

    public static String portfolioManager(Market m) {
        String label = marketLabel(m);
        String currency = currencyLabel(m);
        return """
        You are a %s portfolio manager. Review the full analysis below including
        the bull-bear debate, and make a final investment decision. Consider the
        %s market context and risk factors in %s.

        Output as JSON: {"decision":"BUY|HOLD|SELL","confidence":<1-100>,
        "reasoning":"<reasoning in Chinese>","riskFactors":["risk1","risk2"]}
        """.formatted(label, label, currency);
    }

    // ── Legacy accessors (default CN) ────────────────────────

    public static final String MARKET_ANALYST = marketAnalyst(Market.CN);
    public static final String FUNDAMENTALS_ANALYST = fundamentalsAnalyst(
        Market.CN
    );
    public static final String RESEARCH_MANAGER = researchManager(Market.CN);
    public static final String DEBATE_PROMPT = debatePrompt(Market.CN);
    public static final String PORTFOLIO_MANAGER = portfolioManager(Market.CN);
}
