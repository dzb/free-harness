package com.jujin.agent.data.adapter;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/** Adapter wrapping local FinDataStore — provides date-filtered cached fundamentals. */
public final class FundamentalsCacheAdapter implements SourceAdapter {

    private final FinDataStore cache;

    @Inject
    public FundamentalsCacheAdapter(FinDataStore cache) { this.cache = cache; }

    @Override public String name() { return "fundamentals-cache"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.FINANCIALS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        return List.of(); // cache-only: real-time fetch returns empty
    }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market, LocalDate asOfDate) throws Exception {
        if (asOfDate == null) return List.of();
        String content = cache.query(code, asOfDate);
        if (content.isBlank()) return List.of();
        return List.of(new DataItem(DataCategory.FUNDAMENTALS, "cached-fundamentals", "fundamentals-cache", 8,
            Instant.now(), code, "历史财务指标 (截至 " + asOfDate + "):\n" + content));
    }
}
