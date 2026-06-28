package com.jujin.agent.data.adapter;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.time.LocalDate;
import java.util.List;

/**
 * Fetches CN K-line from local binary store.
 */
public final class DbKLineAdapter implements SourceAdapter {

    private final KlineStore repo;

    public DbKLineAdapter() {
        this.repo = new KlineStore(Path.of(
                System.getProperty("user.home"), ".freeway-agent"));
    }

    @Override public String name() { return "db-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var bars = repo.query(code, LocalDate.now().minusDays(60), LocalDate.now());
        if (bars.isEmpty()) return List.of();
        var content = DataUtils.formatKlineBars(bars, "日K线", "本地存储", 60);
        return List.of(new DataItem(DataCategory.MARKET, "kline", "db-kline", 8,
            Instant.now(), content));
    }
}