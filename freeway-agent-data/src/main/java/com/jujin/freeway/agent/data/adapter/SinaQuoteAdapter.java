package com.jujin.freeway.agent.data.adapter;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.data.model.*;
import com.jujin.freeway.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.util.*;

public final class SinaQuoteAdapter implements SourceAdapter {

    private final UsQuoteClient client = new UsQuoteClient();

    @Override public String name() { return "sina-quote"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.QUOTE); }
    @Override public Set<Market> markets() { return Set.of(Market.US); }
    @Override public int priority() { return 1; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var q = client.fetchSina(code);
        if (q == null || q.curPrice() == null) return List.of();
        return List.of(new DataItem(DataCategory.MARKET, "quote", "sina", 7,
            Instant.now(), format(q)));
    }

    private static String format(GlobalQuote q) {
        return q.name() + " (" + q.code() + ") " + q.curPrice() + " USD\n"
            + (q.changePct() != null ? "涨跌: " + q.changePct() + "%\n" : "")
            + (q.pe() != null ? "PE: " + q.pe() + "\n" : "");
    }
}
