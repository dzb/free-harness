package com.jujin.freeway.agent.data.db;

import com.jujin.freeway.agent.data.MootdxClient;
import com.jujin.freeway.agent.data.TencentQuoteClient;
import java.math.BigDecimal;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import javax.sql.DataSource;

/**
 * Persists and queries daily K-line data using JDBC.
 * Schema: kline_daily(code VARCHAR, trade_date DATE, open, high, low, close, volume, amount)
 */
public final class KLineRepository {

    private final DataSource ds;

    public KLineRepository(DataSource ds) {
        this.ds = Objects.requireNonNull(ds, "ds");
        ensureSchema();
    }

    private void ensureSchema() {
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS kline_daily (
                    code VARCHAR(6) NOT NULL,
                    trade_date DATE NOT NULL,
                    open DECIMAL(10,2), high DECIMAL(10,2),
                    low DECIMAL(10,2), close DECIMAL(10,2),
                    volume BIGINT, amount DECIMAL(16,2),
                    PRIMARY KEY (code, trade_date)
                )""");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create schema", e);
        }
    }

    /** Insert or update a batch of K-line entries. */
    public int upsert(List<MootdxClient.KLineEntry> bars, String code) {
        String sql = "MERGE INTO kline_daily (code, trade_date, open, high, low, close, volume, amount) " +
                     "KEY (code, trade_date) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (var conn = ds.getConnection(); var ps = conn.prepareStatement(sql)) {
            int count = 0;
            for (var bar : bars) {
                ps.setString(1, code);
                ps.setDate(2, java.sql.Date.valueOf(bar.date()));
                ps.setBigDecimal(3, bar.open());
                ps.setBigDecimal(4, bar.high());
                ps.setBigDecimal(5, bar.low());
                ps.setBigDecimal(6, bar.close());
                ps.setLong(7, bar.volume());
                ps.setBigDecimal(8, bar.amount());
                count += ps.executeUpdate();
            }
            return count;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to upsert K-line", e);
        }
    }

    /** Query K-line for a stock in date range. */
    public List<MootdxClient.KLineEntry> query(String code, LocalDate from, LocalDate to) {
        String sql = "SELECT trade_date, open, high, low, close, volume, amount " +
                     "FROM kline_daily WHERE code = ? AND trade_date BETWEEN ? AND ? ORDER BY trade_date";
        try (var conn = ds.getConnection(); var ps = conn.prepareStatement(sql)) {
            ps.setString(1, code);
            ps.setDate(2, java.sql.Date.valueOf(from));
            ps.setDate(3, java.sql.Date.valueOf(to));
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

    /** Get the latest trade date for a stock. */
    public Optional<LocalDate> latestDate(String code) {
        try (var conn = ds.getConnection(); var ps = conn.prepareStatement(
                "SELECT MAX(trade_date) FROM kline_daily WHERE code = ?")) {
            ps.setString(1, code);
            var rs = ps.executeQuery();
            if (rs.next()) {
                java.sql.Date d = rs.getDate(1);
                return d != null ? Optional.of(d.toLocalDate()) : Optional.empty();
            }
        } catch (SQLException ignored) {}
        return Optional.empty();
    }

    /** Count of stored bars for a stock. */
    public long count(String code) {
        try (var conn = ds.getConnection(); var ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM kline_daily WHERE code = ?")) {
            ps.setString(1, code);
            var rs = ps.executeQuery();
            if (rs.next()) return rs.getLong(1);
        } catch (SQLException ignored) {}
        return 0;
    }
}
