package com.jujin.harness.market.store;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.market.service.UniverseCoverage;
import com.jujin.harness.market.service.UniverseFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 宇宙历史快照 — 每个快照日记录当时可见的 CN 代码、名称与 ST 状态。
 *
 * <p>这是对幸存者偏差的**前向**修复：从部署日起每天记录，回测才能对覆盖区间做
 * 时点 ST/成分判断；历史区间在首个快照之前仍只能回退当前名称。
 *
 * <p>只存名字/ST 状态，不复制 K 线/财务数据；快照很小（~6000 行/日）。
 */
public final class UniverseHistoryStore {

    private static final Logger LOG = LoggerFactory.getLogger(UniverseHistoryStore.class);

    private final Database db;
    private final DuckDbAnalyticsReader analytics;
    /** 单日评分会按 6000+ 代码反复查同一 asOf——只缓存最近一个快照，避免逐码打库。 */
    private volatile LocalDate cachedDate;
    private volatile Optional<Snapshot> cachedSnapshot = Optional.empty();

    @Inject
    public UniverseHistoryStore(Database marketDb) {
        this.db = marketDb;
        this.analytics = DuckDbAnalyticsReader.fromEnvironment(marketDb);
        db.execute("""
            CREATE TABLE IF NOT EXISTS universe_history (
              trade_date TEXT NOT NULL,
              code       TEXT NOT NULL,
              name       TEXT,
              is_st      INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY (trade_date, code)
            )""");
        // 主键 (trade_date, code) 的前缀已覆盖按 trade_date 查询；旧库的冗余索引在这里顺手清掉。
        db.execute("DROP INDEX IF EXISTS idx_universe_history_date");
    }

    /** 某个快照日的可读视图。 */
    public record Snapshot(LocalDate date, Map<String, String> nameByCode, Set<String> stCodes) {
        public boolean isSt(String code) { return stCodes.contains(code); }
        public Set<String> codes() { return nameByCode.keySet(); }
    }

    /**
     * 原子替换某日快照（同日重复调用可安全重跑）。
     *
     * @return 写入行数
     */
    public synchronized int snapshot(LocalDate date, Map<String, String> nameByCode) {
        if (date == null || nameByCode == null || nameByCode.isEmpty()) return 0;
        db.transaction(() -> {
            db.execute("DELETE FROM universe_history WHERE trade_date = ?", date.toString());
            for (var e : nameByCode.entrySet()) {
                db.execute("INSERT INTO universe_history(trade_date, code, name, is_st)"
                        + " VALUES(?,?,?,?)",
                    date.toString(), e.getKey(), e.getValue(),
                    UniverseFilter.isStStock(e.getValue()) ? 1 : 0);
            }
        });
        LOG.info("UniverseHistory snapshot {}: {} codes", date, nameByCode.size());
        cachedDate = null;
        cachedSnapshot = Optional.empty();
        return nameByCode.size();
    }

    /** 截至 {@code date}（含）最近一个快照；无则 empty。 */
    public synchronized Optional<Snapshot> latestOnOrBefore(LocalDate date) {
        if (date == null) return Optional.empty();
        if (date.equals(cachedDate)) return cachedSnapshot;
        var loaded = loadLatestOnOrBefore(date);
        cachedSnapshot = loaded;
        cachedDate = date;
        return loaded;
    }

