package com.jujin.harness.market.adapter;

import com.jujin.harness.market.client.NewsClient;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataCategory;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.spi.SourceAdapter;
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
