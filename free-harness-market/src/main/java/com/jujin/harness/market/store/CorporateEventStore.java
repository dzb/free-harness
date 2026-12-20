package com.jujin.harness.market.store;
import com.jujin.harness.market.store.db.DbWriteGate;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 复权因子事件存储 — 开放事件表（除权除息事件流，任意来源可写）。
 *
 * <p><b>开放机制</b>（见 {@code docs/data-layer-v2.md} §4.4）：复权因子事件的
 * 来源是可插拔的 —
 * <ul>
 *   <li>自动：hithink {@code corporate-actions} 端点 / 全市场 Parquet dump（含配股）</li>
 *   <li>手动：HTTP {@code POST /api/data/factors/{code}} 传入事件参数（分红/送转/配股），
 *       或任意内部调用方 {@link #upsertEvents}</li>
 * </ul>
 * 事件入库后经 {@link AdjustmentFactorStore#generateFactorsFromEvents} 生成
 * 每日因子（需要本地 raw 收盘提供除权参考价），写入因子表即完成该股复权。
 *
 * <p>事件表保存源数据（可审计、可重新生成因子）；因子表是派生数据（读取侧
 * 只查因子表）。同一事件重复写入幂等（按 ex_date 覆盖）。
 */
public final class CorporateEventStore {

    private static final Logger LOG = LoggerFactory.getLogger(CorporateEventStore.class);

    private static final String TABLE = "corporate_events";

    private static final String DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE + " (\n"
        + "    market             CHAR(2)       NOT NULL,\n"
        + "    code               CHAR(6)       NOT NULL,\n"
        + "    ex_date            DATE          NOT NULL,\n"
        + "    dividend_per_share DECIMAL(12,4) DEFAULT 0,  -- 每股现金分红（税前）\n"
        + "    per_share_bonus    DECIMAL(12,4) DEFAULT 0,  -- 每股送转比例（0.1=10送1）\n"
        + "    allotment_ratio    DECIMAL(12,4) DEFAULT 0,  -- 配股比例\n"
        + "    allotment_price    DECIMAL(12,4) DEFAULT 0,  -- 配股价\n"
        + "    source             VARCHAR(32)   NOT NULL DEFAULT 'manual',  -- 事件来源\n"
        + "    created_at         TIMESTAMP     DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')),\n"
        + "    PRIMARY KEY (market, code, ex_date)\n"
        + ")";

    private static final String COVERAGE_TABLE = "corporate_event_coverage";

    private static final String COVERAGE_DDL =
        "CREATE TABLE IF NOT EXISTS " + COVERAGE_TABLE + " (\n"
        + "    market     CHAR(2)     NOT NULL,\n"
        + "    code       CHAR(6)     NOT NULL,\n"
        + "    status     VARCHAR(16) NOT NULL,\n"
        + "    events     INT         NOT NULL DEFAULT 0,\n"
        + "    source     VARCHAR(32) NOT NULL DEFAULT 'manual',\n"
        + "    checked_at TIMESTAMP   DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')),\n"
        + "    note       TEXT,\n"
        + "    PRIMARY KEY (market, code)\n"
        + ")";

    public enum CoverageStatus { COVERED, EMPTY, ERROR, UNKNOWN }

    public record Coverage(CoverageStatus status, int events, String source, String note) {
        public static final Coverage UNKNOWN = new Coverage(
            CoverageStatus.UNKNOWN, 0, "", "");
    }

    private final Database db;
    private final DuckDbAnalyticsReader analytics;

    @com.jujin.freeway.ioc.annotation.Inject
    public CorporateEventStore(Database db) {
        this.db = db;
        this.analytics = DuckDbAnalyticsReader.fromEnvironment(db);
        db.execute(DDL);
        db.execute(COVERAGE_DDL);
    }

    /** 除权除息事件（开放参数）。 */
    public record CorporateEvent(LocalDate exDate, BigDecimal dividendPerShare,
                                 BigDecimal perShareBonus, BigDecimal allotmentRatio,
                                 BigDecimal allotmentPrice, String source) {

        public CorporateEvent {
            if (dividendPerShare == null) dividendPerShare = BigDecimal.ZERO;
            if (perShareBonus == null) perShareBonus = BigDecimal.ZERO;
            if (allotmentRatio == null) allotmentRatio = BigDecimal.ZERO;
            if (allotmentPrice == null) allotmentPrice = BigDecimal.ZERO;
            if (source == null || source.isBlank()) source = "manual";
        }
    }

    /**
     * 开放写入：任意来源的事件入库（幂等，同 (code, ex_date) 覆盖）。
     *
     * @param source 来源标识（"hithink"/"manual"/"dump-v2e" 等）
     * @return 写入条数
     */
    public int upsertEvents(String code, Market market, List<CorporateEvent> events) {
        if (events == null || events.isEmpty()) return 0;
        int n = 0;
        DbWriteGate.LOCK.lock();
        try {
            for (var e : events) {
                e = mergeWithExisting(code, market, e);
                db.execute("INSERT OR REPLACE INTO " + TABLE
                    + " (market, code, ex_date, dividend_per_share, per_share_bonus,"
                    + "  allotment_ratio, allotment_price, source, created_at)"
                    + " VALUES (:m, :c, :d, :div, :bonus, :allo, :ap, :src, :ts)",
                    market.name(), code, e.exDate(),
                    e.dividendPerShare(), e.perShareBonus(),
                    e.allotmentRatio(), e.allotmentPrice(),
                    e.source(), Instant.now().toString());
                n++;
            }
            return n;
        } finally {
            DbWriteGate.LOCK.unlock();
        }
    }

    /** 记录事件同步覆盖：成功但无事件 = EMPTY，失败 = ERROR，不能都当作“无事件”。 */
    public void markCoverage(String code, Market market, CoverageStatus status,
                             int events, String source, String note) {
        if (code == null || market == null || status == null || status == CoverageStatus.UNKNOWN) return;
        DbWriteGate.LOCK.lock();
        try {
            db.execute("INSERT OR REPLACE INTO " + COVERAGE_TABLE
                    + " (market, code, status, events, source, checked_at, note)"
                    + " VALUES (:m, :c, :s, :n, :src, :ts, :note)",
                market.name(), code, status.name(), events,
                source != null ? source : "unknown", Instant.now().toString(),
                note);
        } catch (Exception e) {
            LOG.warn("Corporate event coverage write failed for {}: {}", code, e.getMessage());
        } finally {
            DbWriteGate.LOCK.unlock();
        }
    }

    public Coverage coverage(String code, Market market) {
        try {
            var row = db.query("SELECT status, events, source, checked_at, note FROM "
                    + COVERAGE_TABLE + " WHERE market = :m AND code = :c",
                market.name(), code).one(Row.class);
            if (row.isEmpty()) return Coverage.UNKNOWN;
            return new Coverage(
                CoverageStatus.valueOf(row.get().asString("status")),
                row.get().asInt("events") != null ? row.get().asInt("events") : 0,
                row.get().asString("source"),
                row.get().asString("note"));
        } catch (Exception e) {
            return Coverage.UNKNOWN;
        }
    }

    /**
     * 同 ex_date 字段级合并（审计 7.2）：传入为 0/null 的字段继承存量 —
     * hithink dump 强制 allotment=0 不再清掉手动录入的配股信息；manual 来源优先保留。
     */
    private CorporateEvent mergeWithExisting(String code, Market market, CorporateEvent e) {
        // 写入合并必须基于 SQLite 真源，避免 forced/stale Parquet 漏掉刚写入的旧事件
        var old = eventsSqlite(code, market).stream()
            .filter(x -> x.exDate().equals(e.exDate())).findFirst().orElse(null);
        if (old == null) return e;
        return new CorporateEvent(e.exDate(),
            pick(e.dividendPerShare(), old.dividendPerShare()),
            pick(e.perShareBonus(), old.perShareBonus()),
            pick(e.allotmentRatio(), old.allotmentRatio()),
            pick(e.allotmentPrice(), old.allotmentPrice()),
            "manual".equals(e.source()) || "manual".equals(old.source())
                ? "manual" : e.source());
    }

    private static java.math.BigDecimal pick(java.math.BigDecimal incoming,
                                             java.math.BigDecimal existing) {
        return incoming != null && incoming.signum() != 0 ? incoming : existing;
    }

    /** 查询单股事件（ex_date 升序）。 */
    public List<CorporateEvent> events(String code, Market market) {
        if (analytics != null) {
            try {
                var list = analytics.corporateEvents(code, market);
                if (list != null) return list;
            } catch (Exception e) {
                LOG.warn("CorporateEventStore analytics events failed ({}), fallback sqlite: {}",
                    code, e.getMessage());
            }
        }
        return eventsSqlite(code, market);
    }

    private List<CorporateEvent> eventsSqlite(String code, Market market) {
        var rows = db.query("SELECT ex_date, dividend_per_share, per_share_bonus,"
                + " allotment_ratio, allotment_price, source FROM " + TABLE
                + " WHERE market = :m AND code = :c ORDER BY ex_date",
            market.name(), code).list(Row.class);
        var out = new ArrayList<CorporateEvent>(rows.size());
        for (var r : rows) {
            out.add(new CorporateEvent(r.asLocalDate("ex_date"),
                r.asBigDecimal("dividend_per_share"), r.asBigDecimal("per_share_bonus"),
                r.asBigDecimal("allotment_ratio"), r.asBigDecimal("allotment_price"),
                r.asString("source")));
        }
        return out;
    }

    /** 单股事件数（观测用）。 */
    public int count(String code, Market market) {
        if (analytics != null) {
            try {
                var c = analytics.countCorporateEvents(code, market);
                if (c != null) return c;
            } catch (Exception e) {
                LOG.warn("CorporateEventStore analytics count failed ({}), fallback sqlite: {}",
                    code, e.getMessage());
            }
        }
        var row = db.query("SELECT COUNT(*) c FROM " + TABLE
            + " WHERE market = :m AND code = :c", market.name(), code).one(Row.class);
        return row.map(r -> r.asInt("c")).orElse(0);
    }

    /** 删除单股全部事件（重新录入/清理用）。 */
    public int deleteEvents(String code, Market market) {
        DbWriteGate.LOCK.lock();
        try {
            return db.query("DELETE FROM " + TABLE + " WHERE market = :m AND code = :c",
                market.name(), code).execute().rows();
        } finally {
            DbWriteGate.LOCK.unlock();
        }
    }
}
