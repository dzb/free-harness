package com.jujin.agent.data.model;

/**
 * Stable query topics the diagnosis engine uses to request data from the DataFeed.
 */
public enum DataTopic {
    QUOTE,         // Real-time price snapshot
    KLINE_DAILY,         // Daily OHLCV bars
    KLINE_WEEKLY,  // Weekly OHLCV bars
    KLINE_MONTHLY, // Monthly OHLCV bars
    NEWS,          // Financial news articles
    FINANCIALS,    // Financial statements + key metrics
    SENTIMENT,     // Social/community sentiment
    FUND_FLOW,     // Capital flow, northbound money
    SIGNALS,       // Dragon tiger, consensus, concept blocks
    INDUSTRY,      // Industry ranking, hot stocks
    POLICY         // Regulatory announcements, corporate disclosures
}
