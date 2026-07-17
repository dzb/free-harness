package com.jujin.agent.data.db;

import com.jujin.agent.data.FundamentalsClient;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * H2-backed fundamental data store — replaces the per-stock JSONL cache.
 *
 * <p>Uses Freeway {@link Database} (from DbModule) for all persistence.
 * The {@code fin_data} table is auto-created on first use.
 */
public final class FinDataStore {

    private static final Logger LOG = LoggerFactory.getLogger(FinDataStore.class);

    private static final String DDL = """
        CREATE TABLE IF NOT EXISTS fin_data (
            code            VARCHAR(6)    NOT NULL,
            report_date     DATE          NOT NULL,
            revenue         DECIMAL(20,4),
            net_profit      DECIMAL(20,4),
            roe             DECIMAL(10,4),
            eps             DECIMAL(12,4),
            bps             DECIMAL(12,4),
            gross_margin    DECIMAL(10,4),
            net_margin      DECIMAL(10,4),
            debt_ratio      DECIMAL(10,4),
            current_ratio   DECIMAL(10,4),
            revenue_yoy     DECIMAL(10,4),
            profit_yoy      DECIMAL(10,4),
            op_cf_ps        DECIMAL(12,4),
            total_assets    DECIMAL(20,4),
            total_equity    DECIMAL(20,4),
            fetched_at      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY (code, report_date)
        )""";

    private static final String MERGE_SQL = """
        MERGE INTO fin_data (code, report_date, revenue, net_profit, roe, eps, bps,
            gross_margin, net_margin, debt_ratio, current_ratio,
            revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity)
        KEY (code, report_date)
        VALUES (:code, :report_date, :revenue, :net_profit, :roe, :eps, :bps,
            :gross_margin, :net_margin, :debt_ratio, :current_ratio,
            :revenue_yoy, :profit_yoy, :op_cf_ps, :total_assets, :total_equity)""";

    private final Database db;

    @Inject
    public FinDataStore(Database db) {
        this.db = db;
        ensureTable();
    }

    // ═══════════════════════════════════════════════════════════════
    // Setup
    // ═══════════════════════════════════════════════════════════════

    private void ensureTable() {
        db.execute(DDL);
        db.execute("CREATE INDEX IF NOT EXISTS idx_fin_code ON fin_data(code)");
        db.execute("CREATE INDEX IF NOT EXISTS idx_fin_date ON fin_data(report_date)");
    }

    // ═══════════════════════════════════════════════════════════════
    // Write
    // ═══════════════════════════════════════════════════════════════

    public void append(String code, List<FundamentalsClient.FinIndicator> indicators) {
        upsert(code, indicators);
    }

    public void upsert(String code, List<FundamentalsClient.FinIndicator> indicators) {
        if (indicators.isEmpty()) return;
        try {
            for (var ind : indicators) {
                if (ind.reportDate() == null) continue;
                db.execute(MERGE_SQL,
                    "code", code, "report_date", ind.reportDate(),
                    "revenue", ind.revenue(), "net_profit", ind.netProfit(),
                    "roe", ind.roe(), "eps", ind.eps(), "bps", ind.bps(),
                    "gross_margin", ind.grossMargin(), "net_margin", ind.netMargin(),
                    "debt_ratio", ind.debtRatio(), "current_ratio", ind.currentRatio(),
                    "revenue_yoy", ind.revenueYoy(), "profit_yoy", ind.netProfitYoy(),
                    "op_cf_ps", ind.opCashFlowPerShare(),
                    "total_assets", ind.totalAssets(), "total_equity", ind.totalEquity()
                );
            }
        } catch (Exception e) {
            LOG.warn("FinDataStore upsert failed for {}: {}", code, e.getMessage());
        }
    }

