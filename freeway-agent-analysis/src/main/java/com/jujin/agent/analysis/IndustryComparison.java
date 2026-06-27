package com.jujin.agent.analysis;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.model.DataTopic;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Compares a stock against its industry peers using DataFeed.
 */
public final class IndustryComparison {

    private static final Logger LOG = LoggerFactory.getLogger(IndustryComparison.class);

    private final com.jujin.agent.data.DataFeed dataFeed;

    public IndustryComparison(com.jujin.agent.data.DataFeed dataFeed) {
        this.dataFeed = dataFeed;
    }

    public Map<String, Object> compare(String code, Market market) {
        var result = new LinkedHashMap<String, Object>();
        // Quote
        try {
            var items = dataFeed.fetch(DataTopic.QUOTE, code, market);
            if (!items.isEmpty()) {
                result.put("stock", code);
                result.put("quote", items.get(0).headline());
            }
        } catch (Exception e) {
            LOG.debug("IndustryComparison quote fetch failed for {}: {}", code, e.getMessage());
        }

        // Industry ranking
        try {
            var items = dataFeed.fetch(DataTopic.INDUSTRY, code, market);
            if (!items.isEmpty()) {
                result.put("industryContext", items.get(0).content());
            }
        } catch (Exception e) {
            LOG.debug("IndustryComparison industry fetch failed for {}: {}", code, e.getMessage());
        }

        // Concept blocks
        try {
            var items = dataFeed.fetch(DataTopic.SIGNALS, code, market);
            for (var item : items) {
                if ("concept".equals(item.subCategory())) {
                    result.put("concepts", item.content());
                    break;
                }
            }
        } catch (Exception e) {
            LOG.debug("IndustryComparison signal fetch failed for {}: {}", code, e.getMessage());
        }

        result.put("market", market.name());
        return result;
    }
}
