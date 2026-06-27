package com.jujin.freeway.agent.data.adapter;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.data.model.*;
import com.jujin.freeway.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.util.*;

/** Fetches US K-line from Sina Finance. Also aggregates daily→weekly/monthly. */
public final class SinaKLineAdapter implements SourceAdapter {

    private final UsKLineClient client = new UsKLineClient();

    @Override public String name() { return "sina-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE, DataTopic.WEEKLY_KLINE, DataTopic.MONTHLY_KLINE); }
    @Override public Set<Market> markets() { return Set.of(Market.US); }
    @Override public int priority() { return 0; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var daily = client.fetch(code, 250); // fetch more for aggregation
        if (daily.isEmpty()) return List.of();
        return switch (topic) {
            case KLINE -> {
                var sb = new StringBuilder("日K线 (最近" + Math.min(daily.size(), 60) + "条, 来源: Sina Finance):\n");
                int n = Math.min(daily.size(), 60);
                for (int i = daily.size() - n; i < daily.size(); i++) {
                    var b = daily.get(i);
                    sb.append(b.date()).append(" O:").append(b.open()).append(" H:").append(b.high())
                      .append(" L:").append(b.low()).append(" C:").append(b.close())
                      .append(" V:").append(b.volume()).append("\n");
                }
                yield List.of(new DataItem(DataCategory.MARKET, "kline", "sina", 6,
                    Instant.now(), sb.toString()));
            }
            case WEEKLY_KLINE, MONTHLY_KLINE -> {
                var aggregated = aggregate(daily, topic == DataTopic.WEEKLY_KLINE);
                String label = topic == DataTopic.WEEKLY_KLINE ? "周线" : "月线";
                var sb = new StringBuilder(label + " (从日线聚合, 最近" + aggregated.size() + "条, 来源: Sina Finance):\n");
                int n = Math.min(aggregated.size(), 60);
                for (int i = aggregated.size() - n; i < aggregated.size(); i++) {
                    var b = aggregated.get(i);
                    sb.append(b.date()).append(" O:").append(b.open()).append(" H:").append(b.high())
                      .append(" L:").append(b.low()).append(" C:").append(b.close())
                      .append(" V:").append(b.volume()).append("\n");
                }
                yield List.of(new DataItem(DataCategory.MARKET,
                    topic == DataTopic.WEEKLY_KLINE ? "weekly-kline" : "monthly-kline",
                    "sina", 6, Instant.now(), sb.toString()));
            }
            default -> List.of();
        };
    }

    /** Aggregate daily bars into weekly or monthly. */
    private static List<UsKLineClient.UsKLine> aggregate(List<UsKLineClient.UsKLine> daily, boolean weekly) {
        if (daily.isEmpty()) return List.of();
        var result = new ArrayList<UsKLineClient.UsKLine>();
        var current = daily.get(0);
        java.math.BigDecimal open = current.open(), high = current.high(),
            low = current.low(), close = current.close();
        long volume = current.volume();
        int barWeek = current.date().get(java.time.temporal.ChronoField.ALIGNED_WEEK_OF_YEAR);
        int barMonth = current.date().getMonthValue();

        for (int i = 1; i < daily.size(); i++) {
            var b = daily.get(i);
            int w = b.date().get(java.time.temporal.ChronoField.ALIGNED_WEEK_OF_YEAR);
            int m = b.date().getMonthValue();
            boolean newBar = weekly ? (w != barWeek) : (m != barMonth);
            if (newBar) {
                result.add(new UsKLineClient.UsKLine(current.date(), open, high, low, close, volume));
                open = b.open(); high = b.high(); low = b.low(); volume = b.volume();
                barWeek = w; barMonth = m;
            } else {
                if (b.high().compareTo(high) > 0) high = b.high();
                if (b.low().compareTo(low) < 0) low = b.low();
                volume += b.volume();
            }
            close = b.close();
            current = b;
        }
        result.add(new UsKLineClient.UsKLine(current.date(), open, high, low, close, volume));
        return result;
    }
}
