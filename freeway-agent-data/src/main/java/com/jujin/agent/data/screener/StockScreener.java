package com.jujin.agent.data.screener;

import com.jujin.agent.data.GlobalQuote;
import java.util.List;
import java.util.List;

/**
 * Pluggable stock screening strategy.
 */
public interface StockScreener {

    /** Human-readable name shown in UI and result explanations. */
    String name();

    /** Run this screener against a list of quotes and return scored matches. */
    List<ScoringSignal> screen(List<GlobalQuote> quotes);
}
