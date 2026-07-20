package com.jujin.agent.data.db;

import com.jujin.agent.data.Market;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.*;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 结构化数据存储 — 统一 SQLite 后端（原生 JDBC）。
 *
 * <p>替代零散的 JSONL 缓存系统。K线仍在 {@link KlineStore}（二进制）。
 * 使用原生 JDBC + sqlite-jdbc 驱动，不依赖 freeway-db 的 DatabaseBuilder。
 */
public final class DbStore {

    private static final Logger LOG = LoggerFactory.getLogger(DbStore.class);

    private final String dbUrl;

    @Inject
    public DbStore(@Inject("appDir") Path baseDir) {
        var dbPath = baseDir.resolve("market/freeway.db").toString();
        this.dbUrl = "jdbc:sqlite:" + dbPath;
        LOG.info("DbStore opening: {}", dbUrl);
        migrate();
        LOG.info("DbStore ready");
    }

    private Connection conn() throws SQLException {
        var c = DriverManager.getConnection(dbUrl);
        // Enable WAL mode for better concurrent read/write
        try (var s = c.createStatement()) { s.execute("PRAGMA journal_mode=WAL"); }
        return c;
    }

    // ═══════════════════════════════════════════════════════════════
    // 基本面
    // ═══════════════════════════════════════════════════════════════

    public record FundRow(String code, String market, String reportDate,
                          Double revenue, Double netProfit, Double roe, Double eps, Double bps,
                          Double grossMargin, Double netMargin,
                          Double debtRatio, Double currentRatio,
                          Double revenueYoy, Double netProfitYoy,
                          Double opCfPerShare, Double totalAssets, Double totalEquity) {}

    public List<FundRow> queryFundamentals(String code, int limit) {
        var sql = "SELECT * FROM fundamentals WHERE code=? ORDER BY report_date DESC LIMIT ?";
        return queryList(sql, this::mapFundRow, code, limit);
    }

    public Optional<FundRow> queryFundamentalAsOf(String code, LocalDate asOf) {
        var sql = "SELECT * FROM fundamentals WHERE code=? AND report_date<=? ORDER BY report_date DESC LIMIT 1";
        return queryOne(sql, this::mapFundRow, code, asOf.toString());
    }

