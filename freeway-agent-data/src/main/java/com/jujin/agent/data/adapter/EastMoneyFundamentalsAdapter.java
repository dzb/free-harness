package com.jujin.agent.data.adapter;

import com.jujin.agent.data.FundamentalsClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Set;

public final class EastMoneyFundamentalsAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(EastMoneyFundamentalsAdapter.class);

    private final FundamentalsClient client;
    private final FinDataStore finDataStore;

    @Inject
    public EastMoneyFundamentalsAdapter(FundamentalsClient client, FinDataStore finDataStore) {
        this.client = client; this.finDataStore = finDataStore;
    }

    @Override public String name() { return "eastmoney-fundamentals"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.FINANCIALS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var indicators = client.fetch(StockIdentity.of(code, market));
        if (indicators.isEmpty()) return List.of();
        // Persist to local cache for backtest replay
        if (finDataStore != null) {
            try { finDataStore.append(code, indicators); }
            catch (Exception e) { LOG.warn("FinDataStore append failed for {}: {}", code, e.getMessage()); }
        }
        return List.of(new DataItem(DataCategory.FUNDAMENTALS, "financials", "eastmoney", 8,
            Instant.now(), code, FundamentalsClient.format(indicators)));
    }
}
