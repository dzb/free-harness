package com.jujin.agent.data.model;

/** High-level data classification for credibility weighting and analyst routing. */
public enum DataCategory {
    MARKET,         // 行情 — quotes, K-line, technical indicators
    FUNDAMENTALS,   // 基本面 — financial statements, key metrics, valuation
    NEWS,           // 正规媒体 — formal financial news (high credibility)
    SENTIMENT,      // 社区情绪 — retail forums, social media (low credibility)
    FLOW,           // 资金面 — capital flow, northbound, dragon tiger board
    POLICY,         // 政策 — regulatory announcements, industry policy
    CONTEXT         // 市场环境 — industry ranking, hot stocks, concept blocks
}
