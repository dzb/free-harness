package com.jujin.agent.data.adapter;

import com.jujin.agent.data.*;
import com.jujin.agent.data.model.*;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.*;

/**
 * Xueqiu (雪球) sentiment adapter — community discussion posts
 * from a more value-investing-oriented user base than East Money Guba.
 */
public final class XueqiuSentimentAdapter implements SourceAdapter {

    private final NewsCache newsCache;
    private final XueqiuClient client;

    @Inject
    public XueqiuSentimentAdapter(XueqiuClient client, NewsCache newsCache) {
        this.client = client; this.newsCache = newsCache;
    }

    @Override public String name() { return "xueqiu-sentiment"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.SENTIMENT); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        String name = TickerResolver.resolve(code);
        String query = (name != null ? name : "") + " " + code;
        var posts = client.search(query);
        if (posts.isEmpty()) return List.of();
        return List.of(new DataItem(DataCategory.SENTIMENT, "xueqiu", "xueqiu", 7,
            Instant.now(), code, XueqiuClient.formatPosts(posts)));
    }
}
