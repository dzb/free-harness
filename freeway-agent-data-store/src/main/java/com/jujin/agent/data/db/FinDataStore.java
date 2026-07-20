package com.jujin.agent.data.db;

import com.jujin.agent.data.FundamentalsClient;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.*;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Single SQLite data store — all persistence via raw JDBC.
 *
 * <p>Tables: fundamentals, news, fund_flow, stock_info, sector_members.
 * WAL mode enabled for concurrent read/write.
 */
public final class FinDataStore {

    private static final Logger LOG = LoggerFactory.getLogger(FinDataStore.class);

    // ═══════════════════════════════════════════════════════════════
    // Records
    // ═══════════════════════════════════════════════════════════════

    public record FundRow(String code, String market, String reportDate,
                          Double revenue, Double netProfit, Double roe, Double eps, Double bps,
                          Double grossMargin, Double netMargin,
                          Double debtRatio, Double currentRatio,
                          Double revenueYoy, Double netProfitYoy,
                          Double opCfPerShare, Double totalAssets, Double totalEquity) {}

    public record StockRow(String code, String market, String name,
                           String exchange, String board,
                           String industry, String concepts,
                           String area, String listDate, String status) {}

    // ═══════════════════════════════════════════════════════════════
    // DDL
    // ═══════════════════════════════════════════════════════════════

    private static final String[] DDL = {
        """
        CREATE TABLE IF NOT EXISTS fundamentals (
            code            TEXT NOT NULL,
            market          TEXT NOT NULL DEFAULT 'CN',
            report_date     TEXT NOT NULL,
            revenue         REAL,
            net_profit      REAL,
            roe             REAL,
            eps             REAL,
            bps             REAL,
            gross_margin    REAL,
            net_margin      REAL,
            debt_ratio      REAL,
            current_ratio   REAL,
            revenue_yoy     REAL,
            net_profit_yoy  REAL,
            op_cf_per_share REAL,
            total_assets    REAL,
            total_equity    REAL,
            updated_at      TEXT DEFAULT (datetime('now')),
            PRIMARY KEY (code, market, report_date)
        )""",
        """
        CREATE TABLE IF NOT EXISTS news (
            code      TEXT NOT NULL,
            market    TEXT NOT NULL DEFAULT 'CN',
            date      TEXT NOT NULL,
            title     TEXT,
            body      TEXT DEFAULT '',
            sentiment INTEGER DEFAULT 0,
            source    TEXT,
            updated_at TEXT DEFAULT (datetime('now')),
            PRIMARY KEY (code, market, date, title)
        )""",
        """
        CREATE TABLE IF NOT EXISTS fund_flow (
            code         TEXT NOT NULL,
            market       TEXT NOT NULL DEFAULT 'CN',
            date         TEXT NOT NULL,
            content      TEXT NOT NULL DEFAULT '',
            main_inflow  REAL DEFAULT 0,
            main_outflow REAL DEFAULT 0,
            net_amount   REAL DEFAULT 0,
            updated_at   TEXT DEFAULT (datetime('now')),
            PRIMARY KEY (code, market, date)
        )""",
        """
        CREATE TABLE IF NOT EXISTS stock_info (
            code      TEXT NOT NULL,
            market    TEXT NOT NULL DEFAULT 'CN',
            name      TEXT NOT NULL,
            exchange  TEXT,
            board     TEXT,
            industry  TEXT,
            concepts  TEXT,
            area      TEXT,
            list_date TEXT,
            status    TEXT DEFAULT 'active',
            updated_at TEXT DEFAULT (datetime('now')),
            PRIMARY KEY (code, market)
        )""",
        """
        CREATE TABLE IF NOT EXISTS sector_members (
            sector_code TEXT NOT NULL,
            sector_name TEXT NOT NULL,
            stock_code  TEXT NOT NULL,
            stock_name  TEXT,
            PRIMARY KEY (sector_code, stock_code)
        )""",
        "CREATE INDEX IF NOT EXISTS idx_fund_code_date ON fundamentals(code, report_date)",
        "CREATE INDEX IF NOT EXISTS idx_news_code_date ON news(code, date)",
        "CREATE INDEX IF NOT EXISTS idx_fund_flow_code_date ON fund_flow(code, date)",
        "CREATE INDEX IF NOT EXISTS idx_sector_stock ON sector_members(stock_code)",
        "CREATE INDEX IF NOT EXISTS idx_stock_industry ON stock_info(industry)",
    };

    // ═══════════════════════════════════════════════════════════════
    // State
    // ═══════════════════════════════════════════════════════════════

    private final String dbUrl;

    @Inject
    public FinDataStore(@Inject("appDir") Path baseDir) {
        var dbPath = baseDir.resolve("market/freeway.db").toString();
        this.dbUrl = "jdbc:sqlite:" + dbPath;
        LOG.info("FinDataStore opening: {}", dbUrl);
        ensureTables();
        LOG.info("FinDataStore ready");
    }

