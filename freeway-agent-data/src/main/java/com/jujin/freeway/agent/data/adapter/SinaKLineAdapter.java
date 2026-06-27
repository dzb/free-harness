package com.jujin.freeway.agent.data.adapter;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.data.model.*;
import com.jujin.freeway.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.util.*;

/** Fetches US K-line from Sina Finance. */
public final class SinaKLineAdapter implements SourceAdapter {

    private final UsKLineClient client = new UsKLineClient();

    @Override public String name() { return "sina-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE); }
    @Override public Set<Market> markets() { return Set.of(Market.US); }
    @Override public int priority() { return 0; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var bars = client.fetch(code, 60);
        if (bars.isEmpty()) return List.of();
        var sb = new StringBuilder("日K线 (最近" + bars.size() + "条, 来源: Sina Finance):\n");
        for (var b : bars)
            sb.append(b.date()).append(" O:").append(b.open()).append(" H:").append(b.high())
              .append(" L:").append(b.low()).append(" C:").append(b.close())
              .append(" V:").append(b.volume()).append("\n");
        return List.of(new DataItem(DataCategory.MARKET, "kline", "sina", 6,
            Instant.now(), sb.toString()));
    }
}