    /**
     * Patch the latest fin_data row for a stock with supplementary values.
     * Only non-null fields are updated — existing data is preserved.
     * Used by Infoway adapter to fill gaps in EastMoney data (e.g. ROE).
     */
    public void patchLatest(String code, java.util.Map<String, Double> fields) {
        if (fields.isEmpty()) return;
        var clauses = new ArrayList<String>();
        var values = new ArrayList<>();
        for (var e : fields.entrySet()) {
            if (e.getValue() == null) continue;
            switch (e.getKey()) {
                case "roe"          -> { clauses.add("roe = :roe");               values.add("roe"); values.add(e.getValue()); }
                case "gross_margin" -> { clauses.add("gross_margin = :gross_margin"); values.add("gross_margin"); values.add(e.getValue()); }
                case "net_margin"   -> { clauses.add("net_margin = :net_margin");   values.add("net_margin"); values.add(e.getValue()); }
                case "debt_ratio"   -> { clauses.add("debt_ratio = :debt_ratio");   values.add("debt_ratio"); values.add(e.getValue()); }
                case "current_ratio"-> { clauses.add("current_ratio = :current_ratio"); values.add("current_ratio"); values.add(e.getValue()); }
            }
        }
        if (clauses.isEmpty()) return;
        values.add("code"); values.add(code);
        values.add("code2"); values.add(code);
        String sql = "UPDATE fin_data SET " + String.join(", ", clauses)
            + " WHERE code = :code AND report_date = (SELECT MAX(report_date) FROM fin_data WHERE code = :code2)";
        try {
            db.execute(sql, values.toArray());
        } catch (Exception e) {
            LOG.debug("FinDataStore patchLatest skipped for {}: {}", code, e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Read
    // ═══════════════════════════════════════════════════════════════

    public List<String> queryHistory(String code, LocalDate asOf, int publishLagDays, int maxQuarters) {
        try {
            return db.query("""
                SELECT report_date, revenue, net_profit, roe, eps, bps,
                       gross_margin, net_margin, debt_ratio, current_ratio,
                       revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity
                FROM fin_data
                WHERE code = :code AND DATEADD('DAY', :lag_days, report_date) <= :as_of
                ORDER BY report_date DESC
                LIMIT :limit""",
                "code", code, "lag_days", publishLagDays,
                "as_of", asOf.toString(), "limit", maxQuarters)
                .list(FinDataEntity.class).stream()
                .map(FinDataStore::formatAsJsonl)
                .toList();
        } catch (Exception e) {
            LOG.warn("FinDataStore queryHistory failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    public String query(String code, LocalDate asOf) {
        return query(code, asOf, 90);
    }

    public String query(String code, LocalDate asOf, int publishLagDays) {
        try {
            return db.query("""
                SELECT revenue, net_profit, roe, eps
                FROM fin_data
                WHERE code = :code AND DATEADD('DAY', :lag_days, report_date) <= :as_of
                ORDER BY report_date DESC
                LIMIT 1""",
                "code", code, "lag_days", publishLagDays, "as_of", asOf.toString())
                .one(Row.class)
                .map(r -> "营收:" + nd(r.decimal("revenue"))
                    + "亿 净利:" + nd(r.decimal("net_profit"))
                    + "亿 ROE:" + nd(r.decimal("roe"))
                    + "% EPS:" + nd(r.decimal("eps")))
                .orElse("");
        } catch (Exception e) {
            LOG.warn("FinDataStore query failed for {}: {}", code, e.getMessage());
            return "";
        }
    }

    public Optional<LocalDate> earliestDate(String code) {
        try {
            return db.query("SELECT MIN(report_date) AS d FROM fin_data WHERE code = :code",
                    "code", code)
                .one(Row.class)
                .map(r -> r.date("d"));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public int count(String code) {
        try {
            return db.query("SELECT COUNT(*) AS c FROM fin_data WHERE code = :code",
                    "code", code)
                .one(Row.class).map(r -> r.integer("c")).orElse(0);
        } catch (Exception e) { return 0; }
    }

    public int totalCount() {
        try {
            return db.query("SELECT COUNT(*) AS c FROM fin_data")
                .one(Row.class).map(r -> r.integer("c")).orElse(0);
        } catch (Exception e) { return 0; }
    }

    /** Stock codes with ROE=0 or null in their latest report — candidates for Infoway enrichment. */
    public List<String> codesWithMissingRoe() {
        try {
            return db.query("""
                SELECT DISTINCT code FROM fin_data
                WHERE (roe IS NULL OR roe = 0)
                AND report_date = (SELECT MAX(report_date) FROM fin_data f2 WHERE f2.code = fin_data.code)
                """).list(Row.class).stream().map(r -> r.string("code")).toList();
        } catch (Exception e) { return List.of(); }
    }

    // ═══════════════════════════════════════════════════════════════
    // Helpers
    // ═══════════════════════════════════════════════════════════════

    private static String formatAsJsonl(FinDataEntity e) {
        var sb = new StringBuilder(256);
        sb.append("{\"reportDate\":\"").append(e.reportDate()).append("\"");
        append(sb, "revenue", e.revenue());
        append(sb, "netProfit", e.netProfit());
        append(sb, "roe", e.roe());
        append(sb, "eps", e.eps());
        append(sb, "bps", e.bps());
        append(sb, "grossMargin", e.grossMargin());
        append(sb, "netMargin", e.netMargin());
        append(sb, "debtRatio", e.debtRatio());
        append(sb, "currentRatio", e.currentRatio());
        append(sb, "revenueYoy", e.revenueYoy());
        append(sb, "netProfitYoy", e.profitYoy());
        append(sb, "opCashFlowPerShare", e.opCfPs());
        append(sb, "totalAssets", e.totalAssets());
        append(sb, "totalEquity", e.totalEquity());
        sb.append("}");
        return sb.toString();
    }

    private static void append(StringBuilder sb, String name, BigDecimal val) {
        sb.append(",\"").append(name).append("\":");
        sb.append(val != null ? val.toPlainString() : "0");
    }

    private static String nd(BigDecimal v) { return v != null ? v.toPlainString() : "0"; }
}
