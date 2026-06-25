package com.jujin.freeway.agent.data.screener;

import com.jujin.freeway.agent.data.StockQuote;
import java.util.List;

/**
 * Pluggable stock screening strategy.
 * <p>
 * Each implementation is a focused signal producer (e.g. MA golden cross,
 * low PE, volume breakout). The agent combines multiple screeners to answer
 * complex queries like "find undervalued stocks breaking out of consolidation."
 * <p>
 * Bind via {@code binder.contribute(StockScreener.class).add(myScreener)}.
 */
public interface StockScreener {

    /** Human-readable name shown in UI and result explanations. */
    String name();

    /** Run this screener against a list of quotes and return scored matches. */
    List<ScoringSignal> screen(List<StockQuote> quotes);
}
