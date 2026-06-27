package com.jujin.freeway.agent.data.adapter;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.data.model.*;
import com.jujin.freeway.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.util.*;

public final class FundFlowAdapter implements SourceAdapter {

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
        } catch (Exception e) { return List.of(); }
    }
}
