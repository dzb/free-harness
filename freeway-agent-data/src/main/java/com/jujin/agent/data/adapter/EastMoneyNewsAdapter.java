package com.jujin.agent.data.adapter;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.NewsClient;
import com.jujin.agent.data.db.NewsCache;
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

public final class EastMoneyNewsAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(EastMoneyNewsAdapter.class);

    private final NewsClient client;
    private final NewsCache cache;

    @Inject
    public EastMoneyNewsAdapter(NewsClient client, NewsCache cache) {
        this.client = client; this.cache = cache;
    }

    @Override public String name() { return "eastmoney-news"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.NEWS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var articles = client.fetch(code, code, market);
        if (articles.isEmpty()) return List.of();
        // Persist to local cache for backtest replay
        if (cache != null) {
            try { cache.append(code, articles, LocalDate.now()); }
            catch (Exception e) { LOG.warn("NewsCache append failed for {}: {}", code, e.getMessage()); }
        }
        return List.of(new DataItem(DataCategory.NEWS, "news", "eastmoney", 6,
            Instant.now(), code, NewsClient.formatArticles(articles)));
    }
}
