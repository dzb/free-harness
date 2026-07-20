package com.jujin.agent.data.adapter;

import com.jujin.agent.data.GlobalQuote;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.UsQuoteClient;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.List;
import java.util.Set;

public final class SinaQuoteAdapter implements SourceAdapter {

    private final UsQuoteClient client;

    @Inject
    public SinaQuoteAdapter(UsQuoteClient client) { this.client = client; }

    @Override public String name() { return "sina-quote"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.QUOTE); }
    @Override public Set<Market> markets() { return Set.of(Market.US); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var q = client.fetchSina(code);
        if (q == null || q.curPrice() == null) return List.of();
        return List.of(new DataItem(DataCategory.MARKET, "quote", "sina", 7,
            Instant.now(), code, format(q)));
    }

    private static String format(GlobalQuote q) {
        return q.name() + " (" + q.code() + ") " + q.curPrice() + " USD\n"
            + (q.changePct() != null ? "涨跌: " + q.changePct() + "%\n" : "")
            + (q.pe() != null ? "PE: " + q.pe() + "\n" : "");
    }
}
