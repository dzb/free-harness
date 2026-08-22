package com.jujin.agent.data.db;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 复权因子事件存储 — 分红/送转/配股事件流 + 本地复权价计算。
 *
 * <p><b>口径自控</b>：日线存原始价（adjust=NONE），本表保存除权除息事件
 * （主源 = hithink corporate-actions 官方事件流），读取时按需计算前复权/后复权，
 * 不再依赖源的 qfq 行为。详见 {@code docs/data-layer-v2.md} §4。
 *
 * <p>复权算法（标准除权参考价法，无配股时退化为现金分红+送转）：
 * <pre>
 *   除权参考价 P' = (P_prev − 每股现金分红 + 配股比例 × 配股价) / (1 + 送转比例 + 配股比例)
 *   事件系数 adj_i = P' / P_prev          (P_prev = 除权日前一交易日收盘)
 *   前复权 qfq(t)  = raw(t) × ∏_{ex_date_i > t} adj_i     (以最新价为锚)
 *   后复权 hfq(t)  = raw(t) / ∏_{ex_date_i ≤ t} adj_i     (以上市首日为锚)
 * </pre>
 */
public final class AdjustmentFactorStore {

    private static final Logger LOG = LoggerFactory.getLogger(AdjustmentFactorStore.class);

    private static final String TABLE = "adjustment_factors";

    private static final String DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE + " (\n"
        + "    market             CHAR(2)       NOT NULL,\n"
        + "    code               CHAR(6)       NOT NULL,\n"
        + "    ex_date            DATE          NOT NULL,\n"
        + "    dividend_per_share DECIMAL(12,4),  -- 每股现金分红（税前，原始货币）\n"
        + "    per_share_bonus    DECIMAL(12,4),  -- 每股送转比例（0.1 = 10 送 1）\n"
        + "    allotment_ratio    DECIMAL(12,4),  -- 配股比例\n"
        + "    allotment_price    DECIMAL(12,4),  -- 配股价（原始货币）\n"
        + "    PRIMARY KEY (market, code, ex_date)\n"
        + ")";

    private final Database db;

    public AdjustmentFactorStore(Database db) {
        this.db = db;
        db.execute(DDL);
    }

    /** 单条除权除息事件。 */
    public record FactorEvent(LocalDate exDate, BigDecimal dividendPerShare,
                              BigDecimal perShareBonus, BigDecimal allotmentRatio,
                              BigDecimal allotmentPrice) {}

    /**
     * 同步单股事件流（幂等 MERGE，主源 hithink corporate-actions）。
     *
     * @return 本次写入/更新的行数
     */
    public int upsert(String code, Market market, List<FactorEvent> events) {
        if (events == null || events.isEmpty()) return 0;
        int n = 0;
        for (var e : events) {
            db.execute("MERGE INTO " + TABLE
                + " (market, code, ex_date, dividend_per_share, per_share_bonus,"
                + "  allotment_ratio, allotment_price)"
                + " KEY (market, code, ex_date)"
                + " VALUES (:m, :c, :d, :div, :bonus, :allo, :ap)",
                market.name(), code, e.exDate(),
                e.dividendPerShare() != null ? e.dividendPerShare() : BigDecimal.ZERO,
                e.perShareBonus() != null ? e.perShareBonus() : BigDecimal.ZERO,
                e.allotmentRatio() != null ? e.allotmentRatio() : BigDecimal.ZERO,
                e.allotmentPrice() != null ? e.allotmentPrice() : BigDecimal.ZERO);
            n++;
        }
        return n;
    }

    /** 查询单股事件（ex_date 升序）。 */
    public List<FactorEvent> events(String code, Market market) {
        var rows = db.query("SELECT ex_date, dividend_per_share, per_share_bonus,"
                + " allotment_ratio, allotment_price FROM " + TABLE
                + " WHERE market = :m AND code = :c ORDER BY ex_date",
            market.name(), code).list(Row.class);
        var out = new ArrayList<FactorEvent>(rows.size());
        for (var r : rows) {
            out.add(new FactorEvent(r.date("ex_date"), r.decimal("dividend_per_share"),
                r.decimal("per_share_bonus"), r.decimal("allotment_ratio"),
                r.decimal("allotment_price")));
        }
        return out;
    }

    public boolean hasEvents(String code, Market market) {
        return !events(code, market).isEmpty();
    }

    /** 单股事件数（观测用）。 */
    public int count(String code, Market market) {
        var row = db.query("SELECT COUNT(*) c FROM " + TABLE
            + " WHERE market = :m AND code = :c", market.name(), code).one(Row.class);
        return row.isPresent() && row.get().integer("c") != null ? row.get().integer("c") : 0;
    }

    // ═══════════════════════════════════════════════════════════════
    // 复权计算
    // ═══════════════════════════════════════════════════════════════

