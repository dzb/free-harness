package com.jujin.agent.data.adapter;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * Fetches CN K-line from local binary store.
 */
public final class DbKLineAdapter implements SourceAdapter {

    private final KlineStore repo;

    @Inject
    public DbKLineAdapter(KlineStore repo) { this.repo = repo; }

    // package-private zero-arg for deserialization
    DbKLineAdapter() { this.repo = null; }

    @Override public String name() { return "db-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var bars = repo.query(code, LocalDate.now().minusDays(60), LocalDate.now());
        if (bars.isEmpty()) return List.of();
        var content = DataUtils.formatKlineBars(bars, "日K线", "本地存储", 60);
        return List.of(new DataItem(DataCategory.MARKET, "kline", "db-kline", 8,
            Instant.now(), code, content));
    }
}