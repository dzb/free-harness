package com.jujin.harness.market.store;
import com.jujin.harness.market.store.db.DbContention;
import com.jujin.harness.market.store.db.DbWriteGate;
import com.jujin.harness.market.store.db.BatchReadPool;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.market.StockIdentity;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Database-backed K-line storage — uses Freeway {@link Database} (SQLite)。
 *
 * <p>Replaces the old per-stock binary file format. Auto-creates table on first use.
 * A 股单市场（CN）存储；港股/美股已随多市场支持移除。
 *
 * <h3>Schema</h3>
 * <pre>
 * kline_{period} (market, code, trade_date)
 *   market      CHAR(2)      PK   — 定长: CN
 *   code        CHAR(6)      PK   — 定长: 6 位 A 股代码
 *   trade_date  DATE         PK
 *   open        DECIMAL(12,4)
 *   high        DECIMAL(12,4)
 *   low         DECIMAL(12,4)
 *   close       DECIMAL(12,4)
 *   volume      BIGINT
 *   amount      DECIMAL(20,4)
 * </pre>
 */
public final class KLineStore {


    /**
     * 复权因子覆盖不足（数据质量，不是 DB 故障）。消费方可以跳过该股；
     * DB/事务异常仍走普通运行时异常，不能被当成"无数据"静默吞掉。
     */
    public static final class FactorCoverageException extends IllegalStateException {
        public FactorCoverageException(String message) { super(message); }
        public FactorCoverageException(String message, Throwable cause) { super(message, cause); }
    }

    /** 存量 K 线口径与请求口径不一致（数据完整性错误，不能当作缺因子跳过）。 */
    public static final class AdjustmentMismatchException extends IllegalStateException {
        public AdjustmentMismatchException(String message) { super(message); }
    }

    private static final Logger LOG = LoggerFactory.getLogger(KLineStore.class);
    /** 查询失败计数（健康检查/指标暴露；A10：区分空数据与后端故障）。 */
    private static final java.util.concurrent.atomic.AtomicLong QUERY_FAILURES =
        new java.util.concurrent.atomic.AtomicLong();

    /** 累计查询失败次数（运维观测面）。 */
    public static long queryFailureCount() { return QUERY_FAILURES.get(); }

    /** 累计"被 DB 事务竞争拒绝"的查询数（{@link DbContention#count()} 的便捷入口）。 */
    public static long dbRejectionCount() { return DbContention.count(); }

    private static final String TABLE_DAILY = "kline_daily";

    /** 覆盖账本（V3）— 每码数据完整性状态：一次全表聚合初始化后随写入增量维护。 */
    public static final String TABLE_COVERAGE = "data_coverage";

    private static final String COVERAGE_DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE_COVERAGE + " (\n"
        + "    market            CHAR(2)    NOT NULL,\n"
        + "    code              CHAR(6)    NOT NULL,\n"
        + "    period            VARCHAR(8) NOT NULL,\n"
        + "    first_date        DATE,\n"
        + "    last_date         DATE,\n"
        + "    bars              INT,\n"
        + "    updated_at        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,\n"
        + "    PRIMARY KEY (market, code, period)\n"
        + ")";

    /** 因子覆盖账本（从 data_coverage 拆出，独立于 K 线周期）。 */
    public static final String TABLE_FACTOR_COVERAGE = "factor_coverage";

    private static final String FACTOR_COVERAGE_DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE_FACTOR_COVERAGE + " (\n"
        + "    market            CHAR(2)    NOT NULL,\n"
        + "    code              CHAR(6)    NOT NULL,\n"
        + "    first_date        DATE,\n"
        + "    last_date         DATE,\n"
        + "    factor_version    BIGINT     DEFAULT 0,\n"
        + "    updated_at        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,\n"
        + "    PRIMARY KEY (market, code)\n"
        + ")";

    private static final String DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE_DAILY + " (\n"
        + "    market      CHAR(2)       NOT NULL,\n"
        + "    code        CHAR(6)       NOT NULL,\n"
        + "    trade_date  DATE          NOT NULL,\n"
        + "    open        DECIMAL(12,4),\n"
        + "    high        DECIMAL(12,4),\n"
        + "    low         DECIMAL(12,4),\n"
        + "    close       DECIMAL(12,4),\n"
        + "    volume      BIGINT,\n"
        + "    amount      DECIMAL(20,4),\n"
        + "    adjust      VARCHAR(4)    NOT NULL DEFAULT 'NONE',\n"
        + "    PRIMARY KEY (market, code, trade_date)\n"
        + ")";

    /**
     * 复权口径（表级属性，同一代码全行同口径）：
     * <ul>
     *   <li>{@code NONE} — 不复权（预留；CN 当前无写入方）</li>
     *   <li>{@code QFQ} — 前复权（腾讯 fqkline 与 Baidu getstockquotation 均为前复权，
     *       统一标记 QFQ；腾讯封禁时百度兜底数据同样标注 QFQ，腾讯恢复后全量覆盖）</li>
     *   <li>{@code HFQ} — 后复权（预留）</li>
     * </ul>
     * 口径显式建模：消费方（指标/回测）必须先确认口径再计算。
     * <p>复权因子可自算：任意两锚点 qfq 间为常数标量比（同股），
     * 因子 = qfq(t)/raw(t) 分段台阶，配合不复权即可任锚点推导 — 需求精确绝对价时启用。
     */
    public static final String ADJUST_NONE = "NONE";
    public static final String ADJUST_QFQ = "QFQ";
    public static final String ADJUST_HFQ = "HFQ";

