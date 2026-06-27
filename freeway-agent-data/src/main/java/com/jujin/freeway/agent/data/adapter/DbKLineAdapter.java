package com.jujin.freeway.agent.data.adapter;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.data.db.KlineStore;
import com.jujin.freeway.agent.data.model.*;
import com.jujin.freeway.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

/** Fetches CN K-line from local H2 database. */
public final class DbKLineAdapter implements SourceAdapter {

    private final KlineStore repo;

    public DbKLineAdapter() {
        this.repo = new KlineStore(java.nio.file.Path.of(System.getProperty("user.home"), ".freeway-agent"));
    }

    @Override public String name() { return "db-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }
    @Override public int priority() { return 0; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var bars = repo.query(code, LocalDate.now().minusDays(60), LocalDate.now());
        if (bars.isEmpty()) return List.of();
        var sb = new StringBuilder("日K线 (最近" + bars.size() + "条, 来源: H2数据库):\n");
        int show = Math.min(bars.size(), 60);
        for (int i = Math.max(0, bars.size() - show); i < bars.size(); i++) {
            var b = bars.get(i);
            sb.append(b.date()).append(" O:").append(b.open()).append(" H:").append(b.high())
              .append(" L:").append(b.low()).append(" C:").append(b.close())
              .append(" V:").append(b.volume()).append("\n");
        }
        return List.of(new DataItem(DataCategory.MARKET, "kline", "h2-db", 8,
            Instant.now(), sb.toString()));
    }
}
