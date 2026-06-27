package com.jujin.freeway.agent.data.adapter;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.data.model.*;
import com.jujin.freeway.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.util.*;

public final class GubaSentimentAdapter implements SourceAdapter {

    private final NewsClient client = new NewsClient();

    @Override public String name() { return "guba-sentiment"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.SENTIMENT); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }
    @Override public int priority() { return 0; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var posts = client.fetchGuba(code, code);
        if (posts.isEmpty()) return List.of();
        return List.of(new DataItem(DataCategory.SENTIMENT, "guba", "eastmoney-guba", 3,
            Instant.now(), NewsClient.formatGuba(posts)));
    }
}
