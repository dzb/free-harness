package com.jujin.agent.data.db;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.OptionalDouble;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Database-backed K-line storage — uses Freeway {@link Database} (H2/PostgreSQL/etc).
 *
 * <p>Replaces the old per-stock binary file format. Auto-creates table on first use.
 * Supports CN/US/HK markets with the same schema.
 *
 * <h3>Schema</h3>
 * <pre>
 * kline_{period} (market, code, trade_date)
 *   market      CHAR(2)      PK   — 定长: CN/US/HK
 *   code        CHAR(6)      PK   — 定长: CN 6位 / US、HK 规范化后 ≤5位
 *   trade_date  DATE         PK
 *   open        DECIMAL(12,4)
 *   high        DECIMAL(12,4)
 *   low         DECIMAL(12,4)
 *   close       DECIMAL(12,4)
 *   volume      BIGINT
 *   amount      DECIMAL(20,4)
 * </pre>
 */
public final class KlineStore {

    private static final Logger LOG = LoggerFactory.getLogger(KlineStore.class);

    private static final String TABLE_DAILY = "kline_daily";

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

    /**
     * 串行化写入：H2 单写锁，并发 batch MERGE 会互相阻塞等待写锁，
     * 等待期间各自占用连接池连接 → 并发采集时连接池耗尽。此处先在用户态排队，
     * 拿到锁后才取连接执行，等待线程不占连接。
     */
    private final java.util.concurrent.locks.ReentrantLock writeLock =
        new java.util.concurrent.locks.ReentrantLock();

    @Inject
    public KlineStore(Database db, AdjustmentFactorStore factorStore) {
        this.db = db;
        this.factorStore = factorStore;
        ensureTables();
    }

    private void ensureTables() {
        for (var p : Period.values()) {
            var ddl = DDL.replace(TABLE_DAILY, p.table);
            db.execute(ddl);
            migrateColumnType(p.table, "code", "CHAR(6)");
            migrateColumnType(p.table, "market", "CHAR(2)");
            // 口径列：存量表迁移（H2 支持 ADD COLUMN IF NOT EXISTS，幂等）
            db.execute("ALTER TABLE " + p.table + " ADD COLUMN IF NOT EXISTS"
                + " adjust VARCHAR(4) NOT NULL DEFAULT 'NONE'");
            // 历史口径更正：存量 Baidu 兜底行此前误标 NONE，实测 Baidu getstockquotation
            // 返回的就是前复权，统一更正为 QFQ。已停机经 H2 shell 一次性执行
            // （UPDATE ... WHERE adjust='NONE' 全表扫描超 15s 语句超时，不适宜启动时执行）；
            // 代码侧已不再为 CN 写 NONE（回退路径同标 QFQ），新库无 NONE 行。
            // 全市场区间扫描/统计（batchQuery、latestDatesByCode GROUP BY）走复合索引，避免大表全扫。
            // 注意：不再建 (code)/(trade_date) 单列索引 — 所有查询路径都带 market 过滤，
            // 主键 (market, code, trade_date) 前缀即覆盖，单列索引纯属写放大（7.7M 行 × ~40B ≈ 数百 MB）。
            db.execute("CREATE INDEX IF NOT EXISTS idx_" + p.table + "_market_date"
                + " ON " + p.table + "(market, trade_date)");
            // 旧版本曾建过冗余单列索引 — 幂等清理
            db.execute("DROP INDEX IF EXISTS idx_" + p.table + "_code");
            db.execute("DROP INDEX IF EXISTS idx_" + p.table + "_date");
        }
        LOG.info("KlineStore: tables initialized");
    }

