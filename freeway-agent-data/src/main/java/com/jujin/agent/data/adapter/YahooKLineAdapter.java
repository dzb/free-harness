package com.jujin.agent.data.adapter;

import com.jujin.agent.data.HkKLineClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** Fetches HK K-line from Yahoo Finance v8 chart API. */
public final class YahooKLineAdapter implements SourceAdapter {

    private final HkKLineClient client = new HkKLineClient();

    @Override public String name() { return "yahoo-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE); }
    @Override public Set<Market> markets() { return Set.of(Market.HK); }
    @Override public int priority() { return 0; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var bars = client.fetchHk(code, "6mo");
        if (bars.isEmpty()) return List.of();
        var sb = new StringBuilder("日K线 (最近" + bars.size() + "条, 来源: Yahoo Finance):\n");
        for (var b : bars)
            sb.append(b.toOhlcvString()).append("\n");
        return List.of(new DataItem(DataCategory.MARKET, "kline", "yahoo", 6,
            Instant.now(), sb.toString()));
    }
}