    /**
     * 原始日线 + 事件流 → 前复权（QFQ，以最新交易日为锚）。
     *
     * <p>纯函数：不读写存储，输入 raw bars（升序）+ 事件（升序）。
     * qfq(t) = raw(t) × ∏_{ex_date_i > t} adj_i — 除权日之前的历史价压缩，
     * 使除权跳空被抹平（d5 复权价 = d6 raw 价），最新交易日价格不变。
     *
     * @param rawBars 原始日线（升序，调整字段可为 NONE）
     * @param events  事件流（升序）；null/空返回原 bars
     * @return 复权后的新 bar 列表（原列表不变）
     */
    public static List<KLineBar> toForwardAdjusted(List<? extends KLineBar> rawBars,
                                                   List<FactorEvent> events) {
        if (rawBars == null || rawBars.isEmpty()) return List.copyOf(rawBars);
        if (events == null || events.isEmpty()) return List.copyOf(rawBars);
        var adjByExDate = computeCoefficients(rawBars, events);
        if (adjByExDate.isEmpty()) return List.copyOf(rawBars);

        // 后缀累积：从最新 bar 往回，把 ex_date 晚于 bar.date 的事件系数乘进去
        var exDates = new ArrayList<>(adjByExDate.keySet()); // 升序
        var out = new ArrayList<KLineBar>(rawBars.size());
        BigDecimal cumulative = BigDecimal.ONE;
        int idx = exDates.size() - 1;
        for (int i = rawBars.size() - 1; i >= 0; i--) {
            var b = rawBars.get(i);
            while (idx >= 0 && exDates.get(idx).isAfter(b.date())) {
                cumulative = cumulative.multiply(adjByExDate.get(exDates.get(idx)));
                idx--;
            }
            out.add(0, adjustedBar(b, cumulative, KlineStore.ADJUST_QFQ));
        }
        return out;
    }

    /**
     * 原始日线 + 事件流 → 后复权（HFQ，以上市首日为锚）。
     *
     * <p>hfq(t) = raw(t) / ∏_{ex_date_i ≤ t} adj_i — 除权日及之后的价格放大，
     * 使除权跳空被补回（hfq 除权日 = 除权前价格），首日价格不变。
     * 当前无消费方，作为对称能力提供。
     */
    public static List<KLineBar> toBackwardAdjusted(List<? extends KLineBar> rawBars,
                                                    List<FactorEvent> events) {
        if (rawBars == null || rawBars.isEmpty()) return List.copyOf(rawBars);
        if (events == null || events.isEmpty()) return List.copyOf(rawBars);
        var adjByExDate = computeCoefficients(rawBars, events);
        if (adjByExDate.isEmpty()) return List.copyOf(rawBars);

        // 前缀累积：从最早 bar 往后，把 ex_date ≤ bar.date 的事件系数除进去
        var exDates = new ArrayList<>(adjByExDate.keySet()); // 升序
        var out = new ArrayList<KLineBar>(rawBars.size());
        BigDecimal cumulative = BigDecimal.ONE;
        int idx = 0;
        for (var b : rawBars) {
            while (idx < exDates.size() && !exDates.get(idx).isAfter(b.date())) {
                cumulative = cumulative.divide(adjByExDate.get(exDates.get(idx)),
                    8, RoundingMode.HALF_UP);
                idx++;
            }
            out.add(adjustedBar(b, cumulative, KlineStore.ADJUST_HFQ));
        }
        return out;
    }

    /** 计算每个事件的系数：adj = (P_prev − div + 配股比例×配股价) / ((1 + bonus + 配股比例) × P_prev)。 */
    private static java.util.Map<LocalDate, BigDecimal> computeCoefficients(
            List<? extends KLineBar> rawBars, List<FactorEvent> events) {
        var adjByExDate = new java.util.LinkedHashMap<LocalDate, BigDecimal>();
        for (var e : events) {
            BigDecimal prevClose = prevCloseBefore(rawBars, e.exDate());
            if (prevClose == null || prevClose.signum() <= 0) {
                LOG.debug("Factor event {} skipped: no raw close before ex_date", e.exDate());
                continue;
            }
            adjByExDate.put(e.exDate(), eventCoefficient(e, prevClose));
        }
        return adjByExDate;
    }

    /** 事件系数：adj = (P_prev − div + 配股比例×配股价) / ((1 + bonus + 配股比例) × P_prev)。 */
    private static BigDecimal eventCoefficient(FactorEvent e, BigDecimal prevClose) {
        BigDecimal div = e.dividendPerShare() != null ? e.dividendPerShare() : BigDecimal.ZERO;
        BigDecimal bonus = e.perShareBonus() != null ? e.perShareBonus() : BigDecimal.ZERO;
        BigDecimal alloRatio = e.allotmentRatio() != null ? e.allotmentRatio() : BigDecimal.ZERO;
        BigDecimal alloPrice = e.allotmentPrice() != null ? e.allotmentPrice() : BigDecimal.ZERO;
        BigDecimal numerator = prevClose.subtract(div).add(alloRatio.multiply(alloPrice));
        BigDecimal denominator = prevClose.multiply(
            BigDecimal.ONE.add(bonus).add(alloRatio));
        return numerator.divide(denominator, 8, RoundingMode.HALF_UP);
    }

    private static BigDecimal prevCloseBefore(List<? extends KLineBar> bars, LocalDate exDate) {
        for (int i = bars.size() - 1; i >= 0; i--) {
            var b = bars.get(i);
            if (b.date().isBefore(exDate)) return b.close();
        }
        return null;
    }

    private static KLineBar adjustedBar(KLineBar b, BigDecimal factor, String adjust) {
        return new KlineStore.Bar(b.date(),
            scale(b.open().multiply(factor)), scale(b.high().multiply(factor)),
            scale(b.low().multiply(factor)), scale(b.close().multiply(factor)),
            b.volume(), b.amount(), adjust);
    }

    private static BigDecimal scale(BigDecimal v) {
        return v.setScale(4, RoundingMode.HALF_UP);
    }
}
