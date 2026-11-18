package com.jujin.harness.diagnosis.prompt;

import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.role.Analyst;
import com.jujin.harness.market.Market;

/**
 * Shared prompt helpers used across multiple nodes.
 *
 * <p>Role-specific prompts have moved into their owning classes:
 * analysts → {@code *.analyst.*Analyst.prompt()},
 * debate → {@code *.debate.*.prompt()},
 * manager → {@code *.manager.*.prompt()},
 * plan/trader/PM → {@code DiagnosisGraph}.
 */
public final class MarketLabels {

    private MarketLabels() {}

    public static String marketLabel(Market m) {
        return "A-shares";
    }

    public static String currencyLabel(Market m) {
        return "CNY";
    }
}