    public int upsertFundamentals(List<FundRow> rows) {
        if (rows.isEmpty()) return 0;
        var sql = "INSERT OR REPLACE INTO fundamentals "
            + "(code,market,report_date,revenue,net_profit,roe,eps,bps,"
            + "gross_margin,net_margin,debt_ratio,current_ratio,"
            + "revenue_yoy,net_profit_yoy,op_cf_per_share,total_assets,total_equity) "
            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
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
            LOG.warn("Failed to upsert fundamentals batch: {}", e.getMessage());
        }
        return n;
    }

    // ═══════════════════════════════════════════════════════════════
    // 股票信息
    // ═══════════════════════════════════════════════════════════════

    public record StockRow(String code, String market, String name,
                           String exchange, String board,
                           String industry, String concepts,
                           String area, String listDate, String status) {}

    public Optional<StockRow> getStock(String code, String market) {
        return queryOne("SELECT * FROM stock_info WHERE code=? AND market=?",
            this::mapStockRow, code, market);
    }

    public int upsertStock(StockRow row) {
        try (var c = conn(); var ps = c.prepareStatement(
            "INSERT OR REPLACE INTO stock_info "
            + "(code,market,name,exchange,board,industry,concepts,area,list_date,status) "
            + "VALUES (?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, row.code); ps.setString(2, row.market);
            ps.setString(3, row.name); ps.setString(4, row.exchange);
            ps.setString(5, row.board); ps.setString(6, row.industry);
            ps.setString(7, row.concepts); ps.setString(8, row.area);
            ps.setString(9, row.listDate); ps.setString(10, row.status);
            ps.executeUpdate();
            return 1;
        } catch (SQLException e) {
            LOG.warn("Failed to upsert stock {}: {}", row.code, e.getMessage());
            return 0;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 资金流
    // ═══════════════════════════════════════════════════════════════

    public List<String> queryFundFlow(String code, LocalDate asOf) {
        return queryList("SELECT content FROM fund_flow WHERE code=? AND date<=? ORDER BY date DESC",
            rs -> { try { return rs.getString("content"); } catch (Exception e) { return ""; } },
            code, asOf.toString());
    }

    public int upsertFundFlow(String code, String date, String content) {
        var sql = "INSERT OR REPLACE INTO fund_flow (code,market,date,content) VALUES (?,?,?,?)";
        try (var c = conn(); var ps = c.prepareStatement(sql)) {
            ps.setString(1, code); ps.setString(2, "CN");
            ps.setString(3, date); ps.setString(4, content);
            ps.executeUpdate();
            return 1;
        } catch (SQLException e) {
            LOG.warn("Failed to upsert fund flow {}: {}", code, e.getMessage());
            return 0;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 新闻
    // ═══════════════════════════════════════════════════════════════

    /** 返回格式: "title — body" */
    public List<String> queryNews(String code, LocalDate asOf) {
        return queryList("SELECT title,body FROM news WHERE code=? AND date<=? ORDER BY date DESC",
            rs -> { try { var t = rs.getString("title"); var b = rs.getString("body"); return (t != null ? t : "") + " — " + (b != null ? b : ""); } catch (Exception e) { return ""; } },
            code, asOf.toString());
    }

    public int upsertNews(String code, String date, String title, String body, String source) {
        var sql = "INSERT OR REPLACE INTO news (code,market,date,title,body,source) VALUES (?,?,?,?,?,?)";
        try (var c = conn(); var ps = c.prepareStatement(sql)) {
            ps.setString(1, code); ps.setString(2, "CN");
            ps.setString(3, date); ps.setString(4, title);
            ps.setString(5, body != null ? body : ""); ps.setString(6, source != null ? source : "");
            ps.executeUpdate();
            return 1;
        } catch (SQLException e) {
            LOG.warn("Failed to upsert news for {}: {}", code, e.getMessage());
            return 0;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 通用执行 & 批量查询
    // ═══════════════════════════════════════════════════════════════

    /** 执行带参数的 SQL（INSERT/UPDATE/DELETE），前 N 个参数来自 extraParams。 */
    void execute(String sql, List<Object> extraParams, Object... params) {
        try (var c = conn(); var ps = c.prepareStatement(sql)) {
            int idx = 1;
            for (var p : extraParams) ps.setObject(idx++, p);
            for (var p : params) ps.setObject(idx++, p);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("Execute failed: {}", e.getMessage());
        }
    }

    /** 返回最新一期 ROE 为 0 或 null 的代码列表（用于 Infoway 补数）。 */
    List<String> queryFundamentalsWithMissingRoe() {
        var sql = """
            SELECT DISTINCT code FROM fundamentals
            WHERE (roe IS NULL OR roe = 0)
            AND report_date = (SELECT MAX(report_date) FROM fundamentals f2 WHERE f2.code = fundamentals.code)
            ORDER BY code""";
        return queryList(sql, rs -> { try { return rs.getString("code"); } catch (Exception e) { return ""; } });
    }

    // ═══════════════════════════════════════════════════════════════
    // Schema
    // ═══════════════════════════════════════════════════════════════

    private void migrate() {
        LOG.info("Running schema migration...");
        try (var c = conn(); var s = c.createStatement()) {
            for (var ddl : DbSchema.ALL) s.execute(ddl);
        } catch (SQLException e) {
            LOG.warn("Schema migration failed: {}", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部工具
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

    private <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... params) {
        var list = queryList(sql, mapper, params);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    private FundRow mapFundRow(ResultSet rs) throws SQLException {
        return new FundRow(rs.getString("code"), rs.getString("market"),
            rs.getString("report_date"), dbl(rs, "revenue"), dbl(rs, "net_profit"),
            dbl(rs, "roe"), dbl(rs, "eps"), dbl(rs, "bps"),
            dbl(rs, "gross_margin"), dbl(rs, "net_margin"),
            dbl(rs, "debt_ratio"), dbl(rs, "current_ratio"),
            dbl(rs, "revenue_yoy"), dbl(rs, "net_profit_yoy"),
            dbl(rs, "op_cf_per_share"), dbl(rs, "total_assets"), dbl(rs, "total_equity"));
    }

    private StockRow mapStockRow(ResultSet rs) throws SQLException {
        return new StockRow(rs.getString("code"), rs.getString("market"),
            rs.getString("name"), rs.getString("exchange"),
            rs.getString("board"), rs.getString("industry"),
            rs.getString("concepts"), rs.getString("area"),
            rs.getString("list_date"), rs.getString("status"));
    }

    private static Double dbl(ResultSet rs, String col) {
        try { var v = rs.getDouble(col); return rs.wasNull() ? null : v; }
        catch (SQLException e) { return null; }
    }

    private static void setDbl(PreparedStatement ps, int idx, Double v) throws SQLException {
        if (v != null) ps.setDouble(idx, v); else ps.setNull(idx, Types.DOUBLE);
    }

    @FunctionalInterface
    private interface RowMapper<T> { T map(ResultSet rs) throws SQLException; }
}