    /**
     * 迁移: 主键列收敛为定长 CHAR — code CHAR(6)（CN 6 位 / US、HK ≤5 位）、
     * market CHAR(2)（CN/US/HK 均为 2 字符）。幂等 — 已是 CHAR 则跳过；
     * H2 比较忽略尾部空格，读回值无空格污染。
     */
    private void migrateColumnType(String table, String column, String targetType) {
        try {
            var rows = db.query(
                "SELECT data_type FROM information_schema.columns"
                + " WHERE UPPER(table_name) = :t AND UPPER(column_name) = :c", table.toUpperCase(), column.toUpperCase()).list(Row.class);
            if (rows.isEmpty()) return;
            String type = rows.get(0).string("data_type");
            if (type != null && !type.equalsIgnoreCase("CHARACTER")) {
                db.execute("ALTER TABLE " + table + " ALTER COLUMN " + column + " " + targetType);
                LOG.info("KlineStore: migrated {}.{} {} → {}", table, column, type, targetType);
            }
        } catch (Exception e) {
            LOG.warn("KlineStore: {} column migration skipped for {}: {}", column, table, e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Read
    // ═══════════════════════════════════════════════════════════════

    public List<KLineBar> query(String code, LocalDate from, LocalDate to) {
        return query(code, Market.CN, Period.DAILY, from, to);
    }

    public List<KLineBar> query(String code, Market market, LocalDate from, LocalDate to) {
        return query(code, market, Period.DAILY, from, to);
    }

    /** 日线口径参数查询（V2，默认 DAILY）。 */
    public List<KLineBar> query(String code, Market market, LocalDate from, LocalDate to,
                                String adjust) {
        return query(code, market, Period.DAILY, from, to, adjust);
    }

    /** 默认 CN 市场 + DAILY 的口径参数查询（V2，图表/工具路径）。 */
    public List<KLineBar> query(String code, LocalDate from, LocalDate to, String adjust) {
        return query(code, Market.CN, Period.DAILY, from, to, adjust);
    }

    public List<KLineBar> query(String code, Market market, Period period,
                                LocalDate from, LocalDate to) {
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
        List<KLineBar> bars = queryRaw(code, market, period, from, to);
        if (bars.isEmpty() || adjust == null || ADJUST_NONE.equals(adjust)) return bars;
        String stored = bars.get(0).adjust();
        if (ADJUST_QFQ.equals(stored) || ADJUST_HFQ.equals(stored)) {
            return bars; // 存量已是复权口径 — 直读（双轨过渡期）
        }
        // 存储为 raw — 用因子表本地计算（复权价 = raw × factor）
        try {
            var factors = factorStore.factors(code, market);
            return AdjustmentFactorStore.applyFactors(bars, factors, adjust);
        } catch (Exception e) {
            LOG.warn("KlineStore adjusted query failed for {}:{}: {}", market, code, e.getMessage());
            return bars; // 降级返回 raw
        }
    }

    private List<KLineBar> queryRaw(String code, Market market, Period period,
                                    LocalDate from, LocalDate to) {
        var sql = "SELECT trade_date, open, high, low, close, volume, amount, adjust FROM " + period.table
                + " WHERE market = :market AND code = :code"
                + " AND trade_date BETWEEN :from AND :to ORDER BY trade_date";
        try {
            var rows = db.query(sql, market.name(), code, from, to).list(Row.class);
            var result = new ArrayList<KLineBar>(rows.size());
            var seenAdjust = new LinkedHashSet<String>();
            for (var r : rows) {
                var adj = r.string("adjust");
                var bar = new Bar(
                    r.date("trade_date"),
                    r.decimal("open"),
                    r.decimal("high"),
                    r.decimal("low"),
                    r.decimal("close"),
                    r.longValue("volume"),
                    r.decimal("amount"),
                    adj);
                if (!isValidBar(bar)) {
                    LOG.debug("KlineStore ignored invalid bar for {}:{}/{} on {}",
                        market, code, period, bar.date());
                    continue;
                }
                seenAdjust.add(adj != null ? adj : ADJUST_NONE);
                result.add(bar);
            }
            if (seenAdjust.size() > 1) {
                LOG.warn("KlineStore mixed adjust {} for {}:{}/{} — 混口径数据，消费方需警惕",
                    seenAdjust, market, code, period);
                return List.of();
            }
            return result;
        } catch (Exception e) {
            LOG.warn("KlineStore query failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    public Optional<LocalDate> latestDate(StockIdentity stock) {
        return latestDate(stock.code(), stock.market(), Period.DAILY);
    }

    public Optional<LocalDate> latestDate(String code, Market market, Period period) {
        var sql = "SELECT MAX(trade_date) AS d FROM " + period.table
                + " WHERE market = :market AND code = :code";
        try {
            var row = db.query(sql, market.name(), code).one(Row.class);
            if (row.isEmpty()) return Optional.empty();
            var d = row.get().date("d");
            return d != null ? Optional.of(d) : Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** 该 (code, market, period) 是否已存在指定复权口径的行 — 用于回退决策（避免混口径）。 */
    public boolean hasAdjust(String code, Market market, Period period, String adjust) {
        var sql = "SELECT 1 FROM " + period.table
                + " WHERE market = :market AND code = :code AND adjust = :adjust LIMIT 1";
        try {
            return db.query(sql, market.name(), code, adjust).one(Row.class).isPresent();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 一次性取回该市场所有代码的最新交易日（仅统计 {@code from} 之后的日期）。
     * 用于批量陈旧判断，避免全市场 N+1 次 {@link #latestDate} 小查询。
     */
    public Map<String, LocalDate> latestDatesByCode(Market market, Period period, LocalDate from) {
        var sql = "SELECT code, MAX(trade_date) AS d FROM " + period.table
                + " WHERE market = :market AND trade_date >= :from GROUP BY code";
        var result = new LinkedHashMap<String, LocalDate>();
        try {
            for (var r : db.query(sql, market.name(), from).list(Row.class)) {
                var d = r.date("d");
                if (d != null) result.put(r.string("code"), d);
            }
        } catch (Exception e) {
            LOG.warn("KlineStore latestDatesByCode failed for {}: {}", market, e.getMessage());
        }
        return result;
    }

    public Optional<LocalDate> earliestDate(String code, Market market, Period period) {
        var sql = "SELECT MIN(trade_date) AS d FROM " + period.table
                + " WHERE market = :market AND code = :code";
        try {
            var row = db.query(sql, market.name(), code).one(Row.class);
            if (row.isEmpty()) return Optional.empty();
            var d = row.get().date("d");
            return d != null ? Optional.of(d) : Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public int recordCount(String code, Market market, Period period) {
        var sql = "SELECT COUNT(*) AS cnt FROM " + period.table
                + " WHERE market = :market AND code = :code";
        try {
            var row = db.query(sql, market.name(), code).one(Row.class);
            if (row.isEmpty()) return 0;
            var cnt = row.get().integer("cnt");
            return cnt != null ? cnt : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 全市场最新交易日 — 走 (market, trade_date) 复合索引，毫秒级。 */
    public Optional<LocalDate> maxTradeDate(Market market, Period period) {
        var sql = "SELECT MAX(trade_date) AS d FROM " + period.table
                + " WHERE market = :market";
        try {
            var row = db.query(sql, market.name()).one(Row.class);
            if (row.isEmpty()) return Optional.empty();
            var d = row.get().date("d");
            return d != null ? Optional.of(d) : Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** 窗口期内有数据的股票数（活跃口径） — 有界范围扫描，秒级返回。 */
    public int countDistinctCodes(Market market, Period period, LocalDate from) {
        var sql = "SELECT COUNT(DISTINCT code) AS c FROM " + period.table
                + " WHERE market = :market AND trade_date >= :from";
        try {
            var row = db.query(sql, market.name(), from).one(Row.class);
            if (row.isEmpty()) return 0;
            var c = row.get().integer("c");
            return c != null ? c : 0;
        } catch (Exception e) {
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
            return db.query(sql).param("market", market.name()).param("code", code).execute().rows();
        } catch (Exception e) {
            LOG.warn("KlineStore invalid-bar cleanup failed for {}:{}: {}", market, code, e.getMessage());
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
                LOG.info("KlineStore deleted {} rows for {}:{}/{}", n, market, code, period);
            }
            return n;
        } catch (Exception e) {
            LOG.warn("KlineStore delete failed for {}:{}: {}", market, code, e.getMessage());
            return 0;
        } finally {
            writeLock.unlock();
        }
    }

    public long count(StockIdentity stock) {
        return recordCount(stock.code(), stock.market(), Period.DAILY);
    }

    public long count(String code, Market market, Period period) {
        return recordCount(code, market, period);
    }

    // ═══════════════════════════════════════════════════════════════
    // Batch read (scoring hot path)
    // ═══════════════════════════════════════════════════════════════

    public OptionalDouble closePrice(String code, Market market, LocalDate date) {
        var sql = "SELECT close FROM " + TABLE_DAILY
                + " WHERE market = :market AND code = :code AND trade_date = :date";
        try {
            var row = db.query(sql, market.name(), code, date).one(Row.class);
            if (row.isEmpty()) return OptionalDouble.empty();
            var c = row.get().decimal("close");
            return c != null ? OptionalDouble.of(c.doubleValue()) : OptionalDouble.empty();
        } catch (Exception e) {
            return OptionalDouble.empty();
        }
    }

    public BatchResult batchQuery(Market market, LocalDate from, LocalDate to) {
        return batchQuery(market, Period.DAILY, from, to);
    }

    public BatchResult batchQuery(Market market, Period period, LocalDate from, LocalDate to) {
        var sql = "SELECT code, trade_date, open, high, low, close, volume, amount, adjust FROM " + period.table
                // 复合索引是 (market, trade_date)；先按日期读取避免全量结果再按 code 排序超时。
                // BatchResult 会按 code 分组，组内仍保持 trade_date 升序。
                + " WHERE market = :market AND trade_date BETWEEN :from AND :to ORDER BY trade_date, code";
        try {
            var rows = db.query(sql, market.name(), from, to).list(Row.class);
            return new BatchResult(rows);
        } catch (Exception e) {
            LOG.warn("KlineStore batchQuery failed: {}", e.getMessage());
            return new BatchResult(List.of());
        }
    }

    public static class BatchResult {
        private final LinkedHashMap<String, List<KLineBar>> byCode = new LinkedHashMap<>();

        BatchResult(List<Row> rows) {
            var adjustByCode = new HashMap<String, Set<String>>();
            for (var r : rows) {
                var code = r.string("code");
                var adj = r.string("adjust");
                var bar = new Bar(
                    r.date("trade_date"),
                    r.decimal("open"),
                    r.decimal("high"),
                    r.decimal("low"),
                    r.decimal("close"),
                    r.longValue("volume"),
                    r.decimal("amount"),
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
                    LOG.warn("KlineStore mixed adjust {} for batch code {} — excluded",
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
        var sql = "MERGE INTO " + period.table
                + " (market, code, trade_date, open, high, low, close, volume, amount, adjust)"
                + " KEY (market, code, trade_date)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        String adj = (adjust == null || adjust.isBlank()) ? ADJUST_NONE : adjust;
        var rows = new ArrayList<Object[]>(bars.size());
        for (var b : bars) {
            if (!isValidBar(b)) {
                LOG.debug("KlineStore ignored invalid bar for {}:{}/{} on {}",
                    market, code, period, b != null ? b.date() : null);
                continue;
            }
            rows.add(new Object[]{market.name(), code, b.date(),
                b.open(), b.high(), b.low(), b.close(), b.volume(), b.amount(), adj});
        }
        writeLock.lock();
        try {
            try {
                db.batch(sql).rows(rows).execute();
                return rows.size();
            } catch (Exception e) {
                LOG.warn("KlineStore batch upsert failed for {} ({} rows): {}", code, rows.size(), e.getMessage());
                return upsertRowByRow(sql, rows);
            }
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
                LOG.warn("KlineStore row upsert failed: {}", e.getMessage());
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
                LOG.debug("KlineStore ignored invalid bar for {}:{}/{} on {}",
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
            deleteCodeLocked(code, market, period);
            try {
                db.batch(insertSql).rows(rows).execute();
                return rows.size();
            } catch (Exception e) {
                LOG.warn("KlineStore replace batch insert failed for {} ({} rows): {}", code, rows.size(), e.getMessage());
                return insertRowByRow(insertSql, rows);
            }
        } finally {
            writeLock.unlock();
        }
    }

    private void deleteCodeLocked(String code, Market market, Period period) {
        try {
            db.query("DELETE FROM " + period.table + " WHERE market = :market AND code = :code",
                market.name(), code).execute();
        } catch (Exception e) {
            LOG.warn("KlineStore replace delete failed for {}:{}: {}", market, code, e.getMessage());
        }
    }

    /** 逐行 INSERT 兜底 — 容忍单行失败，返回成功行数。 */
    private int insertRowByRow(String sql, List<Object[]> rows) {
        int count = 0;
        for (var row : rows) {
            try {
                db.execute(sql, row);
                count++;
            } catch (Exception e) {
                LOG.warn("KlineStore row insert failed: {}", e.getMessage());
            }
        }
        return count;
    }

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
        var sql = "SELECT trade_date, amount FROM " + period.table
                + " WHERE market = :market AND code = :code";
        var result = new LinkedHashMap<LocalDate, BigDecimal>();
        try {
            for (var r : db.query(sql, market.name(), code).list(Row.class)) {
                var d = r.date("trade_date");
                var a = r.decimal("amount");
                if (d != null && a != null) result.put(d, a);
            }
        } catch (Exception e) {
            LOG.warn("KlineStore amountMap failed for {}: {}", code, e.getMessage());
        }
        return result;
    }
}
