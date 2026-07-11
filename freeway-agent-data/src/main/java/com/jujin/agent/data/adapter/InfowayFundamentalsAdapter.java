package com.jujin.agent.data.adapter;

import com.jujin.agent.data.InfowayClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Infoway financial data adapter — valuation statistics + income statement.
 *
 * <p>Provides structured PE/PB/ROE/PS and revenue/profit data as a fallback
 * (credibility 7) alongside the East Money fundamentals (credibility 8).
 * Requires {@code INFOWAY_API_KEY} env/sysprop; gracefully disables when unset.
 */
public final class InfowayFundamentalsAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(InfowayFundamentalsAdapter.class);

    private final InfowayClient client;

    @Inject
    public InfowayFundamentalsAdapter(InfowayClient client) {
        this.client = client;
    }

    @Override public String name() { return "infoway-fundamentals"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.FINANCIALS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }

    @Override
    public boolean isEnabled() { return client.isAvailable(); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        if (!client.isAvailable()) return List.of();

        var items = new ArrayList<DataItem>();
        var now = Instant.now();

        // 1. Valuation statistics (PE, PB, ROE, etc.)
        try {
            var stats = client.fetchStatistics(StockIdentity.of(code, market));
            if (!stats.isEmpty()) {
                items.add(new DataItem(DataCategory.FUNDAMENTALS, "valuation",
                    "infoway", 7, now, code, InfowayClient.formatStats(stats)));
            }
        } catch (Exception e) {
            LOG.debug("Infoway statistics failed for {}: {}", code, e.getMessage());
        }

        // 2. Income statement
        try {
            var income = client.fetchIncomeStatement(StockIdentity.of(code, market));
            if (!income.isEmpty()) {
                items.add(new DataItem(DataCategory.FUNDAMENTALS, "income",
                    "infoway", 7, now, code, InfowayClient.formatIncome(income)));
            }
        } catch (Exception e) {
            LOG.debug("Infoway income statement failed for {}: {}", code, e.getMessage());
        }

        return items;
    }
}