    private Connection conn() throws SQLException {
        var c = DriverManager.getConnection(dbUrl);
        try (var s = c.createStatement()) { s.execute("PRAGMA journal_mode=WAL"); }
        return c;
    }

    private void ensureTables() {
        try (var c = conn(); var s = c.createStatement()) {
            for (var ddl : DDL) s.execute(ddl);
        } catch (SQLException e) {
            LOG.warn("Schema migration failed: {}", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Fundamentals — write
    // ═══════════════════════════════════════════════════════════════

    public int upsertFundamentals(List<FundRow> rows) {
        if (rows.isEmpty()) return 0;
        var sql = """
            INSERT OR REPLACE INTO fundamentals
            (code, market, report_date, revenue, net_profit, roe, eps, bps,
             gross_margin, net_margin, debt_ratio, current_ratio,
             revenue_yoy, net_profit_yoy, op_cf_per_share, total_assets, total_equity)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""";
        int n = 0;
        try (var c = conn(); var ps = c.prepareStatement(sql)) {
            for (var r : rows) {
                ps.setString(1, r.code); ps.setString(2, r.market);
                ps.setString(3, r.reportDate); setDbl(ps, 4, r.revenue);
                setDbl(ps, 5, r.netProfit); setDbl(ps, 6, r.roe);
                setDbl(ps, 7, r.eps); setDbl(ps, 8, r.bps);
                setDbl(ps, 9, r.grossMargin); setDbl(ps, 10, r.netMargin);
                setDbl(ps, 11, r.debtRatio); setDbl(ps, 12, r.currentRatio);
                setDbl(ps, 13, r.revenueYoy); setDbl(ps, 14, r.netProfitYoy);
                setDbl(ps, 15, r.opCfPerShare); setDbl(ps, 16, r.totalAssets);
                setDbl(ps, 17, r.totalEquity);
                ps.addBatch();
                if (++n % 100 == 0) ps.executeBatch();
            }
            ps.executeBatch();
        } catch (SQLException e) {
            LOG.warn("upsertFundamentals failed: {}", e.getMessage());
        }
        return n;
    }

    public void append(String code, List<FundamentalsClient.FinIndicator> indicators) {
        if (indicators.isEmpty()) return;
        var rows = new ArrayList<FundRow>(indicators.size());
        for (var ind : indicators) {
            if (ind.reportDate() == null) continue;
            rows.add(new FundRow(code, "CN", ind.reportDate().substring(0, 10),
                ind.revenue(), ind.netProfit(), ind.roe(), ind.eps(), ind.bps(),
                ind.grossMargin(), ind.netMargin(), ind.debtRatio(), ind.currentRatio(),
                ind.revenueYoy(), ind.netProfitYoy(),
                ind.opCashFlowPerShare(), ind.totalAssets(), ind.totalEquity()));
        }
        upsertFundamentals(rows);
    }

    public void patchLatest(String code, Map<String, Double> fields) {
        var clauses = new ArrayList<String>();
        var params = new ArrayList<Object>();
        for (var e : fields.entrySet()) {
            if (e.getValue() == null) continue;
            switch (e.getKey()) {
                case "roe"           -> { clauses.add("roe = ?"); params.add(e.getValue()); }
                case "gross_margin"  -> { clauses.add("gross_margin = ?"); params.add(e.getValue()); }
                case "net_margin"    -> { clauses.add("net_margin = ?"); params.add(e.getValue()); }
                case "debt_ratio"    -> { clauses.add("debt_ratio = ?"); params.add(e.getValue()); }
                case "current_ratio" -> { clauses.add("current_ratio = ?"); params.add(e.getValue()); }
            }
        }
        if (clauses.isEmpty()) return;
        String sql = "UPDATE fundamentals SET " + String.join(", ", clauses)
            + " WHERE code = ? AND report_date ="
            + " (SELECT MAX(report_date) FROM fundamentals WHERE code = ?)";
        try (var c = conn(); var ps = c.prepareStatement(sql)) {
            int i = 1;
            for (var p : params) ps.setObject(i++, p);
            ps.setString(i++, code);
            ps.setString(i, code);
            ps.executeUpdate();
        } catch (SQLException ex) {
            LOG.debug("patchLatest skip {}: {}", code, ex.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Fundamentals — read
    // ═══════════════════════════════════════════════════════════════

    public List<FundRow> queryFundamentals(String code, int limit) {
        return queryList("""
            SELECT code, market, report_date, revenue, net_profit, roe, eps, bps,
                   gross_margin, net_margin, debt_ratio, current_ratio,
                   revenue_yoy, net_profit_yoy, op_cf_per_share, total_assets, total_equity
            FROM fundamentals WHERE code = ? ORDER BY report_date DESC LIMIT ?""",
            FinDataStore::mapFundRow, code, limit);
    }

    public Optional<FundRow> queryFundamentalAsOf(String code, LocalDate asOf) {
        var list = queryList("""
            SELECT code, market, report_date, revenue, net_profit, roe, eps, bps,
                   gross_margin, net_margin, debt_ratio, current_ratio,
                   revenue_yoy, net_profit_yoy, op_cf_per_share, total_assets, total_equity
            FROM fundamentals WHERE code = ? AND report_date <= ?
            ORDER BY report_date DESC LIMIT 1""",
            FinDataStore::mapFundRow, code, asOf.toString());
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    public List<String> queryHistory(String code, LocalDate asOf, int publishLagDays, int maxQuarters) {
        return queryFundamentals(code, maxQuarters).stream()
            .filter(r -> r.reportDate != null && !r.reportDate.isBlank())
            .map(FinDataStore::formatJsonl)
            .toList();
    }

    public String query(String code, LocalDate asOf) {
        return queryFundamentalAsOf(code, asOf)
            .map(r -> "营收:" + nd(r.revenue) + "亿 净利:" + nd(r.netProfit)
                + "亿 ROE:" + nd(r.roe) + "% EPS:" + nd(r.eps))
            .orElse("");
    }

    public String query(String code, LocalDate asOf, int publishLagDays) {
        return query(code, asOf);
    }

    public Optional<LocalDate> earliestDate(String code) {
        try (var c = conn(); var ps = c.prepareStatement("SELECT MIN(report_date) FROM fundamentals WHERE code = ?")) {
            ps.setString(1, code);
            try (var rs = ps.executeQuery()) {
                if (rs.next()) { var s = rs.getString(1); if (s != null) return Optional.of(LocalDate.parse(s)); }
            }
        } catch (Exception e) { /* fall through */ }
        return Optional.empty();
    }

    public int count(String code) {
        try (var c = conn(); var ps = c.prepareStatement("SELECT COUNT(*) FROM fundamentals WHERE code = ?")) {
            ps.setString(1, code);
            try (var rs = ps.executeQuery()) { if (rs.next()) return rs.getInt(1); }
        } catch (Exception e) { /* fall through */ }
        return 0;
    }

    public int totalCount() {
        try (var c = conn(); var s = c.createStatement()) {
            try (var rs = s.executeQuery("SELECT COUNT(*) FROM fundamentals")) {
                if (rs.next()) return rs.getInt(1);
            }
        } catch (Exception e) { /* fall through */ }
        return 0;
    }

    public List<String> codesWithMissingRoe() {
        return queryList("""
            SELECT DISTINCT code FROM fundamentals
            WHERE (roe IS NULL OR roe = 0)
            AND report_date = (SELECT MAX(f2.report_date) FROM fundamentals f2 WHERE f2.code = fundamentals.code)
            ORDER BY code""",
            rs -> { try { return rs.getString("code"); } catch (Exception e) { return ""; } });
    }

    // ═══════════════════════════════════════════════════════════════
    // News
    // ═══════════════════════════════════════════════════════════════

    public List<String> queryNews(String code, LocalDate asOf) {
        return queryList("SELECT title, body FROM news WHERE code = ? AND date <= ? ORDER BY date DESC",
            rs -> { var t = rs.getString("title"); var b = rs.getString("body"); return (t != null ? t : "") + " — " + (b != null ? b : ""); },
            code, asOf.toString());
    }

    public void upsertNews(String code, String date, String title, String body, String source) {
        try (var c = conn(); var ps = c.prepareStatement(
            "INSERT OR REPLACE INTO news (code, market, date, title, body, source) VALUES (?, 'CN', ?, ?, ?, ?)")) {
            ps.setString(1, code); ps.setString(2, date); ps.setString(3, title);
            ps.setString(4, body != null ? body : ""); ps.setString(5, source != null ? source : "");
            ps.executeUpdate();
        } catch (SQLException e) { LOG.debug("upsertNews {}: {}", code, e.getMessage()); }
    }

    // ═══════════════════════════════════════════════════════════════
    // Fund flow
    // ═══════════════════════════════════════════════════════════════

    public List<String> queryFundFlow(String code, LocalDate asOf) {
        return queryList("SELECT content FROM fund_flow WHERE code = ? AND date <= ? ORDER BY date DESC",
            rs -> { try { return rs.getString("content"); } catch (Exception e) { return ""; } },
            code, asOf.toString());
    }

    public void upsertFundFlow(String code, String date, String content) {
        try (var c = conn(); var ps = c.prepareStatement(
            "INSERT OR REPLACE INTO fund_flow (code, market, date, content) VALUES (?, 'CN', ?, ?)")) {
            ps.setString(1, code); ps.setString(2, date); ps.setString(3, content);
            ps.executeUpdate();
        } catch (SQLException e) { LOG.debug("upsertFundFlow {}: {}", code, e.getMessage()); }
    }

    // ═══════════════════════════════════════════════════════════════
    // Stock info
    // ═══════════════════════════════════════════════════════════════

    public Optional<StockRow> getStock(String code, String market) {
        var list = queryList("SELECT * FROM stock_info WHERE code = ? AND market = ?",
            FinDataStore::mapStockRow, code, market);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    public void upsertStock(StockRow row) {
        try (var c = conn(); var ps = c.prepareStatement(
            "INSERT OR REPLACE INTO stock_info (code, market, name, exchange, board, industry, concepts, area, list_date, status) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, row.code); ps.setString(2, row.market); ps.setString(3, row.name);
            ps.setString(4, row.exchange); ps.setString(5, row.board);
            ps.setString(6, row.industry); ps.setString(7, row.concepts);
            ps.setString(8, row.area); ps.setString(9, row.listDate); ps.setString(10, row.status);
            ps.executeUpdate();
        } catch (SQLException e) { LOG.debug("upsertStock {}: {}", row.code, e.getMessage()); }
    }

    // ═══════════════════════════════════════════════════════════════
    // Helpers
    // ═══════════════════════════════════════════════════════════════

    private <T> List<T> queryList(String sql, RowMapper<T> mapper, Object... params) {
        try (var c = conn(); var ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            try (var rs = ps.executeQuery()) {
                var list = new ArrayList<T>();
                while (rs.next()) list.add(mapper.map(rs));
                return list;
            }
        } catch (SQLException e) {
            LOG.warn("Query failed: {}", e.getMessage());
            return List.of();
        }
    }

    private static FundRow mapFundRow(ResultSet rs) throws SQLException {
        return new FundRow(rs.getString("code"), rs.getString("market"), rs.getString("report_date"),
            dbl(rs, "revenue"), dbl(rs, "net_profit"), dbl(rs, "roe"), dbl(rs, "eps"), dbl(rs, "bps"),
            dbl(rs, "gross_margin"), dbl(rs, "net_margin"), dbl(rs, "debt_ratio"), dbl(rs, "current_ratio"),
            dbl(rs, "revenue_yoy"), dbl(rs, "net_profit_yoy"), dbl(rs, "op_cf_per_share"),
            dbl(rs, "total_assets"), dbl(rs, "total_equity"));
    }

    private static StockRow mapStockRow(ResultSet rs) throws SQLException {
        return new StockRow(rs.getString("code"), rs.getString("market"), rs.getString("name"),
            rs.getString("exchange"), rs.getString("board"), rs.getString("industry"),
            rs.getString("concepts"), rs.getString("area"), rs.getString("list_date"), rs.getString("status"));
    }

    private static String formatJsonl(FundRow r) {
        var sb = new StringBuilder(256);
        sb.append("{\"reportDate\":\"").append(r.reportDate).append("\"");
        appendJson(sb, "revenue", r.revenue);
        appendJson(sb, "netProfit", r.netProfit);
        appendJson(sb, "roe", r.roe);
        appendJson(sb, "eps", r.eps);
        appendJson(sb, "bps", r.bps);
        appendJson(sb, "grossMargin", r.grossMargin);
        appendJson(sb, "netMargin", r.netMargin);
        appendJson(sb, "debtRatio", r.debtRatio);
        appendJson(sb, "currentRatio", r.currentRatio);
        appendJson(sb, "revenueYoy", r.revenueYoy);
        appendJson(sb, "netProfitYoy", r.netProfitYoy);
        appendJson(sb, "opCashFlowPerShare", r.opCfPerShare);
        appendJson(sb, "totalAssets", r.totalAssets);
        appendJson(sb, "totalEquity", r.totalEquity);
        sb.append("}");
        return sb.toString();
    }

    private static void appendJson(StringBuilder sb, String name, Double val) {
        sb.append(",\"").append(name).append("\":");
        if (val == null) sb.append("0");
        else if (val == val.longValue()) sb.append(val.longValue());
        else sb.append(val);
    }

    private static Double dbl(ResultSet rs, String col) throws SQLException {
        var v = rs.getDouble(col); return rs.wasNull() ? null : v;
    }

    private static void setDbl(PreparedStatement ps, int idx, Double v) throws SQLException {
        if (v != null) ps.setDouble(idx, v); else ps.setNull(idx, Types.DOUBLE);
    }

    private static String nd(Double v) {
        if (v == null) return "0";
        return v == v.longValue() ? String.valueOf(v.longValue()) : v.toString();
    }

    @FunctionalInterface
    private interface RowMapper<T> { T map(ResultSet rs) throws SQLException; }
}
