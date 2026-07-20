package com.jujin.agent.data.adapter;

import com.jujin.agent.data.FundFlowClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.FundFlowCache;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

public final class FundFlowAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(FundFlowAdapter.class);
    private final FundFlowCache flowCache;
    private final FundFlowClient client;

    @Inject
    public FundFlowAdapter(FundFlowClient client, FundFlowCache flowCache) {
        this.client = client; this.flowCache = flowCache;
    }

    @Override public String name() { return "eastmoney-fundflow"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.FUND_FLOW); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        try {
            var ff = client.fetch(code);
            var nb = client.fetchNorthboundNet();
            if (ff == null) return List.of();
            var text = FundFlowClient.format(ff, nb);
            if (text == null || text.isBlank() || text.contains("暂不可用")) return List.of();
            if (flowCache != null) {
                try { flowCache.append(code, text, LocalDate.now()); }
                catch (Exception e) { /* best-effort persist */ }
            }
            return List.of(new DataItem(DataCategory.FLOW, "fund-flow", "eastmoney", 7,
                Instant.now(), code, text));
        } catch (Exception e) {
            LOG.warn("Fund flow fetch failed: {}", e.getMessage());
            return List.of();
        }
    }
}
