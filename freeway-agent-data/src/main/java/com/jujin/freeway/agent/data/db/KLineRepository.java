package com.jujin.freeway.agent.data.db;

import com.jujin.freeway.agent.data.Market;
import com.jujin.freeway.agent.data.MootdxClient;

import java.math.BigDecimal;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import javax.sql.DataSource;

/**
 * Persists and queries daily K-line data across markets using JDBC.
 * <p>
 * Schema: kline_daily(market VARCHAR(2), code VARCHAR(10), trade_date DATE,
 *   open, high, low, close, volume, amount)
 * <p>
 * Supports A-share (CN), US, and HK markets. Existing single-market databases
 * are auto-migrated.
 */
public final class KLineRepository {

    private final DataSource ds;

    public KLineRepository(DataSource ds) {
        this.ds = Objects.requireNonNull(ds, "ds");
        ensureSchema();
    }

    private void ensureSchema() {
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            // Create with market column for fresh installs
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS kline_daily (
                    market VARCHAR(2) NOT NULL DEFAULT 'CN',
                    code VARCHAR(10) NOT NULL,
                    trade_date DATE NOT NULL,
                    open DECIMAL(12,4), high DECIMAL(12,4),
                    low DECIMAL(12,4), close DECIMAL(12,4),
                    volume BIGINT, amount DECIMAL(18,2),
                    PRIMARY KEY (market, code, trade_date)
                )""");

            // Migration: add market column to existing table if missing
            try {
                stmt.execute("ALTER TABLE kline_daily ADD COLUMN IF NOT EXISTS " +
                    "market VARCHAR(2) NOT NULL DEFAULT 'CN'");
                // Drop old PK and create new one if needed
                try {
                    stmt.execute("ALTER TABLE kline_daily DROP PRIMARY KEY");
                    stmt.execute("ALTER TABLE kline_daily ADD PRIMARY KEY (market, code, trade_date)");
                } catch (SQLException ignored) {
                    // New PK may already exist — ignore
                }
            } catch (SQLException ignored) {
                // Column already exists — ignore
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create/migrate schema", e);
        }
    }

    /** Upsert batch of K-line entries for a given market. */
    public int upsert(List<MootdxClient.KLineEntry> bars, String code, Market market) {
        String sql = "MERGE INTO kline_daily (market, code, trade_date, open, high, low, close, volume, amount) " +
                     "KEY (market, code, trade_date) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (var conn = ds.getConnection(); var ps = conn.prepareStatement(sql)) {
            int count = 0;
            for (var bar : bars) {
                ps.setString(1, market.name());
                ps.setString(2, code);
                ps.setDate(3, java.sql.Date.valueOf(bar.date()));
                ps.setBigDecimal(4, bar.open());
                ps.setBigDecimal(5, bar.high());
                ps.setBigDecimal(6, bar.low());
                ps.setBigDecimal(7, bar.close());
                ps.setLong(8, bar.volume());
                ps.setBigDecimal(9, bar.amount());
                count += ps.executeUpdate();
            }
            return count;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to upsert K-line", e);
        }
    }

    /** Upsert with default CN market (backward compatible). */
    public int upsert(List<MootdxClient.KLineEntry> bars, String code) {
        return upsert(bars, code, Market.CN);
    }

    /** Upsert generic K-line bars (from US/HK clients). */
    public int upsertBars(List<?> bars, String code, Market market) {
        String sql = "MERGE INTO kline_daily (market, code, trade_date, open, high, low, close, volume, amount) " +
                     "KEY (market, code, trade_date) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (var conn = ds.getConnection(); var ps = conn.prepareStatement(sql)) {
            int count = 0;
            for (var bar : bars) {
                ps.setString(1, market.name());
                ps.setString(2, code);
                if (bar instanceof MootdxClient.KLineEntry b) {
                    ps.setDate(3, java.sql.Date.valueOf(b.date()));
                    ps.setBigDecimal(4, b.open()); ps.setBigDecimal(5, b.high());
                    ps.setBigDecimal(6, b.low()); ps.setBigDecimal(7, b.close());
                    ps.setLong(8, b.volume()); ps.setBigDecimal(9, b.amount());
                } else if (bar instanceof com.jujin.freeway.agent.data.UsKLineClient.KLineBar b) {
                    ps.setDate(3, java.sql.Date.valueOf(b.date()));
                    ps.setBigDecimal(4, b.open()); ps.setBigDecimal(5, b.high());
                    ps.setBigDecimal(6, b.low()); ps.setBigDecimal(7, b.close());
                    ps.setLong(8, b.volume());
                    ps.setBigDecimal(9, BigDecimal.ZERO);
                } else if (bar instanceof com.jujin.freeway.agent.data.HkKLineClient.KLineBar b) {
                    ps.setDate(3, java.sql.Date.valueOf(b.date()));
                    ps.setBigDecimal(4, b.open()); ps.setBigDecimal(5, b.high());
                    ps.setBigDecimal(6, b.low()); ps.setBigDecimal(7, b.close());
                    ps.setLong(8, b.volume());
                    ps.setBigDecimal(9, BigDecimal.ZERO);
                } else {
                    continue;
                }
                count += ps.executeUpdate();
            }
            return count;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to upsert K-line bars", e);
        }
    }

    /** Query K-line for a stock in date range. */
    public List<MootdxClient.KLineEntry> query(String code, LocalDate from, LocalDate to) {
        return query(code, from, to, Market.CN);
    }

    /** Query K-line for a stock in date range, any market. */
    public List<MootdxClient.KLineEntry> query(String code, LocalDate from, LocalDate to, Market market) {
        String sql = "SELECT trade_date, open, high, low, close, volume, amount " +
                     "FROM kline_daily WHERE market = ? AND code = ? AND trade_date BETWEEN ? AND ? ORDER BY trade_date";
        try (var conn = ds.getConnection(); var ps = conn.prepareStatement(sql)) {
            ps.setString(1, market.name());
            ps.setString(2, code);
            ps.setDate(3, java.sql.Date.valueOf(from));
            ps.setDate(4, java.sql.Date.valueOf(to));
            var rs = ps.executeQuery();
            List<MootdxClient.KLineEntry> rows = new ArrayList<>();
            while (rs.next()) {
                rows.add(new MootdxClient.KLineEntry(
                    rs.getDate("trade_date").toLocalDate(),
                    rs.getBigDecimal("open"), rs.getBigDecimal("high"),
                    rs.getBigDecimal("low"), rs.getBigDecimal("close"),
                    rs.getLong("volume"), rs.getBigDecimal("amount")
                ));
            }
            return List.copyOf(rows);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to query K-line", e);
        }
    }

    /** Latest trade date for a stock. */
    public Optional<LocalDate> latestDate(String code) {
        return latestDate(code, Market.CN);
    }

    /** Latest trade date for a stock in a given market. */
    public Optional<LocalDate> latestDate(String code, Market market) {
        try (var conn = ds.getConnection(); var ps = conn.prepareStatement(
                "SELECT MAX(trade_date) FROM kline_daily WHERE market = ? AND code = ?")) {
            ps.setString(1, market.name());
            ps.setString(2, code);
            var rs = ps.executeQuery();
            if (rs.next()) {
                java.sql.Date d = rs.getDate(1);
                return d != null ? Optional.of(d.toLocalDate()) : Optional.empty();
            }
        } catch (SQLException ignored) {}
        return Optional.empty();
    }

    /** Count stored bars for a stock. */
    public long count(String code) {
        return count(code, Market.CN);
    }

    /** Count stored bars for a stock in a given market. */
    public long count(String code, Market market) {
        try (var conn = ds.getConnection(); var ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM kline_daily WHERE market = ? AND code = ?")) {
            ps.setString(1, market.name());
            ps.setString(2, code);
            var rs = ps.executeQuery();
            if (rs.next()) return rs.getLong(1);
        } catch (SQLException ignored) {}
        return 0;
    }
}
