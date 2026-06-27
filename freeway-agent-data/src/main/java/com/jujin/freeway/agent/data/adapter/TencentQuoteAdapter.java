package com.jujin.freeway.agent.data.adapter;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.data.model.*;
import com.jujin.freeway.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.util.*;

public final class TencentQuoteAdapter implements SourceAdapter {

    private final TencentQuoteClient client = new TencentQuoteClient();

    @Override public String name() { return "tencent-quote"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.QUOTE); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }
    @Override public int priority() { return 0; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var q = client.fetchOne(code, market);
        if (q == null || q.curPrice() == null) return List.of();
        return List.of(new DataItem(DataCategory.MARKET, "quote", "tencent", 9,
            Instant.now(), format(q)));
    }

    private static String format(GlobalQuote q) {
        var sb = new StringBuilder();
        sb.append(q.name()).append(" (").append(q.code()).append(") ")
          .append(q.curPrice()).append(" ").append(q.market().name()).append("\n");
        if (q.changePctComputed() != null) sb.append("涨跌: ").append(q.changePctComputed()).append("%\n");
        if (q.pe() != null) sb.append("PE: ").append(q.pe()).append("\n");
        if (q.pb() != null) sb.append("PB: ").append(q.pb()).append("\n");
        if (q.marketCap() != null) sb.append("市值: ").append(q.marketCap()).append("\n");
        if (q.high52w() != null) sb.append("52周: ").append(q.low52w()).append("-").append(q.high52w()).append("\n");
        return sb.toString();
    }
}