    private Optional<Snapshot> loadLatestOnOrBefore(LocalDate date) {
        if (analytics != null) {
            try {
                var snap = analytics.universeLatestOnOrBefore(date);
                if (snap != null) return snap;
            } catch (Exception e) {
                LOG.warn("UniverseHistoryStore analytics latestOnOrBefore failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var rows = db.query(
                "SELECT trade_date, code, name, is_st FROM universe_history"
                    + " WHERE trade_date = (SELECT MAX(trade_date) FROM universe_history"
                    + " WHERE trade_date <= ?) ORDER BY code",
                date.toString())
            .list(Row.class);
        if (rows.isEmpty()) return Optional.empty();
        LocalDate snapshotDate = LocalDate.parse(rows.get(0).asString("trade_date"));
        var names = new LinkedHashMap<String, String>();
        var st = new LinkedHashSet<String>();
        for (Row r : rows) {
            String code = r.asString("code");
            names.put(code, r.asString("name"));
            if (r.asInt("is_st") == 1) st.add(code);
        }
        return Optional.of(new Snapshot(snapshotDate, Map.copyOf(names), Set.copyOf(st)));
    }

    public Optional<LocalDate> firstSnapshotDate() {
        if (analytics != null) {
            try {
                var d = analytics.universeFirstDate();
                if (d != null) return d;
            } catch (Exception e) {
                LOG.warn("UniverseHistoryStore analytics firstSnapshotDate failed, fallback sqlite: {}", e.getMessage());
            }
        }
        return firstDate("SELECT MIN(trade_date) AS d FROM universe_history");
    }

    public Optional<LocalDate> lastSnapshotDate() {
        if (analytics != null) {
            try {
                var d = analytics.universeLastDate();
                if (d != null) return d;
            } catch (Exception e) {
                LOG.warn("UniverseHistoryStore analytics lastSnapshotDate failed, fallback sqlite: {}", e.getMessage());
            }
        }
        return firstDate("SELECT MAX(trade_date) AS d FROM universe_history");
    }

    private Optional<LocalDate> firstDate(String sql) {
        var rows = db.query(sql).list(Row.class);
        if (rows.isEmpty()) return Optional.empty();
        String v = rows.get(0).asString("d");
        return v == null ? Optional.empty() : Optional.of(LocalDate.parse(v));
    }

    /**
     * 回测区间覆盖度：首快照 <= start、末快照 >= end，且区间内每个交易日都有快照
     * 才是 COVERED。只满足一部分（含断档）一律 PARTIAL，不能把过期/断档快照
     * 说成覆盖整个区间。
     */
    public UniverseCoverage coverage(LocalDate start, LocalDate end) {
        var first = firstSnapshotDate();
        var last = lastSnapshotDate();
        if (first.isEmpty()) {
            return UniverseCoverage.compute(UniverseCoverage.Status.NONE, null, null, start, end);
        }
        boolean complete = !first.get().isAfter(start)
            && last.isPresent() && !last.get().isBefore(end)
            && missingTradingDays(start, end).isEmpty();
        var status = complete ? UniverseCoverage.Status.COVERED : UniverseCoverage.Status.PARTIAL;
        return UniverseCoverage.compute(status, first.get(), last.orElse(null), start, end);
    }

    /** 区间内没有快照的交易日（用于识别断档；查询失败向上抛，由 coverage 归 UNKNOWN）。 */
    private java.util.List<LocalDate> missingTradingDays(LocalDate start, LocalDate end) {
        var covered = new java.util.HashSet<LocalDate>();
        boolean fromAnalytics = false;
        if (analytics != null) {
            try {
                var dates = analytics.universeDatesBetween(start, end);
                if (dates != null) {
                    covered.addAll(dates);
                    fromAnalytics = true;
                }
            } catch (Exception e) {
                LOG.warn("UniverseHistoryStore analytics missingTradingDays failed, fallback sqlite: {}", e.getMessage());
            }
        }
        if (!fromAnalytics) {
            var rows = db.query("SELECT DISTINCT trade_date FROM universe_history"
                    + " WHERE trade_date BETWEEN ? AND ?", start.toString(), end.toString())
                .list(Row.class);
            for (Row r : rows) {
                var d = r.asLocalDate("trade_date");
                if (d != null) covered.add(d);
            }
        }
        var missing = new java.util.ArrayList<LocalDate>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            if (com.jujin.harness.market.TradingCalendar.isTradingDay(d,
                    com.jujin.harness.market.Market.CN) && !covered.contains(d)) {
                missing.add(d);
            }
        }
        return missing;
    }
}
