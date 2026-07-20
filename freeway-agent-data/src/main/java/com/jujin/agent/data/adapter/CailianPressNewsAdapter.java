package com.jujin.agent.data.adapter;

import com.jujin.agent.data.CailianPressClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Cailian Press (财联社) global financial news wire.
 * Primary news source for CN — faster than East Money for breaking news.
 * No per-stock caching because it returns general market-wide news.
 */
public final class CailianPressNewsAdapter implements SourceAdapter {

    private final NewsCache newsCache;
    private final CailianPressClient client;

    @Inject
    public CailianPressNewsAdapter(CailianPressClient client, NewsCache newsCache) {
        this.client = client; this.newsCache = newsCache;
    }

    @Override public String name() { return "cailian-news"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.NEWS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var articles = client.fetch(50);
        if (articles.isEmpty()) return List.of();
        return List.of(new DataItem(DataCategory.NEWS, "cailian", "cailian", 9,
            Instant.now(), code, CailianPressClient.format(articles)));
    }
}
