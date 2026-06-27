package com.jujin.freeway.agent.data.adapter;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.data.model.*;
import com.jujin.freeway.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.util.*;

public final class EastMoneyFundamentalsAdapter implements SourceAdapter {

    private final FundamentalsClient client = new FundamentalsClient();

    @Override public String name() { return "eastmoney-fundamentals"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.FINANCIALS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }
    @Override public int priority() { return 0; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var indicators = client.fetch(code, market);
        if (indicators.isEmpty()) return List.of();
        return List.of(new DataItem(DataCategory.FUNDAMENTALS, "financials", "eastmoney", 8,
            Instant.now(), FundamentalsClient.format(indicators)));
    }
}
