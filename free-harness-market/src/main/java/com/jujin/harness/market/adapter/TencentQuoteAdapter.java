package com.jujin.harness.market.adapter;

import com.jujin.harness.market.client.TencentQuoteClient;
import com.jujin.harness.market.GlobalQuote;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataCategory;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.spi.SourceAdapter;
import com.jujin.harness.market.StockIdentity;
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
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var q = client.fetchOne(StockIdentity.of(code, market));
        if (q == null || q.curPrice() == null) return List.of();
        return List.of(new DataItem(DataCategory.MARKET, "quote", "tencent", 9,
            Instant.now(), code, format(q)));
    }

    private static String format(GlobalQuote q) {
        return q.toLlmCompactText();   // 单源 GlobalQuote（轮次 2）
    }
}
