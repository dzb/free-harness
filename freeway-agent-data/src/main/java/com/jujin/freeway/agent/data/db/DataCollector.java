package com.jujin.freeway.agent.data.db;

import com.jujin.freeway.agent.data.MootdxClient;
import com.jujin.freeway.agent.data.MootdxClient.KLineEntry;

import java.io.IOException;
import java.time.LocalDate;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Periodically collects K-line data and stores it in the local database.
 * Incremental: only fetches bars newer than the latest stored date.
 */
public final class DataCollector {

    private static final Logger LOG = LoggerFactory.getLogger(DataCollector.class);

    private final MootdxClient mootdx;
    private final KLineRepository repo;
    private final Set<String> watchlist;

    public DataCollector(MootdxClient mootdx, KLineRepository repo, Set<String> watchlist) {
        this.mootdx = Objects.requireNonNull(mootdx, "mootdx");
        this.repo = Objects.requireNonNull(repo, "repo");
        this.watchlist = new HashSet<>(watchlist);
    }

    /** Collect K-line for all watched stocks. Returns total bars upserted. */
    public int collectAll() {
        int total = 0;
        for (String code : watchlist) {
            try {
                total += collectIncremental(code, 300);
            } catch (Exception e) {
                LOG.warn("Failed to collect K-line for {}", code, e);
            }
        }
        LOG.info("Collected {} K-line bars across {} stocks", total, watchlist.size());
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

    /** Add a stock to the watchlist. */
    public void watch(String code) { watchlist.add(code); }

    public Set<String> watchlist() { return Set.copyOf(watchlist); }
}
