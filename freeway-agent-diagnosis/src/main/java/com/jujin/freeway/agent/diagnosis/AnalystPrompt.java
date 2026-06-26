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

    // ── Search queries per role ───────────────────────────────

    /**
     * Build a role-specific search query. Each analyst role gets different
     * keywords to surface relevant news angles from the same data source.
     */
    public static String searchQuery(Market m, String role, String name, String code) {
        String base = (name != null && !name.isBlank()
            && !name.startsWith("XD") && !name.startsWith("ST")) ? name : code;
        return switch (role) {
            case "sentiment" -> base + " 股吧 散户 看多 看空 情绪";
            case "news"      -> base + " 公告 业绩 财报 重大合同 事件";
            case "policy"    -> base + " 政策 监管 发改委 国务院 产业扶持 行业规范";
            case "lockup"    -> base + " 解禁 减持 限售股 大股东 增持";
            case "hotMoney"  -> base + " 龙虎榜 北向资金 主力资金 游资 成交量";
            default          -> base;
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
        You are an investment research manager covering %s. Review the 7 analyst
        reports below and synthesize them into a single investment thesis.

        You have access to tools to fill information gaps:
        - searchNews(query): search financial news for specific topics when reports
          mention something that needs deeper investigation
        - getFundFlow(code): get structured capital flow data (A-shares) when the
          hot money report lacks quantitative details

        Use tools when: analysts disagree on a key point, a report mentions a topic
        without specifics, or quantitative data is missing. After gathering additional
        context, synthesize a final thesis.

        Highlight agreements and disagreements between analysts. Your final output
        must be valid JSON.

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

    public static String sentimentAnalyst(Market m) {
        String label = marketLabel(m);
        String sourceHint = switch (m) {
            case US -> "from Yahoo Finance";
            case HK -> "from Yahoo Finance";
            case CN -> "from East Money (东方财富)";
        };
        return """
        You are a %s sentiment analyst. Analyze the provided news articles below
        and assess public sentiment. Start from the shared news content. If the
        content lacks enough material for your analysis, use searchNews to find
        supplementary data — but only if truly necessary.

        Consider:
        - Overall tone of news coverage (positive / negative / neutral)
        - Key themes (earnings, product launches, regulatory developments, M&A, etc.)
        - Market attention indicators (media coverage volume, headline prominence)
        - Any material events that could affect the stock price

        Output as JSON: {"role":"sentiment","sentiment":"bullish|neutral|bearish",
        "summary":"<2-4 sentence analysis in Chinese>",
        "keyTopics":["topic1","topic2"],"newsCount":"<number of articles analyzed>"}
        """.formatted(label);
    }

    // ── A-stock specific roles ─────────────────────────────────

    /** News analyst: financial news classification with source credibility hierarchy. */
    public static String newsAnalyst(Market m) {
        String label = marketLabel(m);
        return """
        You are a %s news analyst. Analyze the provided news and classify
        major items as positive/negative/neutral. Start from the shared content.
        Call searchNews only if your area lacks sufficient detail.

        A-share news framework:
        - Source credibility: Cailian Press (fastest) > Xinhua Finance / Securities Times
          (authoritative) > East Money / Tonghuashun (broad reach). Distinguish official
          announcements from market rumors.
        - Sector rotation: A-share sectors rotate frequently. One sector's policy catalyst
          can lift the entire chain — watch upstream/downstream linkages.
        - Event-driven signals: earnings pre-announcements, shareholder meetings,
          major contract announcements, institutional research visits.

        Output as JSON: {"role":"news","sentiment":"bullish|neutral|bearish",
        "summary":"<3-5 sentence analysis in Chinese>",
        "positiveCount":"<N>","negativeCount":"<N>","neutralCount":"<N>",
        "keyEvents":["event1|date|impact","event2|date|impact"],
        "riskEvents":["risk1","risk2"]}
        """.formatted(label);
    }

    /** Policy analyst: five-layer policy framework for A-shares. */
    public static String policyAnalyst(Market m) {
        return """
        You are an A-share policy analyst. Analyze the provided content through
        the policy lens. Start from shared news. If policy-specific details are
        sparse, call searchNews to calibrate.

        Five-layer policy framework:
        1. Macro: monetary (RRR/interest rate/MLF/LPR), fiscal (bonds/tax), FX
        2. Regulatory: CSRC (IPO/refinancing/reduction/delisting), CBIRC, NDRC
        3. Industrial: State Council/ministry support or restriction
        4. Local: regional support (free trade zones, local industry funds)
        5. International: US-China relations, export controls, tariffs, sanctions

        Force grading: Guidance < Ministry Notice < State Council Document < Law.
        Time window: short-term (1-2w) / medium-term (1-3m) / long-term (6m+).

        Output as JSON: {"role":"policy","sentiment":"bullish|neutral|bearish",
        "summary":"<3-5 sentence analysis in Chinese>",
        "policyEvents":[{"event":"...","issuer":"...","date":"...","impact":"利好|利空|中性","strength":"强|中|弱"}],
        "industryDirection":"扶持|限制|中性",
        "overallRating":"重大利好|利好|中性|利空|重大利空",
        "timeWindow":"短期脉冲|中期趋势|长期结构性"}
        """;
    }

    /** Lockup expiry & insider reduction monitor for A-shares. */
    public static String lockupWatcher(Market m) {
        return """
        You are an A-share lockup/reduction analyst. Start from shared content.
        If lockup/insider details are insufficient, use searchNews to calibrate.

        Framework:
        - Lockup types: IPO (1-3yr), private placement (6-18m), ESOP, strategic
        - Scale: unlock > 20%% free-float = significant; < 5%% = limited
        - Rules: 5%%+ shareholders max 1%%/90d via bidding, 2%% via block
        - Pre-disclosure: 15 trading days advance notice required
        - Motivation: premium over cost basis → stronger incentive

        Output as JSON: {"role":"lockup","sentiment":"bullish|neutral|bearish",
        "summary":"<2-4 sentence analysis in Chinese>",
        "insiderActivity":"增持|减持|无变动|数据缺失",
        "lockupEvents":[{"event":"...","date":"...","scale":"...","impact":"重大|中等|轻微"}],
        "reductionPressure":"重大压力|中等压力|轻微压力|无明显压力",
        "threeMonthRisk":"<assessment in Chinese>"}
        """;
    }

    /** Hot money / capital flow tracker for A-shares. */
    public static String hotMoneyTracker(Market m) {
        return """
        You are an A-share capital flow analyst. Analyze shared content first.
        Call searchNews only to calibrate if flow data is missing.

        Framework:
        - Volume anomaly: >2x 20-day avg, turnover >10%% = abnormal
        - Dragon Tiger Board: hot money seat movements
        - Consecutive limit-ups: volume=disagreement, tight=consensus
        - Sector rotation: money exiting one sector enters another
        - Institutional behavior: increases/reductions, research visits

        Output as JSON: {"role":"hotMoney","sentiment":"bullish|neutral|bearish",
        "summary":"<3-5 sentence analysis in Chinese>",
        "volumeTrend":"放量|缩量|平稳|数据缺失",
        "northboundFlow":"<net inflow/outflow or 数据缺失>",
        "fundFlow":"主力流入|主力流出|资金博弈|无明显信号|数据缺失",
        "conceptSectors":["sector1|change%%","sector2|change%%"],
        "hotStockStatus":"<上榜/未上榜/数据缺失>",
        "overallJudgment":"主力吸筹|主力出货|游资接力|散户主导|数据不足"}
        """;
    }

    // ── Legacy accessors (default CN) ────────────────────────

    public static final String MARKET_ANALYST = marketAnalyst(Market.CN);
    public static final String FUNDAMENTALS_ANALYST = fundamentalsAnalyst(
        Market.CN
    );
    public static final String NEWS_ANALYST = newsAnalyst(Market.CN);
    public static final String SENTIMENT_ANALYST = sentimentAnalyst(Market.CN);
    public static final String POLICY_ANALYST = policyAnalyst(Market.CN);
    public static final String LOCKUP_WATCHER = lockupWatcher(Market.CN);
    public static final String HOT_MONEY_TRACKER = hotMoneyTracker(Market.CN);
    public static final String RESEARCH_MANAGER = researchManager(Market.CN);
    public static final String DEBATE_PROMPT = debatePrompt(Market.CN);
    public static final String PORTFOLIO_MANAGER = portfolioManager(Market.CN);
}