    public record Bar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                      BigDecimal close, long volume, BigDecimal amount, String adjust) implements KLineBar {
        public Bar {
            if (amount == null) amount = BigDecimal.ZERO;
            if (adjust == null) adjust = ADJUST_NONE;
        }

        /** 未标注口径的构造（兼容存量调用方，默认 NONE）。 */
        public Bar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                   BigDecimal close, long volume, BigDecimal amount) {
            this(date, open, high, low, close, volume, amount, ADJUST_NONE);
        }
    }

    public enum Period {
        DAILY(TABLE_DAILY),
        WEEKLY("kline_weekly"),
        MONTHLY("kline_monthly");
        final String table;
        Period(String t) { table = t; }
    }

    private final Database db;
    private final AdjustmentFactorStore factorStore;
    /** DuckDB 分析层只读适配器（未启用/缺失为 null；读失败自动回退 SQLite）。 */
    private final DuckDbAnalyticsReader analytics;
    /** 独立只读连接池（2026-12-24）：主池被后台写入事务占用时，普通读仍可用。 */
    private volatile BatchReadPool readPool;

    /**
     * 串行化写入：SQLite 单写者（freeway DbWriteGate），并发 batch 写互相阻塞排队，
     * 等待期间各自占用连接池连接 → 并发采集时连接池耗尽。此处先在用户态排队，
     * 拿到锁后才取连接执行，等待线程不占连接。
     */
    private final java.util.concurrent.locks.ReentrantLock writeLock =
        DbWriteGate.LOCK;   // 全库共享单写闸门（审计 F-22）

    @Inject
    public KLineStore(Database db, AdjustmentFactorStore factorStore) {
        this.db = db;
        this.factorStore = factorStore;
        this.analytics = DuckDbAnalyticsReader.fromEnvironment(db);
        ensureTables();
    }

    /** 普通读走 BatchReadPool 的同文件独立池，避免被采集写事务的跨线程守卫拒绝。 */
    public KLineStore(Database db, AdjustmentFactorStore factorStore, BatchReadPool readPool) {
        this(db, factorStore);
        this.readPool = readPool;
    }

    /** 当前线程在事务内时必须在主池读（要见自己的未提交写）；否则使用独立只读池。 */
    private KLineStore readView() {
        return readPool != null && !db.inTransaction() ? readPool.klineStore() : this;
    }

    private boolean useReadPool() {
        return readPool != null && !db.inTransaction();
    }

    private void ensureTables() {
        for (var p : Period.values()) {
            db.execute(DDL.replace(TABLE_DAILY, p.table));
            // V3 在 SQLite 上：表结构（含 adjust 口径列与定长类型）由 DDL 一次性建成，
            // 无 H2 时代的 information_schema 列迁移。只需维护查询索引 + 清理冗余索引。
            // 注意：不再建 (code)/(trade_date) 单列索引 — 所有查询路径都带 market 过滤，
            // 主键 (market, code, trade_date) 前缀即覆盖，单列索引纯属写放大（7.7M 行 × ~40B ≈ 数百 MB）。
            db.execute("CREATE INDEX IF NOT EXISTS idx_" + p.table + "_market_date"
                + " ON " + p.table + "(market, trade_date)");
            db.execute("DROP INDEX IF EXISTS idx_" + p.table + "_code");
            db.execute("DROP INDEX IF EXISTS idx_" + p.table + "_date");
        }
        // 覆盖账本（V3）：K 线账本 + 因子账本（领域拆分）
        db.execute(COVERAGE_DDL);
        db.execute(FACTOR_COVERAGE_DDL);
        migrateCoverageSchema();
        LOG.info("KLineStore: tables initialized (sqlite)");
    }

    private boolean hasColumn(String table, String column) {
        // 用 PRAGMA 探测，不要用 `SELECT col … LIMIT 0` 吃异常——列不存在时 SQLite 报错，
        // freeway QueryImpl 会打 WARN + 整段堆栈，每次启动刷屏（已迁移库上恒触发）。
        for (Row r : db.query("PRAGMA table_info(" + table + ")").list(Row.class)) {
            if (column.equals(r.asString("name"))) return true;
        }
        return false;
    }

    /**
     * 旧库 data_coverage 可能带 adjust 维度（恒为 NONE）和/或 factor_* 因子账本列。
     * 迁移：因子账本行转入 factor_coverage（优先 DAILY），data_coverage 重建为
     * 仅含 K 线覆盖列的新结构。新库/已迁移库无操作。
     * K 线明细表本身仍保留 adjust 列作为存量 QFQ/HFQ 双轨安全标记（hasAdjust 依赖）。
     */
    private void migrateCoverageSchema() {
        boolean hasAdjust = hasColumn(TABLE_COVERAGE, "adjust");
        boolean hasFactor = hasColumn(TABLE_COVERAGE, "factor_first_date");
        if (!hasAdjust && !hasFactor) return;
        writeLock.lock();
        try {
            if (hasFactor) {
                for (String periodCond : new String[]{"period = 'DAILY'", "period <> 'DAILY'"}) {
                    db.execute("INSERT OR IGNORE INTO " + TABLE_FACTOR_COVERAGE
                        + " (market, code, first_date, last_date, factor_version, updated_at)"
                        + " SELECT market, code, factor_first_date, factor_last_date,"
                        + " COALESCE(factor_version, 0), updated_at FROM " + TABLE_COVERAGE
                        + " WHERE " + periodCond
                        + " AND (factor_first_date IS NOT NULL OR factor_last_date IS NOT NULL"
                        + "      OR COALESCE(factor_version, 0) > 0)");
                }
            }
            db.execute("DROP TABLE IF EXISTS data_coverage_v5");
            db.execute(COVERAGE_DDL.replace(TABLE_COVERAGE, "data_coverage_v5"));
            db.execute("INSERT OR REPLACE INTO data_coverage_v5"
                + " (market, code, period, first_date, last_date, bars, updated_at)"
                + " SELECT market, code, period, first_date, last_date, bars, updated_at"
                + " FROM " + TABLE_COVERAGE);
            db.execute("DROP TABLE " + TABLE_COVERAGE);
            db.execute("ALTER TABLE data_coverage_v5 RENAME TO " + TABLE_COVERAGE);
            LOG.info("data_coverage 已迁移：拆分 factor_coverage + 移除旧账本维度");
        } catch (Exception e) {
            LOG.warn("data_coverage 结构迁移失败: {}", e.getMessage());
        } finally {
            writeLock.unlock();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Read
    // ═══════════════════════════════════════════════════════════════

    public List<KLineBar> query(String code, LocalDate from, LocalDate to) {
        if (useReadPool()) return readView().query(code, from, to);
        return query(code, Market.CN, Period.DAILY, from, to);
    }

    public List<KLineBar> query(String code, Market market, LocalDate from, LocalDate to) {
        if (useReadPool()) return readView().query(code, market, from, to);
        return query(code, market, Period.DAILY, from, to);
    }

    /** 日线口径参数查询（V2，默认 DAILY）。 */
    public List<KLineBar> query(String code, Market market, LocalDate from, LocalDate to,
                                String adjust) {
        if (useReadPool()) return readView().query(code, market, from, to, adjust);
        return query(code, market, Period.DAILY, from, to, adjust);
    }

    /** 默认 CN 市场 + DAILY 的口径参数查询（V2，图表/工具路径）。 */
    public List<KLineBar> query(String code, LocalDate from, LocalDate to, String adjust) {
        if (useReadPool()) return readView().query(code, from, to, adjust);
        return query(code, Market.CN, Period.DAILY, from, to, adjust);
    }

    public List<KLineBar> query(String code, Market market, Period period,
                                LocalDate from, LocalDate to) {
        if (useReadPool()) return readView().query(code, market, period, from, to);
        return query(code, market, period, from, to, null);
    }

    /**
     * 口径参数查询（V2，见 {@code docs/data-layer-v2.md} §4）。
     *
     * <p>双轨兼容：
     * <ul>
     *   <li>{@code adjust=null|NONE} — 直读存储原口径（现状行为）</li>
     *   <li>{@code adjust=QFQ|HFQ} 且该股存储为 NONE — 读 raw bars + {@code adjustment_factors}
     *       事件流，本地计算前复权/后复权（口径自控，不再依赖源的前复权行为）</li>
     *   <li>{@code adjust=QFQ|HFQ} 且该股存储已是同口径（存量腾讯 qfq）— 直读（双轨过渡期）</li>
     * </ul>
     */
    public List<KLineBar> query(String code, Market market, Period period,
                                LocalDate from, LocalDate to, String adjust) {
        if (useReadPool()) return readView().query(code, market, period, from, to, adjust);
        return query(code, market, period, from, to, adjust, null);
    }

    /**
     * 口径参数 + PIT 锚定查询：QFQ 且 adjustAsOf 非空时按
     * raw(t) × factor(t) ÷ factor(adjustAsOf) 计算（t≤adjustAsOf；未来事件不污染历史）；
     * adjustAsOf=null 保持旧行为（锚最新）。
     */
    public List<KLineBar> query(String code, Market market, Period period,
                                LocalDate from, LocalDate to, String adjust,
                                LocalDate adjustAsOf) {
        if (useReadPool()) return readView().query(code, market, period, from, to, adjust, adjustAsOf);
        List<KLineBar> bars = queryRaw(code, market, period, from, to);
        if (bars.isEmpty() || adjust == null || ADJUST_NONE.equals(adjust)) return bars;
        String stored = bars.get(0).adjust();
        if (ADJUST_QFQ.equals(stored) || ADJUST_HFQ.equals(stored)) {
            if (adjustAsOf != null) {
                throw new AdjustmentMismatchException("存量 " + stored + " bars 无法按 asOf="
                    + adjustAsOf + " PIT 重锚（缺 raw/factor 口径，" + market + ":" + code + "）");
            }
            if (stored.equals(adjust)) return bars; // 存量已是所请求口径 — 直读
            // 存量 QFQ 不能冒充 HFQ（反之亦然）：口径转换必须有因子表参与，不能静默返回另一种口径。
            throw new AdjustmentMismatchException("K线存量口径 " + stored + " 与请求口径 " + adjust
                + " 不一致（" + market + ":" + code + "）");
        }
        // 存储为 raw — 用因子表本地计算（复权价 = raw × factor）
        List<AdjustmentFactorStore.Factor> factors;
        try {
            factors = factorStore.factors(code, market);
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.query");
            if (DbContention.matches(e)) DbContention.record();
            LOG.warn("KLineStore adjusted query failed for {}:{}: {}", market, code, e.getMessage());
            throw new IllegalStateException("复权因子查询失败（" + market + ":" + code + "）", e);
        }
        try {
            return AdjustmentFactorStore.applyFactors(bars, factors, adjust, adjustAsOf);
        } catch (IllegalStateException e) {
            throw new FactorCoverageException("复权序列不可用（" + market + ":" + code + "）: "
                + e.getMessage(), e);
        }
    }

    private List<KLineBar> queryRaw(String code, Market market, Period period,
                                    LocalDate from, LocalDate to) {
        if (analytics != null) {
            try {
                var bars = analytics.queryRaw(code, market, period, from, to);
                if (bars != null) return bars;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.queryRaw");
                LOG.warn("KLineStore analytics read failed ({}:{} {}), fallback sqlite: {}",
                    market, code, period, e.getMessage());
            }
        }
        var sql = "SELECT trade_date, open, high, low, close, volume, amount, adjust FROM " + period.table
                + " WHERE market = :market AND code = :code"
                + " AND trade_date BETWEEN :from AND :to ORDER BY trade_date";
        try {
            var rows = db.query(sql, market.name(), code, from, to).list(Row.class);
            var result = new ArrayList<KLineBar>(rows.size());
            var seenAdjust = new LinkedHashSet<String>();
            for (var r : rows) {
                var adj = r.asString("adjust");
                var bar = new Bar(
                    r.asLocalDate("trade_date"),
                    r.asBigDecimal("open"),
                    r.asBigDecimal("high"),
                    r.asBigDecimal("low"),
                    r.asBigDecimal("close"),
                    r.asLong("volume"),
                    r.asBigDecimal("amount"),
                    adj);
                if (!isValidBar(bar)) {
                    LOG.debug("KLineStore ignored invalid bar for {}:{}/{} on {}",
                        market, code, period, bar.date());
                    continue;
                }
                seenAdjust.add(adj != null ? adj : ADJUST_NONE);
                result.add(bar);
            }
            if (seenAdjust.size() > 1) {
                LOG.warn("KLineStore mixed adjust {} for {}:{}/{} — 混口径数据，消费方需警惕",
                    seenAdjust, market, code, period);
                return List.of();
            }
            return result;
        } catch (Exception e) {
            // 审计 2026-11-18-R2 A10：查询失败不再静默降级成"无数据"——调用方无法
            // 区分"该股没有 K 线"与"SQLite 损坏/锁超时/磁盘满"，会把 DB 故障当成缺数据
            // 而触发重新采集或降级结论。计数暴露给健康检查，异常向上抛。
            QUERY_FAILURES.incrementAndGet();
            LOG.error("KLineStore query failed for {}: {}", code, e.getMessage());
            // 2026-11-23 P0：事务竞争单独记账 + 专用异常类型，批处理才能把
            // "被拒而跳过"（结果残缺）与"该股没数据"（正常过滤）分开
            if (DbContention.matches(e)) {
                DbContention.record();
                throw new DbContention.DbRejectedException(code, e);
            }
            throw new IllegalStateException("K线查询失败（后端错误，非空数据）: " + code, e);
        }
    }

    public Optional<LocalDate> latestDate(StockIdentity stock) {
        return latestDate(stock.code(), stock.market(), Period.DAILY);
    }

    public Optional<LocalDate> latestDate(String code, Market market, Period period) {
        if (useReadPool()) return readView().latestDate(code, market, period);
        if (analytics != null) {
            try {
                var d = analytics.latestDate(code, market, period);
                if (d != null) return d;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.latestDate");
                LOG.warn("KLineStore analytics latestDate failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var sql = "SELECT MAX(trade_date) AS d FROM " + period.table
                + " WHERE market = :market AND code = :code";
        try {
            var row = db.query(sql, market.name(), code).one(Row.class);
            if (row.isEmpty()) return Optional.empty();
            var d = row.get().asLocalDate("d");
            return d != null ? Optional.of(d) : Optional.empty();
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.latestDate");
            return Optional.empty();
        }
    }

    /** 该 (code, market, period) 是否已存在指定复权口径的行 — 用于回退决策（避免混口径）。 */
    public boolean hasAdjust(String code, Market market, Period period, String adjust) {
        if (useReadPool()) return readView().hasAdjust(code, market, period, adjust);
        var sql = "SELECT 1 FROM " + period.table
                + " WHERE market = :market AND code = :code AND adjust = :adjust LIMIT 1";
        try {
            return db.query(sql, market.name(), code, adjust).one(Row.class).isPresent();
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.hasAdjust");
            return false;
        }
    }

    /**
     * 一次性取回该市场所有代码的最新交易日（仅统计 {@code from} 之后的日期）。
     * 用于批量陈旧判断，避免全市场 N+1 次 {@link #latestDate} 小查询。
     */
    public Map<String, LocalDate> latestDatesByCode(Market market, Period period, LocalDate from) {
        if (useReadPool()) return readView().latestDatesByCode(market, period, from);
        if (analytics != null) {
            try {
                var m = analytics.latestDatesByCode(market, period, from);
                if (m != null) return m;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.latestDatesByCode");
                LOG.warn("KLineStore analytics latestDatesByCode failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var sql = "SELECT code, MAX(trade_date) AS d FROM " + period.table
                + " WHERE market = :market AND trade_date >= :from GROUP BY code";
        var result = new LinkedHashMap<String, LocalDate>();
        try {
            for (var r : db.query(sql, market.name(), from).list(Row.class)) {
                var d = r.asLocalDate("d");
                if (d != null) result.put(r.asString("code"), d);
            }
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.latestDatesByCode");
            LOG.warn("KLineStore latestDatesByCode failed for {}: {}", market, e.getMessage());
        }
        return result;
    }

    /**
     * 逐股因子覆盖：回测起点时仍存续的股票中，有多少只在前置窗口已有因子。
     * 用于把“某些股票因缺因子被跳过”显式带进回测结果，而不是静默偏差。
     */
    public com.jujin.harness.market.service.FactorCoverage factorCoverage(
            LocalDate start, int lookbackDays) {
        if (useReadPool()) return readView().factorCoverage(start, lookbackDays);
        if (start == null) return com.jujin.harness.market.service.FactorCoverage.UNKNOWN;
        if (analytics != null) {
            try {
                var fc = analytics.factorCoverage(start, lookbackDays);
                if (fc != null) return fc;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.factorCoverage");
                LOG.warn("KLineStore analytics factorCoverage failed, fallback sqlite: {}", e.getMessage());
            }
        }
        LocalDate required = start.minusDays(Math.max(1, lookbackDays));
        // 两个独立聚合再在内存合并：kline JOIN factor 的逐日嵌套循环在 2GB 库上
        // 实测 34s；分开各扫索引区间各 ~0.5s。窗口内同时看首因子与逐日缺口。
        String klineSql = "SELECT code, MIN(trade_date) AS first_k,"
            + " MAX(trade_date) AS last_k, COUNT(*) AS k_days"
            + " FROM kline_daily WHERE market = 'CN'"
            + " AND trade_date BETWEEN :required AND :start GROUP BY code";
        String factorPriorSql = "SELECT code, MIN(trade_date) AS first_f"
            + " FROM " + AdjustmentFactorStore.TABLE
            + " WHERE market = 'CN' AND factor > 0 AND trade_date <= :required GROUP BY code";
        String factorWindowSql = "SELECT code, MIN(trade_date) AS first_f_win,"
            + " COUNT(*) AS f_days"
            + " FROM " + AdjustmentFactorStore.TABLE
            + " WHERE market = 'CN' AND factor > 0 AND trade_date BETWEEN :required AND :start"
            + " GROUP BY code";
        try {
            var factorFirst = new HashMap<String, LocalDate>();
            for (Row r : db.query(factorPriorSql, required).list(Row.class)) {
                factorFirst.put(r.asString("code"), r.asLocalDate("first_f"));
            }
            var factorWindowFirst = new HashMap<String, LocalDate>();
            var factorDays = new HashMap<String, Long>();
            for (Row r : db.query(factorWindowSql, required, start).list(Row.class)) {
                factorWindowFirst.put(r.asString("code"), r.asLocalDate("first_f_win"));
                factorDays.put(r.asString("code"), r.asLong("f_days"));
            }
            int expected = 0, covered = 0;
            var missing = new ArrayList<String>();
            for (Row r : db.query(klineSql, required, start).list(Row.class)) {
                LocalDate firstK = r.asLocalDate("first_k");
                LocalDate lastK = r.asLocalDate("last_k");
                // 起点前 7 天内有 K 线才算“起点仍存续”（容忍停牌/周末）。
                if (firstK == null || lastK == null || firstK.isAfter(start)
                    || lastK.isBefore(start.minusDays(7))) continue;
                expected++;
                String code = r.asString("code");
                LocalDate firstF = factorFirst.get(code);
                long kDays = r.asLong("k_days");
                long fDays = factorDays.getOrDefault(code, 0L);
                // 窗口起点之后上市的股票没有上市前行情，也没有上市前因子；
                // 其因子覆盖应从首个交易日算起，否则会被永久误报为缺失。
                LocalDate effectiveRequired = firstK.isAfter(required) ? firstK : required;
                if (firstF == null) firstF = factorWindowFirst.get(code);
                // 首因子必须不晚于有效起点；窗口内逐日因子数必须覆盖 K 线日数。
                // 不再留 5 日容差：停牌/源对齐造成的缺口也应显式报 PARTIAL。
                boolean coveredRow = firstF != null && !firstF.isAfter(effectiveRequired)
                    && fDays >= kDays;
                if (coveredRow) {
                    covered++;
                } else if (missing.size() < 20) {
                    missing.add(code);
                }
            }
            return com.jujin.harness.market.service.FactorCoverage.of(expected, covered, missing);
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.factorCoverage");
            LOG.warn("KLineStore factorCoverage failed: {}", e.getMessage());
            return com.jujin.harness.market.service.FactorCoverage.UNKNOWN;
        }
    }

    /** 复权因子全市场覆盖起点；无因子返回 empty，查询失败抛错（回测启动校验用）。 */
    public Optional<LocalDate> factorCoverageStart() {
        if (useReadPool()) return readView().factorCoverageStart();
        if (analytics != null) {
            try {
                var d = analytics.factorCoverageStart();
                if (d != null) return d;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.factorCoverageStart");
                LOG.warn("KLineStore analytics factorCoverageStart failed, fallback sqlite: {}", e.getMessage());
            }
        }
        try {
            var row = db.query("SELECT MIN(trade_date) AS d FROM "
                + AdjustmentFactorStore.TABLE + " WHERE factor > 0").one(Row.class);
            return row.flatMap(r -> Optional.ofNullable(r.asLocalDate("d")));
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.factorCoverageStart");
            throw new IllegalStateException("复权因子覆盖查询失败", e);
        }
    }

    /** 覆盖边界（可为空行）；DB 故障必须抛出，不能伪装成"无存量"——回填守卫依赖它。 */
    public record CoverageBounds(Optional<LocalDate> earliest, Optional<LocalDate> latest) {}

    /**
     * 严格读取最早/最晚交易日：查询失败向上抛，不回退 empty。
     * 回填是 replace 语义，读失败时把 empty 当"无数据"会直接删掉全史。
     */
    public CoverageBounds coverageBounds(String code, Market market, Period period) {
        if (useReadPool()) return readView().coverageBounds(code, market, period);
        if (analytics != null) {
            try {
                var b = analytics.coverageBounds(code, market, period);
                if (b != null) return b;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.coverageBounds");
                LOG.warn("KLineStore analytics coverageBounds failed, fallback sqlite: {}", e.getMessage());
            }
        }
        String sql = "SELECT MIN(trade_date) AS d0, MAX(trade_date) AS d1 FROM " + period.table
            + " WHERE market = :market AND code = :code";
        try {
            var row = db.query(sql, market.name(), code).one(Row.class);
            if (row.isEmpty()) {
                return new CoverageBounds(Optional.empty(), Optional.empty());
            }
            return new CoverageBounds(
                Optional.ofNullable(row.get().asLocalDate("d0")),
                Optional.ofNullable(row.get().asLocalDate("d1")));
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.coverageBounds");
            throw new IllegalStateException("K线覆盖查询失败（" + market + ":" + code + "）", e);
        }
    }

    public Optional<LocalDate> earliestDate(String code, Market market, Period period) {
        if (useReadPool()) return readView().earliestDate(code, market, period);
        if (analytics != null) {
            try {
                var d = analytics.earliestDate(code, market, period);
                if (d != null) return d;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.earliestDate");
                LOG.warn("KLineStore analytics earliestDate failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var sql = "SELECT MIN(trade_date) AS d FROM " + period.table
                + " WHERE market = :market AND code = :code";
        try {
            var row = db.query(sql, market.name(), code).one(Row.class);
            if (row.isEmpty()) return Optional.empty();
            var d = row.get().asLocalDate("d");
            return d != null ? Optional.of(d) : Optional.empty();
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.earliestDate");
            return Optional.empty();
        }
    }

    public int recordCount(String code, Market market, Period period) {
        if (useReadPool()) return readView().recordCount(code, market, period);
        if (analytics != null) {
            try {
                var c = analytics.countKLine(code, market, period);
                if (c != null) return c;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.recordCount");
                LOG.warn("KLineStore analytics recordCount failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var sql = "SELECT COUNT(*) AS cnt FROM " + period.table
                + " WHERE market = :market AND code = :code";
        try {
            var row = db.query(sql, market.name(), code).one(Row.class);
            if (row.isEmpty()) return 0;
            var cnt = row.get().asInt("cnt");
            return cnt != null ? cnt : 0;
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.recordCount");
            return 0;
        }
    }

    /**
     * V3 覆盖账本：该市场全部代码的最新事实层交易日（NONE 口径）。
     * 返回 null 表示账本尚未初始化（无行/异常）— 调用方应回退全表 GROUP BY。
     * 账本随每次写入增量维护，读取快于 900 万行明细聚合。
     */
    public Map<String, LocalDate> coverageLastDates(Market market, Period period) {
        if (useReadPool()) return readView().coverageLastDates(market, period);
        var out = new LinkedHashMap<String, LocalDate>();
        try {
            for (var r : db.query("SELECT code, last_date FROM " + TABLE_COVERAGE
                + " WHERE market = :m AND period = :p",
                market.name(), period.name()).list(Row.class)) {
                var d = r.asLocalDate("last_date");
                if (d != null) out.put(r.asString("code"), d);
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.coverageLastDates");
            LOG.warn("KLineStore coverageLastDates failed: {}", e.getMessage());
            return null;
        }
    }

    /** 全市场最新交易日 — 走 (market, trade_date) 复合索引，毫秒级。 */
    /** 账本中最后日期早于指定交易日的代码数（启动补采的判据 — max(trade_date)
     *  会被少数新码满足, 掩盖大盘子滞后, 不可作判据）。 */
    public int staleCoverageCount(Market market, Period period, LocalDate lastTd) {
        if (useReadPool()) return readView().staleCoverageCount(market, period, lastTd);
        try {
            var row = db.query("SELECT COUNT(*) c FROM " + TABLE_COVERAGE
                + " WHERE market = :m AND period = :p"
                + " AND (last_date IS NULL OR last_date < :d)",
                market.name(), period.name(), lastTd).one(Row.class);
            return row.map(r -> r.asInt("c")).orElse(0);
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.staleCoverageCount");
            LOG.warn("KLineStore staleCoverageCount failed: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * 本地最新两根收盘（全市场一条 SQL）——{@code screen_stocks} 的本地兜底用。
     *
     * <p>只取**最近两个交易日**的收盘价，不逐股扫全历史：先查最近的交易日，
     * 再按日期 IN (...) 走 (market, code, trade_date) 主键索引，5500 只毫秒级。
     *
     * @return code → [最新收盘, 前收]（某只只有一根时第二项为 null）
     */
    public Map<String, java.math.BigDecimal[]> latestTwoCloses(Market market, Period period) {
        if (useReadPool()) return readView().latestTwoCloses(market, period);
        if (analytics != null) {
            try {
                var m = analytics.latestTwoCloses(market, period);
                if (m != null) return m;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.latestTwoCloses");
                LOG.warn("KLineStore analytics latestTwoCloses failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var out = new java.util.LinkedHashMap<String, java.math.BigDecimal[]>();
        try {
            var days = new java.util.ArrayList<LocalDate>();
            for (var r : db.query("SELECT DISTINCT trade_date AS d FROM " + period.table
                    + " WHERE market = :m AND adjust = 'NONE'"
                    + " ORDER BY trade_date DESC LIMIT 2")
                .bind("m", market.name()).list(Row.class)) {
                var d = r.asLocalDate("d");
                if (d != null) days.add(d);
            }
            if (days.isEmpty()) return out;
            var latest = days.get(0);
            var prev = days.size() > 1 ? days.get(1) : null;
            for (var r : db.query("SELECT code, trade_date, close FROM " + period.table
                    + " WHERE market = :m AND adjust = 'NONE' AND trade_date IN (:d1, :d2)")
                .bind("m", market.name()).bind("d1", latest)
                .bind("d2", prev != null ? prev : latest)
                .list(Row.class)) {
                String code = r.asString("code");
                var date = r.asLocalDate("trade_date");
                var close = r.asBigDecimal("close");
                if (code == null || date == null || close == null) continue;
                var slot = out.computeIfAbsent(code, k -> new java.math.BigDecimal[2]);
                if (date.equals(latest)) slot[0] = close; else slot[1] = close;
            }
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.latestTwoCloses");
            LOG.warn("KLineStore latestTwoCloses failed: {}", e.getMessage());
        }
        return out;
    }

    /** 单码单日收盘（本地兜底筛选用）。 */
    public record CodeClose(String code, LocalDate date, java.math.BigDecimal close) {}

    /** 单码单日收盘 + 成交量（本地选股：连涨/新高/涨幅/量比）。 */
    public record CodeBar(String code, LocalDate date, java.math.BigDecimal close, long volume) {}

    /**
     * 最近 {@code tradingDays} 个交易日的全市场收盘 + 成交量（两条 SQL，语义同
     * {@link #recentDailyCloses}，只是多带 volume）——本地选股信号计算用。
     *
     * <p>5500 只 × 60 天 ≈ 33 万行，毫秒到秒级；250 天窗口约 140 万行，仍不触网。
     * volume 与库内一致（手）。
     */
    public List<CodeBar> recentDailyBars(Market market, Period period, int tradingDays) {
        if (useReadPool()) return readView().recentDailyBars(market, period, tradingDays);
        if (analytics != null) {
            try {
                var rows = analytics.recentDailyBars(market, period, tradingDays);
                if (rows != null) return rows;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.recentDailyBars");
                LOG.warn("KLineStore analytics recentDailyBars failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var out = new java.util.ArrayList<CodeBar>();
        try {
            var days = new java.util.ArrayList<LocalDate>();
            for (var r : db.query("SELECT DISTINCT trade_date AS d FROM " + period.table
                    + " WHERE market = :m AND adjust = 'NONE'"
                    + " ORDER BY trade_date DESC LIMIT :n")
                .bind("m", market.name()).bind("n", Math.max(1, tradingDays))
                .list(Row.class)) {
                var d = r.asLocalDate("d");
                if (d != null) days.add(d);
            }
            if (days.isEmpty()) return out;
            var from = days.get(days.size() - 1);
            var to = days.get(0);
            for (var r : db.query("SELECT code, trade_date, close, volume FROM " + period.table
                    + " WHERE market = :m AND adjust = 'NONE'"
                    + " AND trade_date >= :from AND trade_date <= :to"
                    + " ORDER BY code, trade_date")
                .bind("m", market.name()).bind("from", from).bind("to", to)
                .list(Row.class)) {
                String code = r.asString("code");
                var date = r.asLocalDate("trade_date");
                var close = r.asBigDecimal("close");
                Long volume = r.asLong("volume");
                if (code != null && date != null && close != null)
                    out.add(new CodeBar(code, date, close, volume != null ? volume : 0L));
            }
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.recentDailyBars");
            LOG.warn("KLineStore recentDailyBars failed: {}", e.getMessage());
        }
        return out;
    }

    /**
     * 最近 {@code tradingDays} 个交易日的全市场收盘（一条 SQL，走主键索引）——
     * 本地金叉筛选用。5500 只 × 30 天 ≈ 16 万行，毫秒级。
     */
    public List<CodeClose> recentDailyCloses(Market market, Period period, int tradingDays) {
        if (useReadPool()) return readView().recentDailyCloses(market, period, tradingDays);
        if (analytics != null) {
            try {
                var rows = analytics.recentDailyCloses(market, period, tradingDays);
                if (rows != null) return rows;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.recentDailyCloses");
                LOG.warn("KLineStore analytics recentDailyCloses failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var out = new java.util.ArrayList<CodeClose>();
        try {
            var days = new java.util.ArrayList<LocalDate>();
            for (var r : db.query("SELECT DISTINCT trade_date AS d FROM " + period.table
                    + " WHERE market = :m AND adjust = 'NONE'"
                    + " ORDER BY trade_date DESC LIMIT :n")
                .bind("m", market.name()).bind("n", Math.max(1, tradingDays))
                .list(Row.class)) {
                var d = r.asLocalDate("d");
                if (d != null) days.add(d);
            }
            if (days.isEmpty()) return out;
            var from = days.get(days.size() - 1);
            var to = days.get(0);
            for (var r : db.query("SELECT code, trade_date, close FROM " + period.table
                    + " WHERE market = :m AND adjust = 'NONE'"
                    + " AND trade_date >= :from AND trade_date <= :to"
                    + " ORDER BY code, trade_date")
                .bind("m", market.name()).bind("from", from).bind("to", to)
                .list(Row.class)) {
                String code = r.asString("code");
                var date = r.asLocalDate("trade_date");
                var close = r.asBigDecimal("close");
                if (code != null && date != null && close != null) out.add(new CodeClose(code, date, close));
            }
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.recentDailyCloses");
            LOG.warn("KLineStore recentDailyCloses failed: {}", e.getMessage());
        }
        return out;
    }

    /** 最近一个交易日（本地库）；空库 → empty。 */
    public java.util.Optional<LocalDate> latestTradeDate(Market market, Period period) {
        if (useReadPool()) return readView().latestTradeDate(market, period);
        if (analytics != null) {
            try {
                var d = analytics.maxTradeDate(market, period);
                if (d != null) return d;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.latestTradeDate");
                LOG.warn("KLineStore analytics latestTradeDate failed, fallback sqlite: {}", e.getMessage());
            }
        }
        try {
            return db.query("SELECT MAX(trade_date) AS d FROM " + period.table
                    + " WHERE market = :m AND adjust = 'NONE'")
                .bind("m", market.name()).one(Row.class)
                .map(r -> r.asLocalDate("d"));
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.latestTradeDate");
            return java.util.Optional.empty();
        }
    }

    /** V3 覆盖账本行（单码状态视图）。 */
    public record CoverageRow(String code, LocalDate firstDate, LocalDate lastDate, int bars,
                              LocalDate factorFirstDate, LocalDate factorLastDate, long factorVersion) {}

    /**
     * V3 覆盖账本全量重建（一次性校正）— 账本行完全由事实层明细重算。
     *
     * <p>用于消除"绕过 KLineStore 直写 SQL"造成的历史滞后（Python 补数脚本曾
     * 只 INSERT kline_daily 不刷账本 → 3778 只账本停在旧日期，采集每轮把这些
     * 已 fresh 的股票当 stale 反复重采）。脚本侧已改为同事务刷新；本方法做存量校正。
     *
     * @return 重建后的账本行数
     */
    public int rebuildCoverage(Market market, Period period) {
        writeLock.lock();
        try {
            db.execute("DELETE FROM " + TABLE_COVERAGE
                + " WHERE market = :m AND period = :p",
                market.name(), period.name());
            db.execute("INSERT OR REPLACE INTO " + TABLE_COVERAGE
                + " (market, code, period, first_date, last_date, bars)"
                + " SELECT market, code, :p, MIN(trade_date), MAX(trade_date), COUNT(*)"
                + " FROM " + period.table
                + " WHERE market = :m AND adjust = 'NONE' GROUP BY market, code",
                period.name(), market.name());
            // 因子账本独立于 K 线周期，仅在 DAILY 重建时从 factor_daily 重算
            if (period == Period.DAILY) rebuildFactorCoverageLocked(market);

            var rows = db.query("SELECT COUNT(*) c FROM " + TABLE_COVERAGE
                + " WHERE market = :m AND period = :p",
                market.name(), period.name()).list(Row.class);
            int n = rows.isEmpty() || rows.get(0).asInt("c") == null ? 0 : rows.get(0).asInt("c");
            LOG.info("Coverage rebuilt: {} rows for {}/{}", n, market, period);
            return n;
        } catch (Exception e) {
            LOG.warn("Coverage rebuild failed for {}/{}: {}", market, period, e.getMessage());
            return 0;
        } finally {
            writeLock.unlock();
        }
    }

    /** 因子覆盖账本全量重建（保留并递增既有 factor_version）。 */
    private void rebuildFactorCoverageLocked(Market market) {
        var priorVersions = new java.util.HashMap<String, Long>();
        for (var r : db.query("SELECT code, factor_version FROM " + TABLE_FACTOR_COVERAGE
                + " WHERE market = :m", market.name()).list(Row.class)) {
            priorVersions.put(r.asString("code"),
                r.asLong("factor_version") != null ? r.asLong("factor_version") : 0L);
        }
        db.execute("DELETE FROM " + TABLE_FACTOR_COVERAGE + " WHERE market = :m", market.name());
        for (var r : db.query("SELECT code, MIN(trade_date) AS a, MAX(trade_date) AS b"
                + " FROM " + AdjustmentFactorStore.TABLE
                + " WHERE market = :m AND factor > 0 GROUP BY code", market.name()).list(Row.class)) {
            String code = r.asString("code");
            long nextVersion = priorVersions.getOrDefault(code, 0L) + 1;
            db.execute("INSERT INTO " + TABLE_FACTOR_COVERAGE
                    + " (market, code, first_date, last_date, factor_version, updated_at)"
                    + " VALUES (:m, :c, :a, :b, :v, CURRENT_TIMESTAMP)",
                market.name(), code, r.asLocalDate("a"), r.asLocalDate("b"), nextVersion);
        }
    }

    /** V3 覆盖账本：某口径全量行（默认 NONE 事实层）。 */
    public List<CoverageRow> coverageRows(Market market, Period period, String adjust) {
        if (useReadPool()) return readView().coverageRows(market, period, adjust);
        var out = new ArrayList<CoverageRow>();
        // 账本只记录事实层（NONE）；非 NONE 口径无账本行，保持旧语义返回空。
        if (adjust != null && !ADJUST_NONE.equals(adjust)) return out;
        try {
            for (var r : db.query("SELECT c.code, c.first_date, c.last_date, c.bars,"
                    + " f.first_date AS factor_first_date, f.last_date AS factor_last_date,"
                    + " COALESCE(f.factor_version, 0) AS factor_version"
                    + " FROM " + TABLE_COVERAGE + " c"
                    + " LEFT JOIN " + TABLE_FACTOR_COVERAGE + " f"
                    + "   ON f.market = c.market AND f.code = c.code"
                    + " WHERE c.market = :m AND c.period = :p ORDER BY c.code",
                    market.name(), period.name()).list(Row.class)) {
                out.add(new CoverageRow(r.asString("code"), r.asLocalDate("first_date"), r.asLocalDate("last_date"),
                    r.asInt("bars") != null ? r.asInt("bars") : 0,
                    r.asLocalDate("factor_first_date"), r.asLocalDate("factor_last_date"),
                    r.asLong("factor_version") != null ? r.asLong("factor_version") : 0L));
            }
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.coverageRows");
            LOG.warn("KLineStore coverageRows failed: {}", e.getMessage());
        }
        return out;
    }

    /** V3 覆盖账本：单码一行（工具解释"为什么价格口径不一致"用；缺失返回 empty）。 */
    public java.util.Optional<CoverageRow> coverageRow(String code, Market market, Period period,
                                                       String adjust) {
        if (useReadPool()) return readView().coverageRow(code, market, period, adjust);
        if (adjust != null && !ADJUST_NONE.equals(adjust)) return java.util.Optional.empty();
        try {
            var rows = db.query("SELECT c.code, c.first_date, c.last_date, c.bars,"
                    + " f.first_date AS factor_first_date, f.last_date AS factor_last_date,"
                    + " COALESCE(f.factor_version, 0) AS factor_version"
                    + " FROM " + TABLE_COVERAGE + " c"
                    + " LEFT JOIN " + TABLE_FACTOR_COVERAGE + " f"
                    + "   ON f.market = c.market AND f.code = c.code"
                    + " WHERE c.market = :m AND c.period = :p AND c.code = :c LIMIT 1",
                    market.name(), period.name(), code)
                .list(Row.class);
            for (var r : rows) {
                return java.util.Optional.of(new CoverageRow(r.asString("code"),
                    r.asLocalDate("first_date"), r.asLocalDate("last_date"),
                    r.asInt("bars") != null ? r.asInt("bars") : 0,
                    r.asLocalDate("factor_first_date"), r.asLocalDate("factor_last_date"),
                    r.asLong("factor_version") != null ? r.asLong("factor_version") : 0L));
            }
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.coverageRow");
            LOG.warn("KLineStore coverageRow failed for {}: {}", code, e.getMessage());
        }
        return java.util.Optional.empty();
    }

    /** V3 覆盖账本：落后清单 — 最新事实层交易日早于 {@code before}（或未初始化）。 */
    public List<CoverageRow> coverageMissingBefore(Market market, Period period, LocalDate before) {
        if (useReadPool()) return readView().coverageMissingBefore(market, period, before);
        var out = new ArrayList<CoverageRow>();
        try {
            for (var r : db.query("SELECT c.code, c.first_date, c.last_date, c.bars,"
                    + " f.first_date AS factor_first_date, f.last_date AS factor_last_date,"
                    + " COALESCE(f.factor_version, 0) AS factor_version"
                    + " FROM " + TABLE_COVERAGE + " c"
                    + " LEFT JOIN " + TABLE_FACTOR_COVERAGE + " f"
                    + "   ON f.market = c.market AND f.code = c.code"
                    + " WHERE c.market = :m AND c.period = :p"
                    + " AND (c.last_date IS NULL OR c.last_date < :before)"
                    + " ORDER BY c.last_date NULLS FIRST, c.code",
                    market.name(), period.name(), before).list(Row.class)) {
                out.add(new CoverageRow(r.asString("code"), r.asLocalDate("first_date"), r.asLocalDate("last_date"),
                    r.asInt("bars") != null ? r.asInt("bars") : 0,
                    r.asLocalDate("factor_first_date"), r.asLocalDate("factor_last_date"),
                    r.asLong("factor_version") != null ? r.asLong("factor_version") : 0L));
            }
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.coverageMissingBefore");
            LOG.warn("KLineStore coverageMissingBefore failed: {}", e.getMessage());
        }
        return out;
    }

    public Optional<LocalDate> maxTradeDate(Market market, Period period) {
        if (useReadPool()) return readView().maxTradeDate(market, period);
        if (analytics != null) {
            try {
                var d = analytics.maxTradeDate(market, period);
                if (d != null) return d;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.maxTradeDate");
                LOG.warn("KLineStore analytics maxTradeDate failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var sql = "SELECT MAX(trade_date) AS d FROM " + period.table
                + " WHERE market = :market";
        try {
            var row = db.query(sql, market.name()).one(Row.class);
            if (row.isEmpty()) return Optional.empty();
            var d = row.get().asLocalDate("d");
            return d != null ? Optional.of(d) : Optional.empty();
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.maxTradeDate");
            return Optional.empty();
        }
    }

    /** 窗口期内有数据的股票数（活跃口径） — 有界范围扫描，秒级返回。 */
    public int countDistinctCodes(Market market, Period period, LocalDate from) {
        if (useReadPool()) return readView().countDistinctCodes(market, period, from);
        if (analytics != null) {
            try {
                var c = analytics.countDistinctCodes(market, period, from);
                if (c != null) return c;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.countDistinctCodes");
                LOG.warn("KLineStore analytics countDistinctCodes failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var sql = "SELECT COUNT(DISTINCT code) AS c FROM " + period.table
                + " WHERE market = :market AND trade_date >= :from";
        try {
            var row = db.query(sql, market.name(), from).one(Row.class);
            if (row.isEmpty()) return 0;
            var c = row.get().asInt("c");
            return c != null ? c : 0;
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.countDistinctCodes");
            return 0;
        }
    }

    /** 删除已落库但不满足 OHLCV 契约的历史行，供定向重采前清理使用。 */
    public int deleteInvalidBars(String code, Market market, Period period) {
        String sql = "DELETE FROM " + period.table            + " WHERE market = :market AND code = :code AND ("
            + "open IS NULL OR high IS NULL OR low IS NULL OR close IS NULL"
            + " OR volume IS NULL OR open <= 0 OR high <= 0 OR low <= 0 OR close <= 0"
            + " OR volume < 0 OR high < low OR high < open OR high < close"
            + " OR low > open OR low > close)";
        writeLock.lock();
        try {
            int n = db.query(sql).bind("market", market.name()).bind("code", code).execute().rows();
            if (n > 0) refreshCoverageLocked(code, market, period); // 账本同步（审计 2.4：此前虚高）
            return n;
        } catch (Exception e) {
            LOG.warn("KLineStore invalid-bar cleanup failed for {}:{}: {}", market, code, e.getMessage());
            return 0;
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 整股删除（V2 口径切换用）— 删除某标的某周期全部行。
     * 口径是表级属性：切换写入口径前必须先删旧口径行，避免混口径告警。
     */
    public int deleteCode(String code, Market market, Period period) {
        writeLock.lock();
        try {
            int n = db.query("DELETE FROM " + period.table
                + " WHERE market = :market AND code = :code",
                market.name(), code).execute().rows();
            if (n > 0) {
                LOG.info("KLineStore deleted {} rows for {}:{}/{}", n, market, code, period);
            }
            // V3 覆盖账本：删除后该 period 行重建（空则移除）
            refreshCoverageLocked(code, market, period);
            return n;
        } catch (Exception e) {
            LOG.warn("KLineStore delete failed for {}:{}: {}", market, code, e.getMessage());
            if (db.inTransaction()) throw new RuntimeException(e); // 事务内吞失败 = 撕裂提交；事务外维持 best-effort
            return 0;
        } finally {
            writeLock.unlock();
        }
    }

    public long count(StockIdentity stock) {
        return recordCount(stock.code(), stock.market(), Period.DAILY);
    }

    public long count(String code, Market market, Period period) {
        if (useReadPool()) return readView().count(code, market, period);
        return recordCount(code, market, period);
    }

    // ═══════════════════════════════════════════════════════════════
    // Batch read (scoring hot path)
    // ═══════════════════════════════════════════════════════════════


    public BatchResult batchQuery(Market market, LocalDate from, LocalDate to) {
        if (useReadPool()) return readView().batchQuery(market, from, to);
        return batchQuery(market, Period.DAILY, from, to);
    }

    /**
     * 批量查询并**按复权口径换算价格**（2026-11-01：批量路径与逐股路径口径对齐）。
     *
     * <p>背景：`batchQuery` 直读库内原始价（CN 日线存 NONE），而 `query(..., QFQ)` 会套因子表；
     * `BatchFactorPipeline` 走的是前者 → 同一策略在两条流水线上算出不同因子、不同排名
     * （实测同一配置 2024-01~2026-10：QFQ 路径 +49.42% vs raw 路径 +1.72%）。
     *
     * <p>做法：SQL 侧 `LEFT JOIN factor_daily` 取 `factor = qfq/raw`，Java 侧用 BigDecimal
     * 乘回（与 {@link AdjustmentFactorStore#applyFactors} 同一语义：QFQ 直接乘，HFQ 再除以
     * 窗口内最小因子）。一次查询完成，不做逐码回查。
     */
    public BatchResult batchQuery(Market market, Period period, LocalDate from, LocalDate to,
                                  String adjust) {
        if (useReadPool()) return readView().batchQuery(market, period, from, to, adjust);
        return batchQuery(market, period, from, to, adjust, null);
    }

    /** 批量查询 + PIT 锚定 QFQ（adjustAsOf 非空时 raw×f(t)÷f(asOf)，仅保留 t≤asOf）。 */
    public BatchResult batchQuery(Market market, Period period, LocalDate from, LocalDate to,
                                  String adjust, LocalDate adjustAsOf) {
        if (useReadPool()) return readView().batchQuery(market, period, from, to, adjust, adjustAsOf);
        if (analytics != null) {
            try {
                var result = analytics.batchQuery(market, period, from, to, adjust, adjustAsOf);
                if (result != null) return result;
            } catch (FactorCoverageException | AdjustmentMismatchException e) {
                throw e;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.batchQuery");
                LOG.warn("KLineStore analytics batchQuery failed, fallback sqlite: {}",
                    e.getMessage());
            }
        }
        if (adjust == null || ADJUST_NONE.equals(adjust)) {
            return batchQuery(market, period, from, to);
        }
        var sql = "SELECT k.code, k.trade_date, k.open, k.high, k.low, k.close, k.volume, k.amount,"
                + " k.adjust, f.factor AS adj_factor"
                + " FROM " + period.table + " k"
                + " LEFT JOIN " + AdjustmentFactorStore.TABLE + " f"
                + "   ON f.market = k.market AND f.code = k.code AND f.trade_date = k.trade_date"
                + " WHERE k.market = :market AND k.trade_date BETWEEN :from AND :to"
                + " ORDER BY k.trade_date, k.code";
        try {
            // 滚动面板按 gap 分段查询：本批首行缺因子时，用该段起点前最近因子续上，
            // 否则整只股票会从这一段消失（warm 面板与冷路径分叉）。
            Map<String, BigDecimal> anchors = (adjustAsOf != null && ADJUST_QFQ.equals(adjust))
                ? anchorFactors(market, adjustAsOf) : Map.of();
            return new BatchResult(db.query(sql, market.name(), from, to).list(Row.class),
                adjust, carryFactors(market, from), adjustAsOf, anchors);
        } catch (FactorCoverageException | AdjustmentMismatchException e) {
            throw e;
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.batchQuery");
            if (adjustAsOf != null && ADJUST_QFQ.equals(adjust)) {
                throw new IllegalStateException("K线批量 PIT 查询失败(" + market + ",asOf="
                    + adjustAsOf + "): " + e.getMessage(), e);
            }
            LOG.warn("KLineStore batchQuery({}) failed: {}", adjust, e.getMessage());
            return new BatchResult(List.of());
        }
    }

    /** 本批起点前 90 天内每股最近复权因子；供跨批续接，避免首行缺因子丢整只。 */
    private Map<String, BigDecimal> carryFactors(Market market, LocalDate from) {
        String sql = "SELECT code, factor FROM ("
            + " SELECT code, factor, ROW_NUMBER() OVER"
            + "   (PARTITION BY code ORDER BY trade_date DESC) AS rn"
            + " FROM " + AdjustmentFactorStore.TABLE
            + " WHERE market = :market AND trade_date >= :since AND trade_date < :from"
            + "   AND factor > 0"
            + ") WHERE rn = 1";
        try {
            var out = new HashMap<String, BigDecimal>();
            for (Row r : db.query(sql, market.name(), from.minusDays(90), from).list(Row.class)) {
                var f = r.asBigDecimal("factor");
                if (f != null && f.signum() > 0) out.put(r.asString("code"), f);
            }
            return out;
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.carryFactors");
            throw new IllegalStateException("复权因子续接查询失败(" + market + ",from=" + from
                + "): " + e.getMessage(), e);
        }
    }

    /** 每只股票不晚于 asOf 的最近复权因子（PIT QFQ 锚）；查询失败上抛不静默空 Map。 */
    public Map<String, BigDecimal> anchorFactors(Market market, LocalDate asOf) {
        if (useReadPool()) return readView().anchorFactors(market, asOf);
        if (analytics != null) {
            try {
                var anchors = analytics.anchorFactors(market, asOf);
                if (anchors != null) return anchors;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.anchorFactors");
                LOG.warn("KLineStore analytics anchorFactors failed, fallback sqlite: {}",
                    e.getMessage());
            }
        }
        String sql = "SELECT code, factor FROM ("
            + " SELECT code, factor, ROW_NUMBER() OVER"
            + "   (PARTITION BY code ORDER BY trade_date DESC) AS rn"
            + " FROM " + AdjustmentFactorStore.TABLE
            + " WHERE market = :market AND trade_date <= :asOf AND factor > 0"
            + ") WHERE rn = 1";
        try {
            var out = new HashMap<String, BigDecimal>();
            for (Row r : db.query(sql, market.name(), asOf).list(Row.class)) {
                var f = r.asBigDecimal("factor");
                if (f != null && f.signum() > 0) out.put(r.asString("code"), f);
            }
            return out;
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.anchorFactors");
            throw new IllegalStateException("复权锚因子查询失败(" + market + ",asOf=" + asOf
                + "): " + e.getMessage(), e);
        }
    }

    /** 批量查询（原始存储口径，不套复权因子）。 */
    public BatchResult batchQuery(Market market, Period period, LocalDate from, LocalDate to) {
        if (useReadPool()) return readView().batchQuery(market, period, from, to);
        var sql = "SELECT code, trade_date, open, high, low, close, volume, amount, adjust FROM " + period.table
                // 复合索引是 (market, trade_date)；先按日期读取避免全量结果再按 code 排序超时。
                // BatchResult 会按 code 分组，组内仍保持 trade_date 升序。
                + " WHERE market = :market AND trade_date BETWEEN :from AND :to ORDER BY trade_date, code";
        try {
            var rows = db.query(sql, market.name(), from, to).list(Row.class);
            return new BatchResult(rows);
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.batchQuery");
            LOG.warn("KLineStore batchQuery failed: {}", e.getMessage());
            return new BatchResult(List.of());
        }
    }

    public static class BatchResult {
        private final LinkedHashMap<String, List<KLineBar>> byCode = new LinkedHashMap<>();

        /** 由已分组 bars 直接构造（DuckDB 分析层读取路径）。 */
        public BatchResult(Map<String, List<KLineBar>> grouped) {
            if (grouped != null) {
                for (var e : grouped.entrySet()) {
                    if (e.getValue() != null && !e.getValue().isEmpty()) {
                        byCode.put(e.getKey(), e.getValue());
                    }
                }
            }
        }

        /** 复权构造：raw 价 × factor（HFQ 再除以窗口内最小因子），口径统一标为 {@code adjust}。 */
        BatchResult(List<Row> rows, String adjust) {
            this(rows, adjust, Map.of());
        }

        /** 带上一批末尾因子：gap 批次首行缺因子时继承，避免跨批整只丢失。 */
        BatchResult(List<Row> rows, String adjust, Map<String, BigDecimal> carryFactors) {
            this(rows, adjust, carryFactors, null, Map.of());
        }

        /** PIT 锚定 QFQ：raw(t)×f(t)÷f(asOf)，仅保留 t≤asOf；缺少锚因子代码整只剔除。 */
        BatchResult(List<Row> rows, String adjust, Map<String, BigDecimal> carryFactors,
                    LocalDate adjustAsOf, Map<String, BigDecimal> anchorFactors) {
            boolean hfq = ADJUST_HFQ.equals(adjust);
            boolean qfqAsOf = !hfq && adjustAsOf != null && ADJUST_QFQ.equals(adjust);
            var minFactor = new HashMap<String, BigDecimal>();
            if (hfq) {
                for (var r : rows) {
                    var f = r.asBigDecimal("adj_factor");
                    if (f == null || f.signum() <= 0) continue;
                    minFactor.merge(r.asString("code"), f, BigDecimal::min);
                }
            }
            // 存量非 NONE（QFQ/HFQ）行不能与因子再乘：这会把 QFQ 价二次复权。
            // 批量复权路径只接受 raw 行；任何非 NONE 代码整只剔除（安全优先）。
            var nonRaw = new HashSet<String>();
            for (var r : rows) {
                if (qfqAsOf && r.asLocalDate("trade_date").isAfter(adjustAsOf)) continue;
                String stored = r.asString("adjust");
                if (stored != null && !stored.isBlank() && !ADJUST_NONE.equals(stored)) {
                    nonRaw.add(r.asString("code"));
                }
            }
            // 因子缺日的批量处理：窗口内缺失用最近已知因子补齐；窗口首段就缺（无前置因子）
            // 的代码整只剔除，绝不把 raw 当复权值混进同一个序列。
            var prevFactor = new HashMap<String, BigDecimal>(carryFactors);
            var missing = new HashSet<String>();
            int filled = 0;
            for (var r : rows) {
                var tradeDate = r.asLocalDate("trade_date");
                if (qfqAsOf && tradeDate.isAfter(adjustAsOf)) continue; // 未来行不参与因子/锚统计
                var code = r.asString("code");
                if (nonRaw.contains(code)) continue;
                var factor = r.asBigDecimal("adj_factor");
                if (factor == null || factor.signum() <= 0) {
                    factor = prevFactor.get(code);
                    if (factor == null) {
                        missing.add(code);
                        continue;
                    }
                    filled++;
                } else {
                    prevFactor.put(code, factor);
                }
                if (qfqAsOf) {
                    var anchor = anchorFactors.get(code);
                    if (anchor == null || anchor.signum() <= 0) {
                        missing.add(code);
                        continue;
                    }
                    factor = factor.divide(anchor, 12, RoundingMode.HALF_UP);
                } else if (hfq) {
                    var base = minFactor.getOrDefault(code, BigDecimal.ONE);
                    if (base.signum() > 0) factor = factor.divide(base, 12, RoundingMode.HALF_UP);
                }
                var bar = new Bar(
                    tradeDate,
                    scale4(r.asBigDecimal("open"), factor),
                    scale4(r.asBigDecimal("high"), factor),
                    scale4(r.asBigDecimal("low"), factor),
                    scale4(r.asBigDecimal("close"), factor),
                    r.asLong("volume"),
                    r.asBigDecimal("amount"),
                    adjust);
                if (isValidBar(bar)) {
                    byCode.computeIfAbsent(code, k -> new ArrayList<>()).add(bar);
                }
            }
            if (qfqAsOf) {
                if (!nonRaw.isEmpty()) {
                    throw new AdjustmentMismatchException("KLineStore batch PIT QFQ 遇到存量非 NONE bars("
                        + nonRaw.size() + " 只): " + nonRaw);
                }
                if (!missing.isEmpty()) {
                    throw new FactorCoverageException("KLineStore batch PIT QFQ 因子覆盖不足/缺锚("
                        + missing.size() + " 只): " + missing);
                }
            }
            if (!nonRaw.isEmpty()) {
                LOG.warn("KLineStore batch {} 含非 NONE 存量行，剔除 {} 只（避免二次复权）",
                    adjust, nonRaw.size());
                byCode.keySet().removeAll(nonRaw);
            }
            if (!missing.isEmpty()) {
                LOG.warn("KLineStore batch {} 因子窗口首段缺失，剔除 {} 只（避免 raw/复权混口径）: {}",
                    adjust, missing.size(), missing);
                byCode.keySet().removeAll(missing);
            }
            if (filled > 0) {
                LOG.warn("KLineStore batch {} 因子缺日 {} 根，已按最近已知因子补齐", adjust, filled);
            }
        }

        private static BigDecimal scale4(BigDecimal v, BigDecimal factor) {
            if (v == null) return null;
            return v.multiply(factor).setScale(4, RoundingMode.HALF_UP);
        }

        BatchResult(List<Row> rows) {
            var adjustByCode = new HashMap<String, Set<String>>();
            for (var r : rows) {
                var code = r.asString("code");
                var adj = r.asString("adjust");
                var bar = new Bar(
                    r.asLocalDate("trade_date"),
                    r.asBigDecimal("open"),
                    r.asBigDecimal("high"),
                    r.asBigDecimal("low"),
                    r.asBigDecimal("close"),
                    r.asLong("volume"),
                    r.asBigDecimal("amount"),
                    adj);
                if (isValidBar(bar)) {
                    byCode.computeIfAbsent(code, k -> new ArrayList<>()).add(bar);
                    adjustByCode.computeIfAbsent(code, k -> new HashSet<>())
                        .add(adj != null ? adj : ADJUST_NONE);
                }
            }
            byCode.entrySet().removeIf(e -> {
                var adjusts = adjustByCode.getOrDefault(e.getKey(), Set.of());
                if (adjusts.size() > 1) {
                    LOG.warn("KLineStore mixed adjust {} for batch code {} — excluded",
                        adjusts, e.getKey());
                    return true;
                }
                return false;
            });
        }

        public List<KLineBar> forCode(String code) {
            return byCode.getOrDefault(code, List.of());
        }

        public Set<String> codes() { return byCode.keySet(); }
        public int stockCount() { return byCode.size(); }
        public int totalRows() { return byCode.values().stream().mapToInt(List::size).sum(); }
    }

    // ═══════════════════════════════════════════════════════════════
    // Write
    // ═══════════════════════════════════════════════════════════════

    public int upsert(List<? extends KLineBar> bars, String code) {
        return upsert(bars, code, Market.CN, Period.DAILY);
    }

    public int upsert(List<? extends KLineBar> bars, String code, Market market) {
        return upsert(bars, code, market, Period.DAILY);
    }

    public int upsert(List<? extends KLineBar> bars, String code, Market market, Period period) {
        return upsert(bars, code, market, period, ADJUST_NONE);
    }

    /**
     * 以指定复权口径写入。口径是表级属性：同一 (market, code) 的存量行
     * 必须整体切换（重采），禁止与旧口径混存。
     *
     * <p>批量路径走 {@code db.batch()}（一次往返），失败时回退逐行写入
     * 容忍单行失败。MERGE 幂等，回退重放安全。
     */
    public int upsert(List<? extends KLineBar> bars, String code, Market market, Period period, String adjust) {
        if (bars.isEmpty()) return 0;
        // SQLite: INSERT OR REPLACE（PK 冲突时整行覆盖，等价于 H2 的 MERGE ... KEY 幂等语义）
        var sql = "INSERT OR REPLACE INTO " + period.table
                + " (market, code, trade_date, open, high, low, close, volume, amount, adjust)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        String adj = (adjust == null || adjust.isBlank()) ? ADJUST_NONE : adjust;
        var rows = new ArrayList<Object[]>(bars.size());
        for (var b : bars) {
            if (!isValidBar(b)) {
                LOG.debug("KLineStore ignored invalid bar for {}:{}/{} on {}",
                    market, code, period, b != null ? b.date() : null);
                continue;
            }
            rows.add(new Object[]{market.name(), code, b.date(),
                b.open(), b.high(), b.low(), b.close(), b.volume(), b.amount(), adj});
        }
        writeLock.lock();
        try {
            int written;
            try {
                db.batch(sql).rowsRaw(rows.toArray(new Object[0][])).execute();
                written = rows.size();
            } catch (Exception e) {
                LOG.warn("KLineStore batch upsert failed for {} ({} rows): {}", code, rows.size(), e.getMessage());
                written = upsertRowByRow(sql, rows);
            }
            // V3 覆盖账本：事实层(NONE)写入后刷新该码覆盖区间
            if (ADJUST_NONE.equals(adj)) refreshCoverageLocked(code, market, period);
            return written;
        } finally {
            writeLock.unlock();
        }
    }

    /** 逐行兜底 — 容忍单行失败，返回成功行数。 */
    private int upsertRowByRow(String sql, List<Object[]> rows) {
        int count = 0;
        for (var row : rows) {
            try {
                db.execute(sql, row);
                count++;
            } catch (Exception e) {
                LOG.warn("KLineStore row upsert failed: {}", e.getMessage());
            }
        }
        return count;
    }

    /**
     * 整段替换（delete + 批量 INSERT）— 供整代码重写路径使用。
     *
     * <p>对 1GB+ 的库，MERGE 的逐行存在性检查会经 secondary index 随机回读
     * PK 页，单码上千行时病态地慢（实测分钟级）。整段重写用不上 MERGE 的
     * 幂等，delete 后纯 INSERT 批量写入快一个量级。失败时逐行兜底，重放安全。
     *
     * @return 成功写入的行数
     */
    public int replace(List<? extends KLineBar> bars, String code, Market market, Period period, String adjust) {
        if (bars.isEmpty()) return 0;
        String adj = (adjust == null || adjust.isBlank()) ? ADJUST_NONE : adjust;
        var rows = new ArrayList<Object[]>(bars.size());
        for (var b : bars) {
            if (!isValidBar(b)) {
                LOG.debug("KLineStore ignored invalid bar for {}:{}/{} on {}",
                    market, code, period, b != null ? b.date() : null);
                continue;
            }
            rows.add(new Object[]{market.name(), code, b.date(),
                b.open(), b.high(), b.low(), b.close(), b.volume(), b.amount(), adj});
        }
        if (rows.isEmpty()) return 0;
        var insertSql = "INSERT INTO " + period.table
            + " (market, code, trade_date, open, high, low, close, volume, amount, adjust)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        writeLock.lock();
        try {
            int written;
            // 审计 F-23：delete 与 INSERT 同事务 — 旧实现两个独立提交，
            // 中途崩溃 = 该股整历史丢失；WAL 读者还看得见"已删未插"空窗。
            // freeway 不支持嵌套事务：已在调用方事务内时直接参与，不自开、不做逐行兜底
            // （失败冒泡 → 调用方事务整体回滚）。
            if (db.inTransaction()) {
                deleteCodeLocked(code, market, period);
                db.batch(insertSql).rowsRaw(rows.toArray(new Object[0][])).execute();
                written = rows.size();
            } else {
                // 审计 2026-11-18 P1-3③：删除非事务 fallback——那正是 F-23 要消灭的
                // "先 delete、再逐行 insert"窗口（事务失败后重新制造它）。事务失败让
                // 异常冒泡：调用方整体感知失败，库里绝不残留"删了没插"或半写状态。
                db.transaction(() -> {
                    deleteCodeLocked(code, market, period);
                    db.batch(insertSql).rowsRaw(rows.toArray(new Object[0][])).execute();
                });
                written = rows.size();
            }
            if (ADJUST_NONE.equals(adj)) refreshCoverageLocked(code, market, period);
            return written;
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 把多步删写（口径切换等）包进单个事务 — 持用户级写锁；任一步失败整体回滚，
     * 读者永远看不到"已删未插"的中间态。内部再调用本类写方法安全
     * （ReentrantLock 可重入，freeway 事务按线程绑定同连接）。
     */
    public void transactional(Runnable work) {
        writeLock.lock();
        try {
            db.transaction(() -> work.run());
        } finally {
            writeLock.unlock();
        }
    }

    /** 派生数据范围替换（删窗口旧行 + upsert）— 供周/月线等"键随数据右移"的派生周期使用。
     *  轮次 3 修复 M1：与 {@link #replace} 同款事务语义（F-23）——删+写同事务，
     *  此前两步独立提交，中途失败窗口内读者可见"已删未插"空窗、旧行残留会虚高写入数。 */
    public int replaceRange(List<? extends KLineBar> bars, String code, Market market, Period period,
                            String adjust, LocalDate from, LocalDate to) {
        if (bars == null || bars.isEmpty()) return 0;
        writeLock.lock();
        try {
            if (db.inTransaction()) {
                deleteRangeLocked(code, market, period, from, to);
                return upsert(bars, code, market, period, adjust);
            }
            int[] written = {0};
            try {
                db.transaction(() -> {
                    deleteRangeLocked(code, market, period, from, to);
                    written[0] = upsert(bars, code, market, period, adjust);
                });
            } catch (Exception e) {
                written[0] = 0;
                LOG.warn("KLineStore replaceRange tx failed for {}:{}/{}: {}",
                    market, code, period, e.getMessage());
            }
            return written[0];
        } finally {
            writeLock.unlock();
        }
    }

    /** 窗口删除（须持 writeLock）；供 replaceRange 事务内复用。 */
    private void deleteRangeLocked(String code, Market market, Period period, LocalDate from, LocalDate to) {
        int deleted = db.query("DELETE FROM " + period.table
            + " WHERE market = :market AND code = :code"
            + " AND trade_date >= :from AND trade_date <= :to",
            market.name(), code, from, to).execute().rows();
        if (deleted > 0) {
            LOG.debug("KLineStore range deleted {} stale {} bars for {}:{} [{},{}]",
                deleted, period, market, code, from, to);
        }
    }

    /** V3 K 线覆盖账本刷新（须在 writeLock 内调用）— 只维护 data_coverage，不触碰 factor_coverage。 */
    private void refreshCoverageLocked(String code, Market market, Period period) {
        try {
            var row = db.query("SELECT MIN(trade_date) AS a, MAX(trade_date) AS b,"
                    + " COUNT(*) AS n FROM " + period.table
                    + " WHERE market = :m AND code = :c AND adjust = :a",
                market.name(), code, ADJUST_NONE).one(Row.class);
            int bars = row.isPresent() && row.get().asInt("n") != null ? row.get().asInt("n") : 0;
            if (bars == 0) {
                db.execute("DELETE FROM " + TABLE_COVERAGE
                    + " WHERE market = :m AND code = :c AND period = :p",
                    market.name(), code, period.name());
                return;
            }
            var first = row.get().asLocalDate("a");
            var last = row.get().asLocalDate("b");
            db.execute("INSERT OR IGNORE INTO " + TABLE_COVERAGE
                    + " (market, code, period)"
                    + " VALUES (:m, :c, :p)",
                market.name(), code, period.name());
            db.execute("UPDATE " + TABLE_COVERAGE
                    + " SET first_date = :a, last_date = :b, bars = :n,"
                    + " updated_at = CURRENT_TIMESTAMP"
                    + " WHERE market = :m AND code = :c AND period = :p",
                first, last, bars, market.name(), code, period.name());
        } catch (Exception e) {
            LOG.warn("KLineStore coverage refresh failed for {}:{}/{}: {}", market, code, period, e.getMessage());
        }
    }

    /** 删除失败必须冒泡 — 吞掉会让后续 INSERT 在旧行上撞 PK，整股静默半写（审计 F-23）。 */
    private void deleteCodeLocked(String code, Market market, Period period) {
        db.query("DELETE FROM " + period.table + " WHERE market = :market AND code = :code",
            market.name(), code).execute();
    }

    // 逐行 INSERT 兜底已删除（审计 2026-11-18 P1-3③）——它与非事务 fallback 是同一
    // 个 F-23 窗口的两个半边：单行失败容忍 = "删了没插全"。写路径现在只有全事务成功
    // 或整体失败两种终态。

    /**
     * K线最小质量契约。坏行不应进入指标、流动性筛选或回测执行价格。
     * 复权字符串保留由调用方管理，避免破坏已有数据迁移；这里只校验价格和交易量。
     */
    public static boolean isValidBar(KLineBar bar) {
        if (bar == null || bar.date() == null
                || bar.open() == null || bar.high() == null
                || bar.low() == null || bar.close() == null) return false;
        if (bar.open().signum() <= 0 || bar.high().signum() <= 0
                || bar.low().signum() <= 0 || bar.close().signum() <= 0
                || bar.volume() < 0) return false;
        return bar.high().compareTo(bar.low()) >= 0
            && bar.high().compareTo(bar.open()) >= 0
            && bar.high().compareTo(bar.close()) >= 0
            && bar.low().compareTo(bar.open()) <= 0
            && bar.low().compareTo(bar.close()) <= 0;
    }

    /**
     * 该股全部日期的成交额映射（date → amount）。用于腾讯 qfq 源（无 amount）
     * 写入前与存量 amount 合并，避免覆盖丢失。
     */
    public Map<LocalDate, BigDecimal> amountMap(String code, Market market, Period period) {
        if (useReadPool()) return readView().amountMap(code, market, period);
        if (analytics != null) {
            try {
                var m = analytics.amountMap(code, market, period);
                if (m != null) return m;
            } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.amountMap");
                LOG.warn("KLineStore analytics amountMap failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var sql = "SELECT trade_date, amount FROM " + period.table
                + " WHERE market = :market AND code = :code";
        var result = new LinkedHashMap<LocalDate, BigDecimal>();
        try {
            for (var r : db.query(sql, market.name(), code).list(Row.class)) {
                var d = r.asLocalDate("trade_date");
                var a = r.asBigDecimal("amount");
                if (d != null && a != null) result.put(d, a);
            }
        } catch (Exception e) {
            DbContention.rethrowIfContention(e, "KLineStore.amountMap");
            LOG.warn("KLineStore amountMap failed for {}: {}", code, e.getMessage());
        }
        return result;
    }
}
