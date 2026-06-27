package com.jujin.agent.data.adapter;

import com.jujin.agent.data.FundFlowClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Set;

public final class FundFlowAdapter implements SourceAdapter {

    private static final Logger log = LoggerFactory.getLogger(FundFlowAdapter.class);
    private final FundFlowClient client = new FundFlowClient();

    @Override public String name() { return "eastmoney-fundflow"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.FUND_FLOW); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }
    @Override public int priority() { return 0; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        try {
            var ff = client.fetch(code);
            var nb = client.fetchNorthboundNet();
            var text = FundFlowClient.format(ff, nb);
            if (text == null || text.isBlank()) return List.of();
            return List.of(new DataItem(DataCategory.FLOW, "fund-flow", "eastmoney", 7,
                Instant.now(), text));
        } catch (Exception e) {
            log.warn("Fund flow fetch failed: {}", e.getMessage());
            return List.of();
        }
    }
}
