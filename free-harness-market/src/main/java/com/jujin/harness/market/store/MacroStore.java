package com.jujin.harness.market.store;

import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.harness.market.client.EastmoneyMacroClient.Point;
import com.jujin.harness.market.store.db.DbWriteGate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 宏观序列存储（市场级）— 不按股票，不进 per-code 的 ensure_data 路由。
 *
 * <p>主键 (series, period)；period 月度 {@code yyyy-MM}、GDP 季度 {@code yyyy-Qn}。
 * {@code macro_fetch} 记录每个序列最近抓取时间（空结果也写），用于 24h 缓存。
 */
public final class MacroStore {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MacroStore.class);

    private static final String TABLE = "macro_series";
    private static final String DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE + " (\n"
        + "  series   TEXT NOT NULL,\n"
        + "  period   TEXT NOT NULL,\n"
        + "  value    REAL,\n"
        + "  yoy      REAL,\n"
        + "  mom      REAL,\n"
        + "  unit     TEXT,\n"
        + "  source   TEXT NOT NULL,\n"
        + "  as_of    TEXT NOT NULL,\n"
        + "  PRIMARY KEY(series, period)\n"
        + ")";
    private static final String FETCH_TABLE = "macro_fetch";
    private static final String FETCH_DDL =
        "CREATE TABLE IF NOT EXISTS " + FETCH_TABLE + " (\n"
        + "  series     TEXT PRIMARY KEY,\n"
        + "  fetched_at TEXT NOT NULL\n"
        + ")";

    private final Database db;
    private final DuckDbAnalyticsReader analytics;

    @com.jujin.freeway.ioc.annotation.Inject
    public MacroStore(Database db) {
        this.db = db;
        this.analytics = DuckDbAnalyticsReader.fromEnvironment(db);
        db.execute(DDL);
        db.execute(FETCH_DDL);
    }

    public record Item(String series, String period, Double value, Double yoy, Double mom,
                      String unit, String source) {}

    public int upsertAll(List<Point> points) {
        if (points == null || points.isEmpty()) return 0;
        String now = Instant.now().toString();
        DbWriteGate.run(() -> db.transaction(() -> {
            for (var p : points) {
                db.execute("""
                    INSERT INTO macro_series(series, period, value, yoy, mom, unit, source, as_of)
                    VALUES(?,?,?,?,?,?,?,?)
                    ON CONFLICT(series, period) DO UPDATE SET
                      value=excluded.value, yoy=excluded.yoy, mom=excluded.mom,
                      unit=excluded.unit, source=excluded.source, as_of=excluded.as_of""",
                    p.series(), p.period(), p.value(), p.yoy(), p.mom(),
                    p.unit(), p.source(), now);
            }
        }));
        return points.size();
    }

    /** 最近 N 期（新→旧）。 */
    public List<Item> query(String series, int limit) {
        if (analytics != null) {
            try {
                var pq = analytics.macroSeries(series, limit);
                if (pq != null) return pq;
            } catch (Exception e) {
                LOG.warn("MacroStore analytics query failed ({}), fallback sqlite: {}",
                    series, e.getMessage());
            }
        }
        var out = new ArrayList<Item>();
        for (Row r : db.query("SELECT series, period, value, yoy, mom, unit, source"
                + " FROM " + TABLE + " WHERE series = ? ORDER BY period DESC LIMIT ?",
                series, Math.max(1, Math.min(120, limit))).list(Row.class)) {
            out.add(new Item(r.asString("series"), r.asString("period"),
                dbl(r, "value"), dbl(r, "yoy"), dbl(r, "mom"),
                r.asString("unit"), r.asString("source")));
        }
        return out;
    }

    public void markFetched(String series) {
        DbWriteGate.run(() -> db.execute("""
            INSERT INTO macro_fetch(series, fetched_at) VALUES(?,?)
            ON CONFLICT(series) DO UPDATE SET fetched_at=excluded.fetched_at""",
            series, Instant.now().toString()));
    }

    public Optional<Instant> latestFetched(String series) {
        var rows = db.query("SELECT MAX(fetched_at) AS ts FROM " + FETCH_TABLE
            + " WHERE series = ?", series).list(Row.class);
        if (rows.isEmpty()) return Optional.empty();
        String ts = rows.get(0).asString("ts");
        if (ts == null || ts.isBlank()) return Optional.empty();
        try { return Optional.of(Instant.parse(ts)); } catch (Exception e) { return Optional.empty(); }
    }

    private static Double dbl(Row r, String col) {
        var v = r.asBigDecimal(col);
        return v != null ? v.doubleValue() : null;
    }
}
