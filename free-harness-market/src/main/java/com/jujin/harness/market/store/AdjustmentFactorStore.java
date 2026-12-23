package com.jujin.harness.market.store;
import com.jujin.harness.market.store.db.DbWriteGate;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 复权因子存储 — 每日复权因子 + 本地复权价计算（V2 raw+因子方案）。
 *
 * <p><b>设计</b>（见 {@code docs/data-layer-v2.md} §4）：日线存原始价（adjust=NONE），
 * 本表保存每日复权因子，读取时 {@code 复权价 = raw × factor}，口径自控。
 *
 * <p><b>因子来源</b>：
 * <ol>
 *   <li>主：切换期用标准前复权与原始价比值生成 {@code factor(t) = qfq(t)/raw(t)}
 *       （腾讯 qfqday / 同花顺官方 forward 实测一致，均为标准算法），
 *       分段台阶自动涵盖分红/送转/配股全部事件，与现成 qfq 完全一致。</li>
 *   <li>后续（V2-E）：hithink 全市场复权因子 Parquet dump（含配股）可直接灌入本表，
 *       因子源与行情源解耦，不再依赖任何单一源的复权行为。</li>
 * </ol>
 */
public final class AdjustmentFactorStore {

    private static final Logger LOG = LoggerFactory.getLogger(AdjustmentFactorStore.class);

    /** V3: 每日复权因子 = 除权事件的派生缓存（可随时由 corporate_events 全码重建）。 */
    static final String TABLE = "factor_daily";   // 包内可见: KLineStore 批量复权查询要 join 它

    private static final String DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE + " (\n"
        + "    market     CHAR(2)       NOT NULL,\n"
        + "    code       CHAR(6)       NOT NULL,\n"
        + "    trade_date DATE          NOT NULL,\n"
        + "    factor     DECIMAL(12,8) NOT NULL,  -- 复权因子：qfq(t)/raw(t)\n"
        + "    PRIMARY KEY (market, code, trade_date)\n"
        + ")";

    private final Database db;
    private final DuckDbAnalyticsReader analytics;

    @com.jujin.freeway.ioc.annotation.Inject
    public AdjustmentFactorStore(Database db) {
        this.db = db;
        this.analytics = DuckDbAnalyticsReader.fromEnvironment(db);
        // V3 全新建库/迁移建表：无 H2 时代的 legacy 事件表结构迁移
        db.execute(DDL);
    }

    /** 单日因子。 */
    public record Factor(LocalDate tradeDate, BigDecimal factor) {}

    /**
     * 批量写入每日因子（幂等，SQLite INSERT OR REPLACE；db.batch 一次往返）。
     *
     * <p>因子表与 KLINE 同库；batch 一次往返，失败回退逐行（容忍单行失败）。
     *
     * @return 成功写入行数
     */
    public int upsertFactors(String code, Market market, List<Factor> factors) {
        if (factors == null || factors.isEmpty()) return 0;
        DbWriteGate.LOCK.lock();
        try {
            var sql = "INSERT OR REPLACE INTO " + TABLE
                + " (market, code, trade_date, factor) VALUES (?, ?, ?, ?)";
            var rows = new ArrayList<Object[]>(factors.size());
            for (var f : factors) {
                rows.add(new Object[]{market.name(), code, f.tradeDate(), f.factor()});
            }
            int n;
            try {
                db.batch(sql).rowsRaw(rows.toArray(new Object[0][])).execute();
                n = rows.size();
            } catch (Exception e) {
                LOG.warn("Factor batch upsert failed for {} ({} rows): {}",
                    code, rows.size(), e.getMessage());
                n = 0;
                for (var f : factors) {
                    try {
                        db.execute(sql, market.name(), code, f.tradeDate(), f.factor());
                        n++;
                    } catch (Exception ex) {
                        LOG.warn("Factor row upsert failed for {}: {}", code, ex.getMessage());
                    }
                }
            }
            // V3 账本：因子派生缓存覆盖区间 + 版本水印
            updateFactorCoverage(code, market);
            return n;
        } finally {
            DbWriteGate.LOCK.unlock();
        }
    }

