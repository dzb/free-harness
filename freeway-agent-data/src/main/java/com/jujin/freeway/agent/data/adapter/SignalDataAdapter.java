package com.jujin.freeway.agent.data.adapter;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.data.model.*;
import com.jujin.freeway.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.util.*;

/** Covers dragon tiger, consensus, concept blocks, industry ranking, hot stocks. */
public final class SignalDataAdapter implements SourceAdapter {

    private final SignalDataClient client = new SignalDataClient();

    @Override public String name() { return "eastmoney-signals"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.SIGNALS, DataTopic.INDUSTRY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }
    @Override public int priority() { return 0; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var items = new ArrayList<DataItem>();
        var now = Instant.now();
        switch (topic) {
            case SIGNALS -> {
                try {
                    var lhb = client.fetchDragonTigerBoard(code, 30);
                    if (!lhb.isEmpty()) items.add(new DataItem(DataCategory.FLOW, "dragon-tiger",
                        "eastmoney", 6, now, SignalDataClient.formatDragonTiger(lhb)));
                } catch (Exception ignored) {}
                try {
                    var eps = client.fetchConsensus(code);
                    if (!eps.isEmpty()) items.add(new DataItem(DataCategory.FUNDAMENTALS, "consensus",
                        "eastmoney", 7, now, SignalDataClient.formatConsensus(eps)));
                } catch (Exception ignored) {}
                try {
                    var cb = client.fetchConceptBlocks(code);
                    if (!cb.isEmpty()) items.add(new DataItem(DataCategory.CONTEXT, "concept",
                        "eastmoney", 5, now, SignalDataClient.formatBlocks(cb)));
                } catch (Exception ignored) {}
            }
            case INDUSTRY -> {
                try {
                    var ir = client.fetchIndustryRanking();
                    if (!ir.isEmpty()) items.add(new DataItem(DataCategory.CONTEXT, "industry",
                        "eastmoney", 6, now, SignalDataClient.formatIndustryRanking(ir)));
                } catch (Exception ignored) {}
                try {
                    var hs = client.fetchHotStocks();
                    if (!hs.isEmpty()) items.add(new DataItem(DataCategory.CONTEXT, "hot-stocks",
                        "eastmoney", 5, now, SignalDataClient.formatHotStocks(hs)));
                } catch (Exception ignored) {}
            }
        }
        return items;
    }
}
