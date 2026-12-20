package com.jujin.harness.market.store;
import com.jujin.harness.market.store.db.DbWriteGate;

import com.jujin.harness.market.IndexCode;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.market.KLineBar;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 指数 K 线存储 — 独立于个股的 {@code kline_index} 表。
 *
 * <p>指数与个股彻底隔离：指数代码必须带交易所前缀（{@code SH000906}），
 * 无复权概念（指数本身连续），字段同个股 K 线但不含 adjust 列。
 *
 * <h3>Schema</h3>
 * <pre>
 * kline_index (code, trade_date)
 *   code        CHAR(12)       PK  — 带前缀: SH000906 / SH000300 / SZ399001 ...
 *   trade_date  DATE           PK
 *   open/high/low/close  DECIMAL(12,4)
 *   volume      BIGINT
 * </pre>
 */
public final class IndexKLineStore {

    private static final Logger LOG = LoggerFactory.getLogger(IndexKLineStore.class);

    private static final String TABLE = "kline_index";

    private static final String DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE + " (\n"
        + "    code        CHAR(12)      NOT NULL,\n"
        + "    trade_date  DATE          NOT NULL,\n"
        + "    open        DECIMAL(12,4),\n"
        + "    high        DECIMAL(12,4),\n"
        + "    low         DECIMAL(12,4),\n"
        + "    close       DECIMAL(12,4),\n"
        + "    volume      BIGINT,\n"
        + "    PRIMARY KEY (code, trade_date)\n"
        + ")";

    /** 指数 K 线行 — 无复权、无 amount（指数成交额无参考意义）。 */
    public record Bar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                      BigDecimal close, long volume) implements KLineBar {
        public Bar {
            if (open == null) open = BigDecimal.ZERO;
            if (high == null) high = BigDecimal.ZERO;
            if (low == null) low = BigDecimal.ZERO;
        }
    }

    private final Database db;
    private final DuckDbAnalyticsReader analytics;

    @Inject
    public IndexKLineStore(Database db) {
        this.db = db;
        this.analytics = DuckDbAnalyticsReader.fromEnvironment(db);
        ensureTable();
    }

    private void ensureTable() {
        db.execute(DDL);
        db.execute("CREATE INDEX IF NOT EXISTS idx_" + TABLE + "_date ON " + TABLE + "(trade_date)");
    }

    /** 规范化 code（裸码→带前缀），非法抛异常。 */
    private static String canonical(String code) {
        return IndexCode.normalize(code);
    }

    // ── Read ─────────────────────────────────────────────

    public List<KLineBar> query(String code, LocalDate from, LocalDate to) {
        String c = canonical(code);
        if (analytics != null) {
            try {
                var bars = analytics.queryIndex(c, from, to);
                if (bars != null) return bars;
            } catch (Exception e) {
                LOG.warn("IndexKLineStore analytics read failed ({}), fallback sqlite: {}",
                    c, e.getMessage());
            }
        }
        var sql = "SELECT trade_date, open, high, low, close, volume FROM " + TABLE
                + " WHERE code = :code AND trade_date BETWEEN :from AND :to"
                + " ORDER BY trade_date";
        try {
                var rows = db.query(sql, c, from, to).list(Row.class);
    var result = new ArrayList<KLineBar>(rows.size());
                for (var r : rows) {
                    result.add(new Bar(
                        r.asLocalDate("trade_date"),
                        r.asBigDecimal("open"),
                        r.asBigDecimal("high"),
                        r.asBigDecimal("low"),
                        r.asBigDecimal("close"),
                        r.asLong("volume")));
                }
                return result;
            } catch (Exception e) {
                LOG.warn("IndexKLineStore query failed for {}: {}", c, e.getMessage());
                return List.of();
            }
        }

        public Optional<LocalDate> latestDate(String code) {
            String c = canonical(code);
            if (analytics != null) {
                try {
                    var d = analytics.latestIndexDate(c);
                    if (d != null) return Optional.of(d);
                } catch (Exception e) {
                    LOG.warn("IndexKLineStore analytics latestDate failed ({}), fallback sqlite: {}",
                        c, e.getMessage());
                }
            }
            try {
                var row = db.query("SELECT MAX(trade_date) AS d FROM " + TABLE
                    + " WHERE code = :code", c).one(Row.class);
                if (row.isEmpty()) return Optional.empty();
                var d = row.get().asLocalDate("d");
                return d != null ? Optional.of(d) : Optional.empty();
            } catch (Exception e) {
                return Optional.empty();
            }
        }

        public int recordCount(String code) {
            String c = canonical(code);
            if (analytics != null) {
                try {
                    var cnt = analytics.countIndex(c);
                    if (cnt != null) return cnt;
                } catch (Exception e) {
                    LOG.warn("IndexKLineStore analytics recordCount failed, fallback sqlite: {}", e.getMessage());
                }
            }
            try {
                var row = db.query("SELECT COUNT(*) AS cnt FROM " + TABLE
                    + " WHERE code = :code", c).one(Row.class);
                if (row.isEmpty()) return 0;
                var cnt = row.get().asInt("cnt");
                return cnt != null ? cnt : 0;
            } catch (Exception e) {
                return 0;
            }
        }

        // ── Write ─────────────────────────────────────────────

        /** 增量合并：指数无复权，直接 MERGE 全字段。 */
        public int upsert(String code, List<? extends KLineBar> bars) {
            String c = canonical(code);
            if (bars == null || bars.isEmpty()) return 0;
            int n = 0;
            DbWriteGate.LOCK.lock();
            try {
            for (var b : bars) {
                if (b.date() == null || b.close() == null) continue;
                // OHLC 完备化 + 契约校验（审计 3.3：旧实现 0 填充坏行直接入库）
                var o = b.open() != null && b.open().signum() > 0 ? b.open() : b.close();
                var cl = b.close();
                var hi = b.high() != null && b.high().signum() > 0 ? b.high() : o.max(cl);
                var lo = b.low() != null && b.low().signum() > 0 ? b.low() : o.min(cl);
                if (cl.signum() <= 0 || hi.signum() <= 0 || lo.signum() <= 0
                        || !KLineStore.isValidBar(new KLineStore.Bar(
                            b.date(), o, hi, lo, cl, b.volume(),
                            b.amount() != null ? b.amount() : BigDecimal.ZERO))) {
                    LOG.debug("IndexKLineStore skipped invalid bar {} @{}", c, b.date());
                    continue;
                }
                try {
                    db.execute("INSERT OR REPLACE INTO " + TABLE
                        + " (code, trade_date, open, high, low, close, volume) VALUES (?,?,?,?,?,?,?)",
                        c, b.date(), o, hi, lo, cl, b.volume());
                    n++;
                } catch (Exception e) {
                    LOG.warn("IndexKLineStore upsert failed for {} @{}: {}", c, b.date(), e.getMessage());
                }
            }
            return n;
        } finally {
            DbWriteGate.LOCK.unlock();
        }
    }
}