    /** 因子覆盖账本（独立表 factor_coverage）：更新区间与版本水印（派生缓存代际）。 */
    private void updateFactorCoverage(String code, Market market) {
        try {
            var row = db.query("SELECT MIN(trade_date) AS a, MAX(trade_date) AS b FROM " + TABLE
                + " WHERE market = :m AND code = :c", market.name(), code).one(Row.class);
            java.time.LocalDate first = row.isPresent() ? row.get().asLocalDate("a") : null;
            java.time.LocalDate last = row.isPresent() ? row.get().asLocalDate("b") : null;
            db.execute("INSERT OR IGNORE INTO " + KLineStore.TABLE_FACTOR_COVERAGE
                + " (market, code, factor_version)"
                + " VALUES (:m, :c, 0)",
                market.name(), code);
            db.execute("UPDATE " + KLineStore.TABLE_FACTOR_COVERAGE
                + " SET first_date = :a, last_date = :b,"
                + " factor_version = COALESCE(factor_version, 0) + 1,"
                + " updated_at = CURRENT_TIMESTAMP"
                + " WHERE market = :m AND code = :c",
                first, last, market.name(), code);
        } catch (Exception e) {
            LOG.warn("Factor coverage update failed for {}: {}", code, e.getMessage());
        }
    }

    /** 查询单股因子（trade_date 升序）。 */
    public List<Factor> factors(String code, Market market) {
        return factors(code, market, null, null);
    }

    /** 查询单股因子（可按日期范围裁剪；from/to 为空表示不限制）。 */
    public List<Factor> factors(String code, Market market, LocalDate from, LocalDate to) {
        if (analytics != null) {
            try {
                var list = analytics.factors(code, market, from, to);
                if (list != null) return list;
            } catch (Exception e) {
                LOG.warn("AdjustmentFactorStore analytics read failed ({}), fallback sqlite: {}",
                    code, e.getMessage());
            }
        }
        var sql = new StringBuilder("SELECT trade_date, factor FROM " + TABLE
            + " WHERE market = :m AND code = :c AND factor > 0");
        var args = new ArrayList<Object>();
        args.add(market.name());
        args.add(code);
        if (from != null) {
            sql.append(" AND trade_date >= :from");
            args.add(from);
        }
        if (to != null) {
            sql.append(" AND trade_date <= :to");
            args.add(to);
        }
        sql.append(" ORDER BY trade_date");
        var rows = db.query(sql.toString(), args.toArray()).list(Row.class);
        var out = new ArrayList<Factor>(rows.size());
        for (var r : rows) {
            out.add(new Factor(r.asLocalDate("trade_date"), r.asBigDecimal("factor")));
        }
        return out;
    }

    /** 区间内全部代码的因子（一次读取，供因子运行批量预取）。 */
    public Map<String, List<Factor>> factorsByRange(Market market, LocalDate from, LocalDate to) {
        if (from == null || to == null) return Map.of();
        if (analytics != null) {
            try {
                var map = analytics.factorsByRange(market, from, to);
                if (map != null) return map;
            } catch (Exception e) {
                LOG.warn("AdjustmentFactorStore analytics factorsByRange failed, fallback sqlite: {}",
                    e.getMessage());
            }
        }
        var out = new LinkedHashMap<String, List<Factor>>();
        var rows = db.query("SELECT code, trade_date, factor FROM " + TABLE
            + " WHERE market = :market AND factor > 0"
            + " AND trade_date BETWEEN :from AND :to ORDER BY code, trade_date",
            market.name(), from, to).list(Row.class);
        for (var r : rows) {
            out.computeIfAbsent(r.asString("code"), k -> new ArrayList<>())
                .add(new Factor(r.asLocalDate("trade_date"), r.asBigDecimal("factor")));
        }
        return out;
    }

    public boolean hasFactors(String code, Market market) {
        return !factors(code, market).isEmpty();
    }

