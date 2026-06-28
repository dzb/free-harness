package com.jujin.agent.data.adapter;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.UsKLineClient;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import org.slf4j.Logger;
import java.math.BigDecimal;
import java.time.temporal.ChronoField;
import org.slf4j.LoggerFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** Fetches US K-line from Sina Finance. Also aggregates daily→weekly/monthly. Persists to KlineStore. */
public final class SinaKLineAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(SinaKLineAdapter.class);

    private final UsKLineClient client = new UsKLineClient();
    private final KlineStore klineStore;

    public SinaKLineAdapter() { this.klineStore = null; }
    public SinaKLineAdapter(KlineStore klineStore) { this.klineStore = klineStore; }

    @Override public String name() { return "sina-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE, DataTopic.WEEKLY_KLINE, DataTopic.MONTHLY_KLINE); }
    @Override public Set<Market> markets() { return Set.of(Market.US); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var daily = client.fetch(code, 250); // fetch more for aggregation
        if (daily.isEmpty()) return List.of();
        // Persist daily K-line to local store
        if (klineStore != null) {
            try { klineStore.upsert(daily, code, Market.US); }
            catch (Exception e) { LOG.warn("Failed to persist US K-line for {}: {}", code, e.getMessage()); }
        }
        return switch (topic) {
            case KLINE -> {
                var content = DataUtils.formatKlineBars(daily, "日K线", "Sina Finance", 60);
                yield List.of(new DataItem(DataCategory.MARKET, "kline", "sina", 6,
                    Instant.now(), content));
            }
            case WEEKLY_KLINE, MONTHLY_KLINE -> {
                var aggregated = aggregate(daily, topic == DataTopic.WEEKLY_KLINE);
                String label = topic == DataTopic.WEEKLY_KLINE ? "周线" : "月线";
                var content = DataUtils.formatKlineBars(aggregated, label, "Sina Finance", 60);
                yield List.of(new DataItem(DataCategory.MARKET,
                    topic == DataTopic.WEEKLY_KLINE ? "weekly-kline" : "monthly-kline",
                    "sina", 6, Instant.now(), content));
            }
            default -> List.of();
        };
    }

    /** Aggregate daily bars into weekly or monthly. */
    private static List<UsKLineClient.UsKLine> aggregate(List<UsKLineClient.UsKLine> daily, boolean weekly) {
        if (daily.isEmpty()) return List.of();
        var result = new ArrayList<UsKLineClient.UsKLine>();
        var current = daily.get(0);
        BigDecimal open = current.open(), high = current.high(),
            low = current.low(), close = current.close();
        long volume = current.volume();
        int barWeek = current.date().get(ChronoField.ALIGNED_WEEK_OF_YEAR);
        int barMonth = current.date().getMonthValue();

        for (int i = 1; i < daily.size(); i++) {
            var b = daily.get(i);
            int w = b.date().get(ChronoField.ALIGNED_WEEK_OF_YEAR);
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
