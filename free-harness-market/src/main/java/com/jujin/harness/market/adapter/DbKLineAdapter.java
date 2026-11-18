package com.jujin.harness.market.adapter;

import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataCategory;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.spi.SourceAdapter;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * Fetches CN K-line from the local H2 store (KLineStore).
 * Cache-only adapter — aligns with {@code CachedDataReader.loadKLine}: last trading day
 * reference + 250-bar window（只服务 A 股本地库）。
 */
public final class DbKLineAdapter implements SourceAdapter {

    private final KLineStore repo;

    @Inject
    public DbKLineAdapter(KLineStore repo) { this.repo = repo; }

    // package-private zero-arg for deserialization
    DbKLineAdapter() { this.repo = null; }

    @Override public String name() { return "db-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var ref = com.jujin.harness.market.TradingCalendar.adjustToLastTradingDay(com.jujin.harness.market.TimeUtils.nowCn(), Market.CN);
        var bars = repo.query(code, ref.minusDays(250), ref);
        if (bars.isEmpty()) return List.of();
        var content = DataUtils.formatKLineBars(bars, "日K线", "本地存储", 250);
        return List.of(new DataItem(DataCategory.MARKET, "kline", "db-kline", 8,
            Instant.now(), code, content));
    }
}