package com.jujin.agent.data.adapter;

import com.jujin.agent.data.InfowayClient;
import com.jujin.agent.data.Market;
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
 * Infoway market sentiment & industry leaders adapter.
 *
 * <p>Provides market temperature (0-100 valuation/sentiment score) and
 * leading industry sectors. Registered under CONTEXT category for use
 * by PolicyAnalyst and SentimentAnalyst.
 */
public final class InfowayMarketSentimentAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(InfowayMarketSentimentAdapter.class);

    private final InfowayClient client;

    @Inject
    public InfowayMarketSentimentAdapter(InfowayClient client) {
        this.client = client;
    }

    @Override public String name() { return "infoway-market-sentiment"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.INDUSTRY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }

    @Override
    public boolean isEnabled() { return client.isAvailable(); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        if (!client.isAvailable()) return List.of();

        var items = new ArrayList<DataItem>();
        var now = Instant.now();

        // Market temperature
        try {
            var temp = client.fetchMarketTemperature(market);
            if (temp != null) {
                String content = String.format("市场温度: %.1f/100 | 评估: %s | 市场: %s",
                    temp.temperature(), temp.assessment(), temp.market());
                items.add(new DataItem(DataCategory.CONTEXT, "market-temperature",
                    "infoway", 7, now, null, content));
            }
        } catch (Exception e) {
            LOG.debug("Infoway temperature failed for {}: {}", market, e.getMessage());
        }

        // Leading industries
        try {
            var leaders = client.fetchLeadingIndustries(market, 5);
            if (!leaders.isEmpty()) {
                var sb = new StringBuilder("=== 领先行业 (Infoway) ===\n");
                for (var l : leaders) {
                    sb.append(l.industryName())
                      .append(" | 涨幅: ").append(String.format("%.2f%%", l.changePercent() != null ? l.changePercent() : 0))
                      .append(" | 领涨: ").append(l.leaderStock())
                      .append(" (").append(String.format("%.2f%%", l.leaderChangePercent() != null ? l.leaderChangePercent() : 0)).append(")\n");
                }
                items.add(new DataItem(DataCategory.CONTEXT, "industry-leaders",
                    "infoway", 7, now, null, sb.toString()));
            }
        } catch (Exception e) {
            LOG.debug("Infoway industry leaders failed for {}: {}", market, e.getMessage());
        }

        return items;
    }
}