    /** 删除单股全部因子（重算/清理用）。 */
    public int deleteFactors(String code, Market market) {
        DbWriteGate.LOCK.lock();
        try {
            int n = db.query("DELETE FROM " + TABLE + " WHERE market = :m AND code = :c",
                market.name(), code).execute().rows();
            db.execute("DELETE FROM " + KLineStore.TABLE_FACTOR_COVERAGE
                + " WHERE market = :m AND code = :c", market.name(), code);
            return n;
        } finally {
            DbWriteGate.LOCK.unlock();
        }
    }

    /** 单股因子数（观测用）。 */
    public int count(String code, Market market) {
        if (analytics != null) {
            try {
                var c = analytics.countFactors(code, market);
                if (c != null) return c;
            } catch (Exception e) {
                LOG.warn("AdjustmentFactorStore analytics count failed, fallback sqlite: {}", e.getMessage());
            }
        }
        var row = db.query("SELECT COUNT(*) c FROM " + TABLE
            + " WHERE market = :m AND code = :c", market.name(), code).one(Row.class);
        return row.map(r -> r.asInt("c")).orElse(0);
    }

    // ═══════════════════════════════════════════════════════════════
    // 因子生成（事件法：开放事件 → 每日因子）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 从除权除息事件 + 原始日线生成每日因子（开放事件机制的因子推导路径）。
     *
     * <p>除权参考价法：事件在除权日当天生效（与腾讯/同花顺标准一致），
     * factor(t) = ∏_{ex_date > t} adj_i（除权日当天不含当天事件），其中
     * adj_i = (P_prev − div + 配股比例×配股价) / ((1 + 送转 + 配股比例) × P_prev)，
     * P_prev = 除权日前一交易日 raw 收盘（数据缺失的事件跳过并告警）。
     *
     * <p>纯函数：不读写存储。与比值法（{@link #factorsFromRatio}）互为
     * 独立推导路径 — 事件完整时两者应一致（可用作交叉校验）。
     *
     * @param rawBars 原始日线（升序）
     * @param events  事件流（开放来源）；null/空返回空。顺序不敏感 —
     *                上游如 HiThink corporate-actions 按 ex_date 降序返回，
     *                系数表用 TreeMap 强制升序，保证后缀累积正确
     * @return 每日因子（升序，与 rawBars 对齐）
     */
    public static List<Factor> generateFactorsFromEvents(List<? extends KLineBar> rawBars,
                                                         List<CorporateEventStore.CorporateEvent> events) {
        if (rawBars == null || rawBars.isEmpty() || events == null || events.isEmpty()) {
            return List.of();
        }
        // 1) 每个事件系数 adj_i（需要除权日前一交易日 raw 收盘）
        var adjByExDate = new java.util.TreeMap<LocalDate, BigDecimal>();
        for (var e : events) {
            BigDecimal prevClose = prevCloseBefore(rawBars, e.exDate());
            if (prevClose == null || prevClose.signum() <= 0) {
                LOG.debug("Event {} skipped: no raw close before ex_date", e.exDate());
                continue;
            }
            var adj = eventCoefficient(e, prevClose);
            // 事件系数防御：(0,2] 之外必是坏数据（负分子 = 分红≥前收 之类），
            // 入库会产出负/爆表因子把复权价写成错误值还标 QFQ
            if (adj.signum() <= 0 || adj.compareTo(EVENT_COEFF_MAX) > 0) {
                LOG.warn("Event {} coefficient {} implausible (must be in (0,{}]) — skipped",
                    e.exDate(), adj, EVENT_COEFF_MAX);
                continue;
            }
            adjByExDate.put(e.exDate(), adj);
        }
        if (adjByExDate.isEmpty()) return List.of();

        // 2) 后缀累积：factor(t) = ∏_{ex_date > t} adj — 除权日当天不含当天事件
        //    （除权日 raw 已是除权后价格；与腾讯 qfq/比值法语义一致）
        var exDates = new ArrayList<>(adjByExDate.keySet()); // 升序
        var out = new ArrayList<Factor>(rawBars.size());
        BigDecimal cumulative = BigDecimal.ONE;
        int idx = exDates.size() - 1;
        for (int i = rawBars.size() - 1; i >= 0; i--) {
            var b = rawBars.get(i);
            while (idx >= 0 && exDates.get(idx).isAfter(b.date())) {
                cumulative = cumulative.multiply(adjByExDate.get(exDates.get(idx)));
                idx--;
            }
            out.add(0, new Factor(b.date(), cumulative));
        }
        return out;
    }

    /** 事件系数：adj = (P_prev − div + 配股比例×配股价) / ((1 + 送转 + 配股比例) × P_prev)。 */
    private static BigDecimal eventCoefficient(CorporateEventStore.CorporateEvent e, BigDecimal prevClose) {
        BigDecimal numerator = prevClose.subtract(e.dividendPerShare())
            .add(e.allotmentRatio().multiply(e.allotmentPrice()));
        BigDecimal denominator = prevClose.multiply(
            BigDecimal.ONE.add(e.perShareBonus()).add(e.allotmentRatio()));
        return numerator.divide(denominator, 8, RoundingMode.HALF_UP);
    }

    private static BigDecimal prevCloseBefore(List<? extends KLineBar> bars, LocalDate exDate) {
        for (int i = bars.size() - 1; i >= 0; i--) {
            var b = bars.get(i);
            if (b.date().isBefore(exDate)) return b.close();
        }
        return null;
    }

    // ═══════════════════════════════════════════════════════════════
    // 因子生成（标准前复权比值法）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 从标准前复权序列与原始序列生成每日因子：factor(t) = qfq(t)/raw(t)。
     *
     * <p>分段台阶自动涵盖分红/送转/配股全部事件；输入需按日期对齐。
     * 纯函数，不读写存储。
     *
     * @param qfqBars 标准前复权日线（升序）
     * @param rawBars 原始日线（升序，与 qfq 日期对齐）
     * @return 每日因子（升序）；未对齐的日期跳过
     */
    public static List<Factor> factorsFromRatio(List<? extends KLineBar> qfqBars,
                                                List<? extends KLineBar> rawBars) {
        if (qfqBars == null || rawBars == null || qfqBars.isEmpty()) return List.of();
        var rawByDate = new java.util.HashMap<LocalDate, KLineBar>(rawBars.size());
        for (var b : rawBars) rawByDate.put(b.date(), b);
        var out = new ArrayList<Factor>(qfqBars.size());
        for (var q : qfqBars) {
            var r = rawByDate.get(q.date());
            if (r == null || r.close().signum() <= 0) continue;
            if (q.close().signum() <= 0) continue;
            out.add(new Factor(q.date(),
                q.close().divide(r.close(), 8, RoundingMode.HALF_UP)));
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════════
    // 复权计算
    // ═══════════════════════════════════════════════════════════════

    /** 事件系数合理域上限（送转/配股组合的极端理论值远低于此）。 */
    private static final BigDecimal EVENT_COEFF_MAX = new BigDecimal("2");

    /**
     * 原始日线 + 每日因子 → 复权价（仅 OHLC 缩放，volume/amount 保持原值）。
     *
     * <p>纯函数：raw × factor（仅 OHLC 缩放；volume/amount 保持原值 — 送转日
     * 原始量与复权量比因此可比，量比类指标按此口径理解），日期按因子表对齐；
     * 无因子日期的 bar 原样返回（降级），调用方注意混口径告警。
     *
     * <p><b>QFQ</b>（前复权，锚=最新）：v(t) = raw(t) × factor(t)，factor 本身即
     * qfq/raw 比值，直接相乘。
     * <b>HFQ</b>（后复权，锚=最早因子日 t0）：v(t) = raw(t) × factor(t) ÷ factor(t0)。
     * 旧实现把 QFQ 数值原样打 HFQ 标签返回 — 绝对价与真后复权差一个常数标量，
     * 全历史分析（STORAGE.md 声明的 HFQ 用途）拿到的价格是错的（审计 1.3）。
     *
     * @param rawBars 原始日线（升序）
     * @param factors 每日因子
     * @param adjust  目标口径（QFQ/HFQ）
     * @return 复权后的新 bar 列表（原列表不变）
     */
    public static List<KLineBar> applyFactors(List<? extends KLineBar> rawBars,
                                              List<Factor> factors, String adjust) {
        return applyFactors(rawBars, factors, adjust, null);
    }

    /**
     * 复权计算（PIT）：QFQ 且 asOf 非空时锚定 asOf —— raw(t) × factor(t) ÷ factor(asOf)
     * （factor(asOf) 取不晚于 asOf 的最近因子；t ≤ asOf；未来事件在分子/分母抵消，不污染历史）。
     * HFQ/NONE 与 asOf==null 保持旧语义。
     */
    public static List<KLineBar> applyFactors(List<? extends KLineBar> rawBars,
                                              List<Factor> factors, String adjust,
                                              LocalDate asOf) {
        if (rawBars == null || rawBars.isEmpty()) return List.copyOf(rawBars);
        if (adjust == null || KLineStore.ADJUST_NONE.equals(adjust)) return List.copyOf(rawBars);
        if (factors == null || factors.isEmpty()) {
            // 没有因子就不存在"可用的复权序列"；返回 raw 并打 QFQ 标签正是历史事故的根因。
            throw new IllegalStateException("复权因子缺失，无法计算 " + adjust + " 序列");
        }
        var factorByDate = new java.util.TreeMap<LocalDate, BigDecimal>();
        for (var f : factors) {
            if (f != null && f.factor() != null && f.factor().signum() > 0) {
                factorByDate.put(f.tradeDate(), f.factor());
            }
        }
        if (factorByDate.isEmpty()) {
            throw new IllegalStateException("复权因子全为非法值，无法计算 " + adjust + " 序列");
        }
        final boolean hfq = KLineStore.ADJUST_HFQ.equals(adjust);
        final boolean qfqAsOf = !hfq && asOf != null;
        final BigDecimal anchor;
        if (hfq) {
            anchor = factorByDate.firstEntry().getValue();
        } else if (qfqAsOf) {
            var floorAnchor = factorByDate.floorEntry(asOf);
            if (floorAnchor == null) {
                throw new IllegalStateException("复权因子表未覆盖锚定日 " + asOf
                    + "（首个因子日 " + factorByDate.firstKey() + "）");
            }
            anchor = floorAnchor.getValue();
        } else {
            anchor = BigDecimal.ONE;
        }
        var out = new ArrayList<KLineBar>(rawBars.size());
        int filled = 0;
        for (var b : rawBars) {
            if (qfqAsOf && b.date().isAfter(asOf)) continue;
            BigDecimal f = factorByDate.get(b.date());
            if (f == null) {
                // 因子表缺日（采集缺口）：用最近已知因子补齐；若连前置因子都没有，
                // 说明因子表未覆盖该段，不能拿之后的因子倒推 —— 直接失败。
                var floor = factorByDate.floorEntry(b.date());
                if (floor == null) {
                    throw new IllegalStateException("复权因子表未覆盖 " + b.date()
                        + "（首个因子日 " + factorByDate.firstKey() + "）");
                }
                f = floor.getValue();
                filled++;
            }
            BigDecimal open, high, low, close;
            if (qfqAsOf) {
                open = scale(b.open().multiply(f).divide(anchor, 12, RoundingMode.HALF_UP));
                high = scale(b.high().multiply(f).divide(anchor, 12, RoundingMode.HALF_UP));
                low = scale(b.low().multiply(f).divide(anchor, 12, RoundingMode.HALF_UP));
                close = scale(b.close().multiply(f).divide(anchor, 12, RoundingMode.HALF_UP));
            } else {
                BigDecimal g = hfq ? f.divide(anchor, 12, RoundingMode.HALF_UP) : f;
                open = scale(b.open().multiply(g));
                high = scale(b.high().multiply(g));
                low = scale(b.low().multiply(g));
                close = scale(b.close().multiply(g));
            }
            out.add(new KLineStore.Bar(b.date(), open, high, low, close,
                b.volume(), b.amount(), adjust));
        }
        if (filled > 0) {
            LOG.warn("复权因子缺日 {} 根（{}），已按最近已知因子补齐", filled, adjust);
        }
        return out;
    }

    private static BigDecimal scale(BigDecimal v) {
        return v.setScale(4, RoundingMode.HALF_UP);
    }
}
