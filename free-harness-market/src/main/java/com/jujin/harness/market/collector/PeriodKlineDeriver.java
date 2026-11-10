package com.jujin.harness.market.collector;

import com.jujin.harness.market.store.KlineStore;

import com.jujin.harness.market.indicator.TechnicalSummary;
import com.jujin.harness.market.Market;
import java.time.LocalDate;

/**
 * 周/月线派生工具 — 统一从日线投影周/月线（单一真源 = 日线）。
 *
 * <p>修复历史双源问题：此前 kline_weekly/monthly 由 Mootdx 真周期接口与
 * 日线派生两条路径写入同一张表，口径与深度不一致。现在周/月线
 * 100% 由日线派生，消费方口径与日线严格一致。
 *
 * <p>调用方：{@code DataCollector}（增量，近 {@value #INCREMENTAL_WINDOW_DAYS} 日窗口）
 * 与 {@code DataBackfillService}（全量，自最早日线起）。
 */
public final class PeriodKlineDeriver {

    private PeriodKlineDeriver() {}

    /** 增量派生窗口：400 个自然日 ≈ 57 周，覆盖最近一年周/月线。 */
    public static final int INCREMENTAL_WINDOW_DAYS = 400;

    /**
     * 从日线派生并写入周线/月线（幂等 MERGE）。CN 市场便捷入口。
     *
     * @see #derive(KlineStore, String, Market, LocalDate, LocalDate)
     */
    public static int derive(KlineStore store, String code, LocalDate from, LocalDate to) {
        return derive(store, code, Market.CN, from, to);
    }

    /**
     * 从日线派生并写入周线/月线（范围删旧 + 重写，幂等）。A 股单市场 —
     * 周/月线一律由日线推算（单一真源 = 日线），无市场差异。
     *
     * <p>窗口起点回补到所在周 Monday / 所在月 1 号，保证边界周期完整
     * （否则中段切入会把完整周期覆盖成残 bar）；写入前删除窗口内旧派生 bar
     * （否则跨周未收盘 bar 以逐日漂移的键残留为幻影行）。
     *
     * <p>口径跟随该股日线实际口径（最新一根的 adjust，NONE/QFQ 一致标记），
     * 避免"任一 QFQ 行即整体标 QFQ"误标。
     *
     * @return 成功写入的周期数（0-2）；日线不足 20 根或失败返回 0
     */
    public static int derive(KlineStore store, String code, Market market, LocalDate from, LocalDate to) {
        int written = 0;
        try {
            var weeklyFrom = from.minusDays(from.getDayOfWeek().getValue() - 1L);
            var monthlyFrom = from.withDayOfMonth(1);
            var dailyFrom = weeklyFrom.isBefore(monthlyFrom) ? weeklyFrom : monthlyFrom;
            var daily = store.query(code, market, KlineStore.Period.DAILY, dailyFrom, to);
            if (daily == null || daily.size() < 20) return 0;
            // 口径跟随该股日线实际口径（最新一根的 adjust），避免"任一 QFQ 行即整体标 QFQ"误标
            String adjust = daily.get(daily.size() - 1).adjust();
            if (adjust == null) {
                adjust = store.hasAdjust(code, market, KlineStore.Period.DAILY, KlineStore.ADJUST_QFQ)
                    ? KlineStore.ADJUST_QFQ : KlineStore.ADJUST_NONE;
            }
            // 各周期只聚合自己归位窗口内的日线 — 周一回补不得把上月尾部日子混进月桶（反之亦然）
            var w = TechnicalSummary.computeWeekly(sliceFrom(daily, weeklyFrom));
            if (w != null && !w.bars().isEmpty()) {
                store.replaceRange(w.bars(), code, market, KlineStore.Period.WEEKLY, adjust, weeklyFrom, to);
                written++;
            }
            var m = TechnicalSummary.computeMonthly(sliceFrom(daily, monthlyFrom));
            if (m != null && !m.bars().isEmpty()) {
                store.replaceRange(m.bars(), code, market, KlineStore.Period.MONTHLY, adjust, monthlyFrom, to);
                written++;
            }
        } catch (Exception ignored) {
            // best-effort — 周/月线是派生数据，失败不影响日线采集
        }
        return written;
    }

    /** 日期升序列表中截取 date 及其后的子列表。 */
    private static java.util.List<com.jujin.harness.market.KLineBar> sliceFrom(
        java.util.List<com.jujin.harness.market.KLineBar> bars, LocalDate date) {
        int i = 0;
        while (i < bars.size() && bars.get(i).date().isBefore(date)) i++;
        return bars.subList(i, bars.size());
    }
}
