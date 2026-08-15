package com.jujin.agent.data.adapter;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.client.NewsClient;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.List;
import java.util.Set;

public final class GubaSentimentAdapter implements SourceAdapter {

    private final NewsClient client;

    @Inject
    public GubaSentimentAdapter(NewsClient client) {
        this.client = client;
    }

    @Override public String name() { return "guba-sentiment"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.SENTIMENT); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var posts = client.fetchGuba(code, code);
        if (posts.isEmpty()) return List.of();
        return List.of(new DataItem(DataCategory.SENTIMENT, "guba", "eastmoney-guba", 3,
            Instant.now(), code, NewsClient.formatGuba(posts)));
    }
}
