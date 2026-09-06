package com.jujin.harness.analyst.prompt;

import com.jujin.harness.analyst.AnalyseGraph;
import com.jujin.harness.analyst.analyst.Analyst;
import com.jujin.harness.data.Market;


/**
 * Shared prompt helpers used across multiple nodes.
 *
 * <p>Role-specific prompts have moved into their owning classes:
 * analysts → {@code *.analyst.*Analyst.prompt()},
 * debate → {@code *.debate.*.prompt()},
 * manager → {@code *.manager.*.prompt()},
 * plan/trader/PM → {@code AnalyseGraph}.
 */
public final class MarketLabels {

    private MarketLabels() {}

    public static String marketLabel(Market m) {
        return switch (m) {
            case US -> "US stock";
            case HK -> "HK stock";
            case CN -> "A-shares";
        };
    }

    public static String currencyLabel(Market m) {
        return switch (m) {
            case US -> "USD";
            case HK -> "HKD";
            case CN -> "CNY";
        };
    }
}
