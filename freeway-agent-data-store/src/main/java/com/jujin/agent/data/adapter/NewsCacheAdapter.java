package com.jujin.agent.data.adapter;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/** Adapter wrapping local NewsCache — provides date-filtered cached news. */
public final class NewsCacheAdapter implements SourceAdapter {

    private final NewsCache cache;

    @Inject
    public NewsCacheAdapter(NewsCache cache) { this.cache = cache; }

    @Override public String name() { return "news-cache"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.NEWS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        return List.of(); // cache-only adapter: real-time fetch returns empty
    }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market, LocalDate asOfDate) throws Exception {
        // Only returns data when asOfDate is set (backtest mode)
        if (asOfDate == null) return List.of();
        var articles = cache.query(code, asOfDate);
        if (articles.isEmpty()) return List.of();
        String content = "历史新闻 (截至 " + asOfDate + "):\n" + String.join("\n", articles);
        return List.of(new DataItem(DataCategory.NEWS, "cached-news", "news-cache", 8,
            Instant.now(), code, content));
    }
}
