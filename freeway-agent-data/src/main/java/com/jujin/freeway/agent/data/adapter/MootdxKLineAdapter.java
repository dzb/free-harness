package com.jujin.freeway.agent.data.adapter;

import com.jujin.freeway.agent.data.Market;
import com.jujin.freeway.agent.data.MootdxClient;
import com.jujin.freeway.agent.data.model.*;
import com.jujin.freeway.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.util.*;

/** Fetches weekly/monthly K-line via TDX protocol (mootdx TCP). CN only. */
public final class MootdxKLineAdapter implements SourceAdapter {

    private final MootdxClient client = new MootdxClient();

    @Override public String name() { return "mootdx-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.WEEKLY_KLINE, DataTopic.MONTHLY_KLINE); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }
    @Override public int priority() { return 0; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var period = topic == DataTopic.WEEKLY_KLINE
            ? MootdxClient.Period.WEEKLY : MootdxClient.Period.MONTHLY;
        var bars = client.kline(code, period, 120);
        if (bars.isEmpty()) return List.of();
        String label = topic == DataTopic.WEEKLY_KLINE ? "周线" : "月线";
        var sb = new StringBuilder(label + " (最近" + bars.size() + "条, 来源: TDX/mootdx):\n");
        int show = Math.min(bars.size(), 60);
        for (int i = Math.max(0, bars.size() - show); i < bars.size(); i++) {
            var b = bars.get(i);
            sb.append(b.date()).append(" O:").append(b.open()).append(" H:").append(b.high())
              .append(" L:").append(b.low()).append(" C:").append(b.close())
              .append(" V:").append(b.volume()).append("\n");
        }
        return List.of(new DataItem(DataCategory.MARKET,
            topic == DataTopic.WEEKLY_KLINE ? "weekly-kline" : "monthly-kline",
            "mootdx", 8, Instant.now(), sb.toString()));
    }
}
