package com.jujin.harness.data.adapter;

import com.jujin.harness.data.client.TencentQuoteClient;
import com.jujin.harness.data.GlobalQuote;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.model.DataCategory;
import com.jujin.harness.data.model.DataItem;
import com.jujin.harness.data.model.DataTopic;
import com.jujin.harness.data.spi.SourceAdapter;
import com.jujin.harness.data.StockIdentity;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Set;


public final class TencentQuoteAdapter implements SourceAdapter {

    private final TencentQuoteClient client;

    @Inject
    public TencentQuoteAdapter(TencentQuoteClient client) { this.client = client; }

    @Override public String name() { return "tencent-quote"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.QUOTE); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var q = client.fetchOne(StockIdentity.of(code, market));
        if (q == null || q.curPrice() == null) return List.of();
        return List.of(new DataItem(DataCategory.MARKET, "quote", "tencent", 9,
            Instant.now(), code, format(q)));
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
