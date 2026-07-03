package com.jujin.agent.data.db;

import com.jujin.agent.data.AgentEvent;
import com.jujin.agent.data.MootdxClient;
import com.jujin.agent.data.MootdxClient.KLineEntry;
import com.jujin.freeway.ioc.EventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Periodically collects K-line data and stores it in the local database.
 * Incremental: only fetches bars newer than the latest stored date.
 * Publishes progress events to EventBus when available.
 */
public final class DataCollector {

    private static final Logger LOG = LoggerFactory.getLogger(DataCollector.class);

    private final MootdxClient mootdx;
    private final KlineStore repo;
    private final Set<String> watchlist;
    private final EventBus eventBus;

    public DataCollector(MootdxClient mootdx, KlineStore repo, Set<String> watchlist) {
        this(mootdx, repo, watchlist, null);
    }

    public DataCollector(MootdxClient mootdx, KlineStore repo, Set<String> watchlist, EventBus eventBus) {
        this.mootdx = Objects.requireNonNull(mootdx, "mootdx");
        this.repo = Objects.requireNonNull(repo, "repo");
        this.watchlist = new HashSet<>(watchlist);
        this.eventBus = eventBus;
    }

    /** Collect K-line for all watched stocks. Returns total bars upserted. */
    public int collectAll() {
        if (eventBus != null) eventBus.publish(new AgentEvent.DataCollectStarted(watchlist.size()));
        int total = 0, i = 0;
        for (String code : watchlist) {
            try {
                int n = collectIncremental(code, 300);
                total += n;
                i++;
                if (eventBus != null) eventBus.publish(
                    new AgentEvent.DataCollectProgress(code, i, watchlist.size(), null));
            } catch (Exception e) {
                LOG.warn("Failed to collect K-line for {}", code, e);
                if (eventBus != null)
                    eventBus.publish(new AgentEvent.DataCollectFailed(
                        "采集 " + code + " 失败: " + e.getMessage()));
            }
        }
        LOG.info("Collected {} K-line bars across {} stocks", total, watchlist.size());
        if (eventBus != null) eventBus.publish(new AgentEvent.DataCollectDone(total, watchlist.size()));
        return total;
    }

    /** Fetch and store K-line for a single stock, only newer than stored. */
    int collectIncremental(String code, int maxBars) throws IOException {
        var latest = repo.latestDate(code);
        List<KLineEntry> bars = mootdx.kline(code, MootdxClient.Period.DAILY, maxBars);
        if (latest.isPresent()) {
            bars = bars.stream()
                .filter(b -> b.date().isAfter(latest.get()))
                .toList();
        }
        if (bars.isEmpty()) return 0;
        return repo.upsert(bars, code);
    }

    /**
     * Collect K-line for a single stock. Returns bars upserted.
     */
    public int collectOne(String code) throws IOException {
        return collectIncremental(code, 300);
    }

    public void watch(String code) { watchlist.add(code); }

    public Set<String> watchlist() { return Set.copyOf(watchlist); }
}
