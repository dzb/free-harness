package com.jujin.harness.market.store;
import com.jujin.harness.market.store.db.DbContention;
import com.jujin.harness.market.store.db.DbWriteGate;
import com.jujin.harness.market.store.db.BatchReadPool;

import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * SQLite-backed fundamental data store — replaces the per-stock JSONL cache.
 *
 * <p>Uses Freeway {@link Database} (from DbModule) for all persistence.
 * The {@code fin_data} table is auto-created on first use.
 * Queries use named parameters ({@code :param} + {@code .bind()}) for readability.
 */
public final class FundamentalsStore {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalsStore.class);

    /** 兼容视图：每 (code, report_date) 取最新可见修订（仅供外部/旧查询，不是写入表）。 */
    private static String viewSql(String order) {
        return """
            SELECT code, report_date, publish_date, revenue, net_profit, roe, eps, bps,
                   gross_margin, net_margin, debt_ratio, current_ratio,
                   revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity, fetched_at
            FROM (
                SELECT v.*, ROW_NUMBER() OVER (
                           PARTITION BY code, report_date
                           ORDER BY %s) AS rn
                FROM fin_data_versions v
            ) WHERE rn = 1""".formatted(order);
    }

    /** 财报版本表：同一 report_date 的更正版全部保留，按 asOf 选当时可见版本。 */
    private static final String VERSIONS_DDL = """
        CREATE TABLE IF NOT EXISTS fin_data_versions (
            code            VARCHAR(6)    NOT NULL,
            report_date     DATE          NOT NULL,
            visible_date    DATE          NOT NULL,
            revision_id     VARCHAR(64)   NOT NULL DEFAULT 'legacy',
            observed_date   DATE,
            publish_date    DATE,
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
            PRIMARY KEY (code, report_date, visible_date, revision_id)
        )""";

    private static final String VERSION_SQL = """
        INSERT OR REPLACE INTO fin_data_versions
            (code, report_date, visible_date, revision_id, observed_date, publish_date,
             revenue, net_profit, roe, eps, bps, gross_margin, net_margin, debt_ratio,
             current_ratio, revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity)
        VALUES (:code, :report_date, :visible_date, :revision_id, :observed_date,
            :publish_date, :revenue, :net_profit, :roe, :eps, :bps, :gross_margin,
            :net_margin, :debt_ratio, :current_ratio, :revenue_yoy, :profit_yoy,
            :op_cf_ps, :total_assets, :total_equity)""";

    // 旧启动逻辑可能回填了错误的 legacy 行。同一可见日、同一观测日优先采用具名内容修订。
    private static final String REVISION_ORDER = "visible_date DESC, observed_date DESC, "
        + "CASE WHEN revision_id = 'legacy' THEN 1 ELSE 0 END, revision_id DESC";

    private static final String HISTORY_SQL = """
        SELECT report_date, publish_date, visible_date, observed_date,
               revenue, net_profit, roe, eps, bps,
               gross_margin, net_margin, debt_ratio, current_ratio,
               revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity
        FROM (
            SELECT v.*, ROW_NUMBER() OVER (
                       PARTITION BY report_date
                       ORDER BY %s) AS rn
            FROM fin_data_versions v
            WHERE code = :code AND
                  ((observed_date IS NOT NULL AND observed_date <= :as_of)
                   OR (observed_date IS NULL AND publish_date IS NOT NULL
                       AND publish_date <= :as_of)
                   OR (observed_date IS NULL AND publish_date IS NULL
                       AND report_date <= :cutoff))
        ) WHERE rn = 1
        ORDER BY report_date DESC
        LIMIT :limit""".formatted(REVISION_ORDER);

    private static final String QUERY_LATEST_SQL = """
        SELECT revenue, net_profit, roe, eps
        FROM (
            SELECT v.*, ROW_NUMBER() OVER (
                       PARTITION BY report_date
                       ORDER BY %s) AS rn
            FROM fin_data_versions v
            WHERE code = :code AND
                  ((observed_date IS NOT NULL AND observed_date <= :as_of)
                   OR (observed_date IS NULL AND publish_date IS NOT NULL
                       AND publish_date <= :as_of)
                   OR (observed_date IS NULL AND publish_date IS NULL
                       AND report_date <= :cutoff))
        ) WHERE rn = 1
        ORDER BY report_date DESC
        LIMIT 1""".formatted(REVISION_ORDER);

    private final Database db;
    private final DuckDbAnalyticsReader analytics;
    /** 独立只读连接池（2026-12-24）：普通读不再撞采集线程的主池事务守卫。 */
    private volatile BatchReadPool readPool;

    @Inject
    public FundamentalsStore(Database db) {
        this.db = db;
        this.analytics = DuckDbAnalyticsReader.fromEnvironment(db);
        ensureTable();
    }

    /** 读走 BatchReadPool 的同文件独立池；写仍走主池。 */
    public FundamentalsStore(Database db, BatchReadPool readPool) {
        this(db);
        this.readPool = readPool;
    }

    private FundamentalsStore readView() {
        return readPool != null && !db.inTransaction() ? readPool.fundamentalsStore() : this;
    }

    private boolean useReadPool() {
        return readPool != null && !db.inTransaction();
    }

    // ═══════════════════════════════════════════════════════════════
    // Setup
    // ═══════════════════════════════════════════════════════════════

    private void ensureTable() {
        db.execute(VERSIONS_DDL);
        migrateVersionTableIfNeeded();
        migrateSnapshotTableIfNeeded();
        ensureLatestView();
        db.execute("DROP INDEX IF EXISTS idx_fin_code");
        db.execute("DROP INDEX IF EXISTS idx_fin_date");
        db.execute("DROP INDEX IF EXISTS idx_fin_publish_date");
        db.execute("CREATE INDEX IF NOT EXISTS idx_fin_versions_report_date"
            + " ON fin_data_versions(report_date)");
        db.execute("CREATE INDEX IF NOT EXISTS idx_fin_versions_publish_date"
            + " ON fin_data_versions(publish_date)");
    }

    private String objectTypeSqlite(String name) {
        try {
            return db.query("SELECT type FROM sqlite_master WHERE name = :n", name)
                .one(Row.class).map(r -> r.asString("type")).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 旧库把 {@code fin_data} 作为快照表与 {@code fin_data_versions} 双写。
     * 收敛：快照表行按“仅迁移尚无任何历史修订的报告期”并入版本表，随后删除快照表；
     * {@code fin_data} 由 {@link #ensureLatestView()} 重建为兼容视图。
     */
    private void migrateSnapshotTableIfNeeded() {
        if (!"table".equalsIgnoreCase(objectTypeSqlite("fin_data"))) return;
        try {
            // 只迁移尚无任何历史修订的报告期；当前快照可能已包含后续更正。
            db.execute("""
                INSERT OR IGNORE INTO fin_data_versions
                    (code, report_date, visible_date, revision_id, observed_date, publish_date,
                     revenue, net_profit, roe, eps, bps, gross_margin, net_margin, debt_ratio,
                     current_ratio, revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity)
                SELECT code, report_date, COALESCE(publish_date, report_date), 'legacy',
                       publish_date, publish_date,
                       revenue, net_profit, roe, eps, bps, gross_margin, net_margin, debt_ratio,
                       current_ratio, revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity
                FROM fin_data f
                WHERE NOT EXISTS (
                    SELECT 1 FROM fin_data_versions v
                    WHERE v.code = f.code AND v.report_date = f.report_date)""");
            db.execute("DROP TABLE fin_data");
            LOG.info("fin_data 快照表已收敛：真源 fin_data_versions，fin_data 改为兼容视图");
        } catch (Exception e) {
            LOG.warn("fin_data 快照表收敛失败（保留旧表）: {}", e.getMessage());
        }
    }

    private void ensureLatestView() {
        if ("table".equalsIgnoreCase(objectTypeSqlite("fin_data"))) return; // 迁移失败时保留旧表
        try {
            db.execute("CREATE VIEW IF NOT EXISTS fin_data AS " + viewSql(REVISION_ORDER));
        } catch (Exception e) {
            LOG.warn("fin_data 兼容视图创建失败: {}", e.getMessage());
        }
    }

    /** 旧版本表没有 revision_id/observed_date：重建后把旧行标为 legacy。 */
    private void migrateVersionTableIfNeeded() {
        // 用 PRAGMA 探测列存在性，不用 `SELECT … LIMIT 0` 吃异常（会打 WARN + 堆栈）。
        boolean hasRevision = false;
        for (Row r : db.query("PRAGMA table_info(fin_data_versions)").list(Row.class)) {
            if ("revision_id".equals(r.asString("name"))) { hasRevision = true; break; }
        }
        if (hasRevision) return;
        try {
            db.execute("ALTER TABLE fin_data_versions RENAME TO fin_data_versions_legacy");
            db.execute(VERSIONS_DDL);
            db.execute("""
                INSERT INTO fin_data_versions
                    (code, report_date, visible_date, revision_id, observed_date, publish_date,
                     revenue, net_profit, roe, eps, bps, gross_margin, net_margin, debt_ratio,
                     current_ratio, revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity)
                SELECT code, report_date, COALESCE(visible_date, publish_date, report_date),
                       'legacy', publish_date, publish_date,
                       revenue, net_profit, roe, eps, bps, gross_margin, net_margin, debt_ratio,
                       current_ratio, revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity
                FROM fin_data_versions_legacy""");
            db.execute("DROP TABLE fin_data_versions_legacy");
            LOG.info("fin_data_versions 已迁移：增加 revision_id/observed_date");
        } catch (Exception e) {
            LOG.warn("fin_data_versions 迁移失败: {}", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Write
    // ═══════════════════════════════════════════════════════════════

    public void append(String code, List<FundamentalsClient.FinIndicator> indicators) {
        upsert(code, indicators);
    }

    public void upsert(String code, List<FundamentalsClient.FinIndicator> indicators) {
        DbWriteGate.run(() -> {
            if (indicators.isEmpty()) return;
            // 审计 2026-11-18 P1-3③：多行 upsert 包事务——失败全量回滚，不再半写
            // （部分季度的行写入、部分没写）。失败仍记 warn 并吞掉（调用方为采集/
            // 复盘链路，失败不致命），但至少库内不会再出现不完整快照。
            try {
                db.transaction(() -> {
                    for (var ind : indicators) {
                        if (ind.reportDate() == null) continue;
                        LocalDate reportDate = LocalDate.parse(ind.reportDate().substring(0, 10));
                        LocalDate publishDate = parseDate(ind.publishDate());
                        LocalDate visibleDate = publishDate != null ? publishDate : reportDate;
                        String revisionId = revisionId(ind, publishDate);
                        boolean exists = db.query("SELECT 1 AS x FROM fin_data_versions"
                                + " WHERE code = :c AND report_date = :r AND revision_id = :v")
                            .bind("c", code).bind("r", reportDate).bind("v", revisionId)
                            .one(Row.class).isPresent();
                        if (!exists) {
                            // 同一公告日的不同内容 = 同日更正：旧修订保留，实际首次观测
                            // 记为今天，历史 as-of 仍看到旧版；不同公告日的更正则按公告日。
                            boolean anyForReport = db.query("SELECT 1 AS x FROM fin_data_versions"
                                    + " WHERE code = :c AND report_date = :r")
                                .bind("c", code).bind("r", reportDate)
                                .one(Row.class).isPresent();
                            boolean sameVisible = db.query("SELECT 1 AS x FROM fin_data_versions"
                                    + " WHERE code = :c AND report_date = :r AND visible_date = :v")
                                .bind("c", code).bind("r", reportDate).bind("v", visibleDate)
                                .one(Row.class).isPresent();
                            LocalDate observed = anyForReport && sameVisible
                                ? com.jujin.harness.market.TimeUtils.nowCn()
                                : publishDate;
                            db.query(VERSION_SQL)
                                .bind("code", code)
                                .bind("report_date", reportDate)
                                .bind("visible_date", visibleDate)
                                .bind("revision_id", revisionId)
                                .bind("observed_date", observed)
                                .bind("publish_date", publishDate)
                                .bind("revenue", ind.revenue())
                                .bind("net_profit", ind.netProfit())
                                .bind("roe", ind.roe())
                                .bind("eps", ind.eps())
                                .bind("bps", ind.bps())
                                .bind("gross_margin", ind.grossMargin())
                                .bind("net_margin", ind.netMargin())
                                .bind("debt_ratio", ind.debtRatio())
                                .bind("current_ratio", ind.currentRatio())
                                .bind("revenue_yoy", ind.revenueYoy())
                                .bind("profit_yoy", ind.netProfitYoy())
                                .bind("op_cf_ps", ind.opCashFlowPerShare())
                                .bind("total_assets", ind.totalAssets())
                                .bind("total_equity", ind.totalEquity())
                                .execute();
                        }
                    }
                });
            } catch (Exception e) {
                // A10：整批事务失败 = 全部未写入（不是"部分成功"）——error 记录，
                // 调用方可据此决定重试；不要静默当成已写入。
                LOG.error("FundamentalsStore upsert failed for {} (整批回滚，0 行写入): {}",
                    code, e.getMessage());
            }
        });
    }


    // ═══════════════════════════════════════════════════════════════
    // Read
    // ═══════════════════════════════════════════════════════════════

    public List<String> queryHistory(String code, LocalDate asOf, int publishLagDays, int maxQuarters) {
        if (useReadPool()) return readView().queryHistory(code, asOf, publishLagDays, maxQuarters);
        try {
            return queryHistoryOrThrow(code, asOf, publishLagDays, maxQuarters);
        } catch (Exception e) {
            // 事务竞争不能再冒充"没有财报"：记数并抛专用异常，让调用方显式看到缺口。
            DbContention.rethrowIfContention(e, "FundamentalsStore.queryHistory");
            LOG.warn("FundamentalsStore queryHistory failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    /**
     * 严格版 queryHistory：被 DB 事务竞争拒绝时抛 {@link DbContention.DbRejectedException}。
     *
     * <p>批处理（{@code BatchScoreEngine}）用它区分"该股没有财报（正常跳过）"与
     * "查询被并发写事务拒掉（结果残缺，必须计数）"——旧实现两者都是空列表。
     */
    public List<String> queryHistoryStrict(String code, LocalDate asOf, int publishLagDays,
                                           int maxQuarters) {
        if (useReadPool()) return readView().queryHistoryStrict(code, asOf, publishLagDays, maxQuarters);
        try {
            return queryHistoryOrThrow(code, asOf, publishLagDays, maxQuarters);
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.queryHistoryStrict");
            if (DbContention.matches(e)) {
                DbContention.record();
                throw new DbContention.DbRejectedException(code, e);
            }
            throw e instanceof RuntimeException re ? re
                : new IllegalStateException("基本面查询失败: " + code, e);
        }
    }

    private List<String> queryHistoryOrThrow(String code, LocalDate asOf, int publishLagDays,
                                             int maxQuarters) {
        if (analytics != null) {
            try {
                var rows = analytics.queryHistory(code, asOf, publishLagDays, maxQuarters);
                if (rows != null) return rows;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.queryHistoryOrThrow");
                LOG.warn("FundamentalsStore analytics queryHistory failed ({}), fallback sqlite: {}",
                    code, e.getMessage());
            }
        }
        return db.query(HISTORY_SQL)
            .bind("code", code)
            .bind("cutoff", asOf.minusDays(publishLagDays).toString())
            .bind("as_of", asOf.toString())
            .bind("limit", maxQuarters)
            .list(FinDataEntity.class).stream()
            .map(FundamentalsStore::formatAsJsonl)
            .toList();
    }

    public String query(String code, LocalDate asOf) {
        if (useReadPool()) return readView().query(code, asOf);
        return query(code, asOf, 90);
    }

    public String query(String code, LocalDate asOf, int publishLagDays) {
        if (useReadPool()) return readView().query(code, asOf, publishLagDays);
        if (analytics != null) {
            try {
                var e = analytics.queryLatest(code, asOf, publishLagDays);
                if (e != null) {
                    return "营收:" + nd(e.revenue()) + "亿 净利:" + nd(e.netProfit())
                        + "亿 ROE:" + nd(e.roe()) + "% EPS:" + nd(e.eps());
                }
                if (analytics.hasDataset("fin_data_versions")) return "";
            } catch (Exception ex) {
                LOG.warn("FundamentalsStore analytics query failed ({}), fallback sqlite: {}",
                    code, ex.getMessage());
            }
        }
        try {
            return db.query(QUERY_LATEST_SQL)
                .bind("code", code)
                .bind("cutoff", asOf.minusDays(publishLagDays).toString())
                .bind("as_of", asOf.toString())
                .one(Row.class)
                .map(r -> "营收:" + nd(r.asBigDecimal("revenue"))
                    + "亿 净利:" + nd(r.asBigDecimal("net_profit"))
                    + "亿 ROE:" + nd(r.asBigDecimal("roe"))
                    + "% EPS:" + nd(r.asBigDecimal("eps")))
                .orElse("");
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.query");
            LOG.warn("FundamentalsStore query failed for {}: {}", code, e.getMessage());
            return "";
        }
    }

    /**
     * 该 code 全部财报原始行（report_date 升序）——估值序列计算用
     * （{@code ValuationService} 的 TTM/PB 分位需逐期 publish_date 对齐，
     *  现有 query/queryHistory 返回格式化字符串，无法参与数值计算）。
     */
    public List<FinDataEntity> queryRows(String code) {
        if (useReadPool()) return readView().queryRows(code);
        if (analytics != null) {
            try {
                var rows = analytics.queryRows(code);
                if (rows != null) return rows;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.queryRows");
                LOG.warn("FundamentalsStore analytics queryRows failed ({}), fallback sqlite: {}",
                    code, e.getMessage());
            }
        }
        try {
            return db.query("SELECT * FROM fin_data WHERE code = :code ORDER BY report_date")
                .bind("code", code)
                .list(FinDataEntity.class);
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.queryRows");
            LOG.warn("FundamentalsStore queryRows failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    /**
     * 该 code 的财报全部历史修订（含 observed_date 在未来的更正），
     * 供 asOf 时点逐报告期选当时最后可见版本。不要用 queryRows（每报告期只留最新）。
     */
    public List<FinDataEntity> queryRowsAllRevisions(String code) {
        if (useReadPool()) return readView().queryRowsAllRevisions(code);
        if (analytics != null) {
            try {
                var rows = analytics.queryRowsAllRevisions(code);
                if (rows != null) return rows;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.queryRowsAllRevisions");
                LOG.warn("FundamentalsStore analytics queryRowsAllRevisions failed ({}), fallback sqlite: {}",
                    code, e.getMessage());
            }
        }
        try {
            return db.query("SELECT code, report_date, publish_date, visible_date, observed_date,"
                + " revenue, net_profit, roe, eps, bps, gross_margin, net_margin, debt_ratio,"
                + " current_ratio, revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity"
                + " FROM fin_data_versions WHERE code = :code"
                + " ORDER BY report_date DESC, " + REVISION_ORDER)
                .bind("code", code).list(FinDataEntity.class);
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.queryRowsAllRevisions");
            LOG.warn("FundamentalsStore queryRowsAllRevisions failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    /**
     * 全市场每代码按 report_date 去重后的最新可见修订（批量预取用；与逐码 queryRows 同口径）。
     */
    public Map<String, List<FinDataEntity>> queryRowsByCode() {
        if (useReadPool()) return readView().queryRowsByCode();
        if (analytics != null) {
            try {
                var rows = analytics.queryRowsByCode();
                if (rows != null) return rows;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.queryRowsByCode");
                LOG.warn("FundamentalsStore analytics queryRowsByCode failed, fallback sqlite: {}",
                    e.getMessage());
            }
        }
        try {
            var out = new java.util.LinkedHashMap<String, List<FinDataEntity>>();
            for (var e : db.query("SELECT * FROM fin_data ORDER BY code, report_date")
                    .list(FinDataEntity.class)) {
                out.computeIfAbsent(e.code(), k -> new java.util.ArrayList<>()).add(e);
            }
            return out;
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.queryRowsByCode");
            LOG.warn("FundamentalsStore queryRowsByCode failed: {}", e.getMessage());
            return Map.of();
        }
    }

    /**
     * 全市场财报版本一次性装入内存（面板批处理用）——避免每个评分日对 5k 只股票各查一次。
     *
     * <p>从 {@code fin_data_versions} 读取，组内按 report_date、visible_date 降序；同一报告日
     * 会包含多个更正版本。调用方必须按 asOf/lag 选“当时最后可见版本”，不能再读最新表。
     */
    public Map<String, List<FinDataEntity>> loadAllRows() {
        if (useReadPool()) return readView().loadAllRows();
        if (analytics != null) {
            try {
                var all = analytics.loadAllRows();
                if (all != null) return all;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.loadAllRows");
                LOG.warn("FundamentalsStore analytics loadAllRows failed, fallback sqlite: {}",
                    e.getMessage());
            }
        }
        try {
            var out = new java.util.LinkedHashMap<String, List<FinDataEntity>>();
            String sql = "SELECT code, report_date, publish_date, visible_date, observed_date,"
                + " revenue, net_profit, roe, eps, bps, gross_margin, net_margin, debt_ratio,"
                + " current_ratio, revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity"
                + " FROM fin_data_versions"
                + " ORDER BY code, report_date DESC, " + REVISION_ORDER;
            for (var e : db.query(sql).list(FinDataEntity.class)) {
                out.computeIfAbsent(e.code(), k -> new java.util.ArrayList<>()).add(e);
            }
            return out;
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.loadAllRows");
            LOG.warn("FundamentalsStore loadAllRows failed: {}", e.getMessage());
            return Map.of();
        }
    }

    /** 覆盖账本视图（一码一行）：最早/最新报告期 + 去重季报数。 */
    public record CoverageRow(String code, LocalDate firstDate, LocalDate lastDate, int quarters) {}

    /**
     * 全市场覆盖聚合 — 单条 GROUP BY，不逐码扫明细（覆盖 API 只读账本口径）。
     * 基本面表没有独立账本表，这里直接聚合 {@code fin_data}（走 report_date 索引）。
     */
    public java.util.List<CoverageRow> coverageRows() {
        if (useReadPool()) return readView().coverageRows();
        if (analytics != null) {
            try {
                var rows = analytics.coverageRows();
                if (rows != null) return rows;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.coverageRows");
                LOG.warn("FundamentalsStore analytics coverageRows failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var out = new java.util.ArrayList<CoverageRow>();
        try {
            for (var r : db.query("SELECT code, MIN(report_date) AS f, MAX(report_date) AS l,"
                    + " COUNT(DISTINCT report_date) AS q FROM fin_data GROUP BY code ORDER BY code")
                .list(Row.class)) {
                out.add(new CoverageRow(r.asString("code"), r.asLocalDate("f"), r.asLocalDate("l"),
                    r.asInt("q") != null ? r.asInt("q") : 0));
            }
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.coverageRows");
            LOG.warn("FundamentalsStore coverageRows failed: {}", e.getMessage());
        }
        return out;
    }

    /** 某码已有的季报报告期（季末日期集合）— 单码缺口逐季定位用。 */
    public java.util.Set<LocalDate> quarterEnds(String code) {
        if (useReadPool()) return readView().quarterEnds(code);
        if (analytics != null) {
            try {
                var rows = analytics.quarterEnds(code);
                if (rows != null) return rows;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.quarterEnds");
                LOG.warn("FundamentalsStore analytics quarterEnds failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var out = new java.util.HashSet<LocalDate>();
        try {
            for (var r : db.query("SELECT DISTINCT report_date AS d FROM fin_data WHERE code = :code")
                .bind("code", code).list(Row.class)) {
                var d = r.asLocalDate("d");
                if (d != null) out.add(d);
            }
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.quarterEnds");
            LOG.warn("FundamentalsStore quarterEnds failed for {}: {}", code, e.getMessage());
        }
        return out;
    }

    public Optional<LocalDate> earliestDate(String code) {
        if (useReadPool()) return readView().earliestDate(code);
        if (analytics != null) {
            try {
                var d = analytics.earliestReportDate(code);
                if (d != null) return d;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.earliestDate");
                LOG.warn("FundamentalsStore analytics earliestDate failed, fallback sqlite: {}", e.getMessage());
            }
        }
        try {
            return db.query("SELECT MIN(report_date) AS d FROM fin_data WHERE code = :code")
                .bind("code", code)
                .one(Row.class)
                .map(r -> r.asLocalDate("d"));
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.earliestDate");
            return Optional.empty();
        }
    }

    /** 最近一次基本面抓取时间（fetched_at）— 用于持久缓存新鲜度判断。 */
    public Optional<Instant> latestFetchedAt(String code) {
        if (useReadPool()) return readView().latestFetchedAt(code);
        if (analytics != null) {
            try {
                var at = analytics.latestFetchedAt(code);
                if (at != null) return at;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.latestFetchedAt");
                LOG.warn("FundamentalsStore analytics latestFetchedAt failed, fallback sqlite: {}", e.getMessage());
            }
        }
        try {
            var row = db.query("SELECT MAX(fetched_at) AS fetched_at FROM fin_data WHERE code = :code")
                .bind("code", code)
                .one(Row.class)
                .orElse(null);
            if (row == null) return Optional.empty();
            return DataUtils.toInstant(row.raw("fetched_at"));
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.latestFetchedAt");
            return Optional.empty();
        }
    }

    /** 最新报告期是否已经记录实际公告日期。 */
    public boolean latestHasPublishDate(String code) {
        if (useReadPool()) return readView().latestHasPublishDate(code);
        if (analytics != null) {
            try {
                var has = analytics.latestHasPublishDate(code);
                if (has != null) return has;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.latestHasPublishDate");
                LOG.warn("FundamentalsStore analytics latestHasPublishDate failed, fallback sqlite: {}", e.getMessage());
            }
        }
        try {
            return db.query("SELECT publish_date FROM fin_data WHERE code = :code"
                    + " ORDER BY report_date DESC LIMIT 1")
                .bind("code", code)
                .one(Row.class)
                .map(r -> r.asLocalDate("publish_date") != null)
                .orElse(false);
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.latestHasPublishDate");
            return false;
        }
    }

    /**
     * 财报历史可回放范围：最早/最晚实际观测日、版本数、覆盖代码/季度数，
     * 以及旧迁移遗留修订数（legacy>0 表示迁移前同公告日旧版不可还原）。
     */
    public ReplayCoverage replayCoverage() {
        if (useReadPool()) return readView().replayCoverage();
        return replayCoverage(null);
    }

    /** 单只股票的可回放范围；参数为空时等同于全市场。 */
    public ReplayCoverage replayCoverage(String code) {
        if (useReadPool()) return readView().replayCoverage(code);
        if (analytics != null) {
            try {
                var rc = analytics.replayCoverage(code);
                if (rc != null) return rc;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.replayCoverage");
                LOG.warn("FundamentalsStore analytics replayCoverage failed, fallback sqlite: {}", e.getMessage());
            }
        }
        try {
            var r = db.query("""
                SELECT MIN(COALESCE(observed_date, visible_date, report_date)) AS a,
                       MAX(COALESCE(observed_date, visible_date, report_date)) AS b,
                       COUNT(*) AS versions,
                       COUNT(DISTINCT code) AS codes,
                       COUNT(DISTINCT report_date) AS quarters,
                       SUM(CASE WHEN revision_id = 'legacy' THEN 1 ELSE 0 END) AS legacy
                FROM fin_data_versions
                """ + (code == null ? "" : " WHERE code = :code"),
                code == null ? new Object[0] : new Object[]{code}).one(Row.class);
            if (r.isEmpty()) return ReplayCoverage.EMPTY;
            return new ReplayCoverage(
                r.get().asLocalDate("a"), r.get().asLocalDate("b"),
                nzLong(r.get().asLong("versions")), nzLong(r.get().asLong("codes")),
                nzLong(r.get().asLong("quarters")), nzLong(r.get().asLong("legacy")));
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.replayCoverage");
            LOG.warn("FundamentalsStore replayCoverage failed: {}", e.getMessage());
            return ReplayCoverage.EMPTY;
        }
    }

    private static long nzLong(Long v) { return v == null ? 0 : v; }

    public record ReplayCoverage(LocalDate replayFrom, LocalDate replayTo,
                                 long versions, long codes, long quarters,
                                 long legacyRevisions) {
        public static final ReplayCoverage EMPTY = new ReplayCoverage(
            null, null, 0, 0, 0, 0);

        public java.util.Map<String, Object> toJson() {
            var m = new java.util.LinkedHashMap<String, Object>();
            m.put("replayFrom", replayFrom != null ? replayFrom.toString() : null);
            m.put("replayTo", replayTo != null ? replayTo.toString() : null);
            m.put("versions", versions);
            m.put("codes", codes);
            m.put("quarters", quarters);
            m.put("legacyRevisions", legacyRevisions);
            m.put("completeHistory", versions > 0 && legacyRevisions == 0);
            return m;
        }
    }

    /** 当前股票还有多少财务行未记录公告日期。 */
    public int missingPublishDateCount(String code) {
        if (useReadPool()) return readView().missingPublishDateCount(code);
        if (analytics != null) {
            try {
                var c = analytics.missingPublishDateCount(code);
                if (c != null) return c;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.missingPublishDateCount");
                LOG.warn("FundamentalsStore analytics missingPublishDateCount failed, fallback sqlite: {}", e.getMessage());
            }
        }
        try {
            return db.query("SELECT COUNT(*) AS c FROM fin_data"
                    + " WHERE code = :code AND publish_date IS NULL")
                .bind("code", code)
                .one(Row.class)
                .map(r -> r.asInt("c"))
                .orElse(0);
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.missingPublishDateCount");
            return 0;
        }
    }

    /** 将公告日期补写到已有报告期行，不改动任何财务指标。 */
    public int patchPublishDates(String code, Map<LocalDate, LocalDate> dates) {
        if (dates == null || dates.isEmpty()) return 0;
        try {
            int[] patched = {0};
            // 版本表 visible_date/publish_date/observed_date 同事务补写（S1；fin_data 是视图）。
            db.transaction(() -> {
                for (var e : dates.entrySet()) {
                    db.query("UPDATE OR IGNORE fin_data_versions SET visible_date = :p"
                            + " WHERE code = :code AND report_date = :report_date"
                            + " AND (visible_date IS NULL OR visible_date = report_date)")
                        .bind("p", e.getValue())
                        .bind("code", code)
                        .bind("report_date", e.getKey())
                        .execute();
                    db.query("UPDATE fin_data_versions SET observed_date = :p"
                            + " WHERE code = :code AND report_date = :report_date"
                            + " AND observed_date IS NULL")
                        .bind("p", e.getValue())
                        .bind("code", code)
                        .bind("report_date", e.getKey())
                        .execute();
                    db.query("UPDATE fin_data_versions SET publish_date = :p"
                            + " WHERE code = :code AND report_date = :report_date"
                            + " AND publish_date IS NULL")
                        .bind("p", e.getValue())
                        .bind("code", code)
                        .bind("report_date", e.getKey())
                        .execute();
                    boolean existed = db.query("SELECT 1 AS x FROM fin_data_versions"
                            + " WHERE code = :code AND report_date = :report_date LIMIT 1")
                        .bind("code", code)
                        .bind("report_date", e.getKey())
                        .one(Row.class).isPresent();
                    if (existed) patched[0]++;
                }
            });
            return patched[0];
        } catch (Exception ex) {
            LOG.warn("FundamentalsStore publish-date patch failed for {}: {}", code, ex.getMessage());
            return 0;
        }
    }

    /** 最新报告期（数据路由 freshness 判定用）。 */
    public java.util.Optional<java.time.LocalDate> latestReportDate(String code) {
        if (useReadPool()) return readView().latestReportDate(code);
        if (analytics != null) {
            try {
                var d = analytics.latestReportDate(code);
                if (d != null) return d;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.latestReportDate");
                LOG.warn("FundamentalsStore analytics latestReportDate failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var rows = db.query("SELECT MAX(report_date) AS d FROM fin_data WHERE code = ?", code)
            .list(Row.class);
        var d = rows.isEmpty() ? null : rows.get(0).asString("d");
        try { return d == null ? java.util.Optional.empty() : java.util.Optional.of(java.time.LocalDate.parse(d)); }
        catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.latestReportDate");
            return java.util.Optional.empty();
        }
    }

    public int count(String code) {
        if (useReadPool()) return readView().count(code);
        if (analytics != null) {
            try {
                var c = analytics.countReports(code);
                if (c != null) return c;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.count");
                LOG.warn("FundamentalsStore analytics count failed, fallback sqlite: {}", e.getMessage());
            }
        }
        try {
            return db.query("SELECT COUNT(*) AS c FROM fin_data WHERE code = :code")
                .bind("code", code)
                .one(Row.class).map(r -> r.asInt("c")).orElse(0);
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.count");
            return 0;
        }
    }

    public int totalCount() {
        if (useReadPool()) return readView().totalCount();
        if (analytics != null) {
            try {
                var c = analytics.totalReportCount();
                if (c != null) return c;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.totalCount");
                LOG.warn("FundamentalsStore analytics totalCount failed, fallback sqlite: {}", e.getMessage());
            }
        }
        try {
            return db.query("SELECT COUNT(*) AS c FROM fin_data")
                .one(Row.class).map(r -> r.asInt("c")).orElse(0);
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.totalCount");
            return 0;
        }
    }


    // ═══════════════════════════════════════════════════════════════
    // Helpers
    // ═══════════════════════════════════════════════════════════════

    /** 内容修订标识：同一报告期/公告日的不同内容必须保留为不同修订。 */
    static String revisionId(FundamentalsClient.FinIndicator ind, LocalDate publishDate) {
        String raw = String.join("|",
            String.valueOf(publishDate),
            String.valueOf(ind.revenue()), String.valueOf(ind.netProfit()),
            String.valueOf(ind.roe()), String.valueOf(ind.eps()),
            String.valueOf(ind.bps()), String.valueOf(ind.grossMargin()),
            String.valueOf(ind.netMargin()), String.valueOf(ind.debtRatio()),
            String.valueOf(ind.currentRatio()), String.valueOf(ind.revenueYoy()),
            String.valueOf(ind.netProfitYoy()), String.valueOf(ind.opCashFlowPerShare()),
            String.valueOf(ind.totalAssets()), String.valueOf(ind.totalEquity()));
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "FundamentalsStore.totalCount");
            return Integer.toHexString(raw.hashCode());
        }
    }

    public static String formatAsJsonl(FinDataEntity e) {
        var sb = new StringBuilder(256);
        sb.append("{\"reportDate\":\"").append(e.reportDate()).append("\"");
        sb.append(",\"publishDate\":");
        if (e.publishDate() != null) sb.append("\"").append(e.publishDate()).append("\"");
        else sb.append("null");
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

    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) return null;
        try { return LocalDate.parse(value.substring(0, 10)); }
        catch (RuntimeException e) { return null; }
    }

    private static void append(StringBuilder sb, String name, BigDecimal val) {
        sb.append(",\"").append(name).append("\":");
        // 保留 null 语义；0 是真实财务值，不能代替“数据缺失”。
        sb.append(val != null ? val.toPlainString() : "null");
    }

    private static String nd(BigDecimal v) { return v != null ? v.toPlainString() : "0"; }
}
