package com.jujin.agent.data.adapter;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.NewsClient;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.util.List;
import java.util.Set;

public final class EastMoneyNewsAdapter implements SourceAdapter {

    private final NewsClient client = new NewsClient();

    @Override public String name() { return "eastmoney-news"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.NEWS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }
    @Override public int priority() { return 0; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var articles = client.fetch(code, code, market);
        if (articles.isEmpty()) return List.of();
        return List.of(new DataItem(DataCategory.NEWS, "news", "eastmoney", 6,
            Instant.now(), NewsClient.formatArticles(articles)));
    }
}
