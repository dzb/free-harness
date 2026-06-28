package com.jujin.agent.data.adapter;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.FundamentalsCache;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.time.LocalDate;
import java.util.List;

/** Adapter wrapping local FundamentalsCache — provides date-filtered cached fundamentals. */
public final class FundamentalsCacheAdapter implements SourceAdapter {

    private final FundamentalsCache cache;

    public FundamentalsCacheAdapter() {
        this.cache = new FundamentalsCache(Path.of(System.getProperty("user.home"), ".freeway-agent"));
    }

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
            Instant.now(), "历史财务指标 (截至 " + asOfDate + "):\n" + content));
    }
}
