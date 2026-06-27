package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.data.indicator.RiskMetrics;
import com.jujin.freeway.agent.data.model.*;

import java.math.BigDecimal;
import java.util.*;

/**
 * Compares a stock against its industry peers using DataSource.
 */
public final class IndustryComparison {

    private final com.jujin.freeway.agent.data.spi.DataSource dataSource;

    public IndustryComparison(com.jujin.freeway.agent.data.spi.DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public Map<String, Object> compare(String code, Market market) {
        var result = new LinkedHashMap<String, Object>();
        // Quote
        try {
            var items = dataSource.fetch(DataTopic.QUOTE, code, market);
            if (!items.isEmpty()) {
                result.put("stock", code);
                result.put("quote", items.get(0).headline());
            }
        } catch (Exception ignored) {}

        // Industry ranking
        try {
            var items = dataSource.fetch(DataTopic.INDUSTRY, code, market);
            if (!items.isEmpty()) {
                result.put("industryContext", items.get(0).content());
            }
        } catch (Exception ignored) {}

        // Concept blocks
        try {
            var items = dataSource.fetch(DataTopic.SIGNALS, code, market);
            for (var item : items) {
                if ("concept".equals(item.subCategory())) {
                    result.put("concepts", item.content());
                    break;
                }
            }
        } catch (Exception ignored) {}

        result.put("market", market.name());
        return result;
    }
}
