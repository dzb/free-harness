package com.jujin.harness.data.db;

import com.jujin.harness.data.indicator.TechnicalSummary;
import com.jujin.harness.data.Market;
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
     * 从日线派生并写入周线/月线（幂等 MERGE）。支持 CN/US/HK —
     * 周/月线一律由日线推算（单一真源 = 日线），无市场差异。
     *
     * <p>口径跟随该股日线实际口径（最新一根的 adjust，NONE/QFQ 一致标记），
     * 避免"任一 QFQ 行即整体标 QFQ"误标。
     *
     * @return 成功写入的周期数（0-2）；日线不足 20 根或失败返回 0
     */
    public static int derive(KlineStore store, String code, Market market, LocalDate from, LocalDate to) {
        int written = 0;
        try {
            var daily = store.query(code, market, KlineStore.Period.DAILY, from, to);
            if (daily == null || daily.size() < 20) return 0;
            // 口径跟随该股日线实际口径（最新一根的 adjust），避免"任一 QFQ 行即整体标 QFQ"误标
            String adjust = daily.get(daily.size() - 1).adjust();
            if (adjust == null) {
                adjust = store.hasAdjust(code, market, KlineStore.Period.DAILY, KlineStore.ADJUST_QFQ)
                    ? KlineStore.ADJUST_QFQ : KlineStore.ADJUST_NONE;
            }
            var w = TechnicalSummary.computeWeekly(daily);
            if (w != null && !w.bars().isEmpty()) {
                store.upsert(w.bars(), code, market, KlineStore.Period.WEEKLY, adjust);
                written++;
            }
            var m = TechnicalSummary.computeMonthly(daily);
            if (m != null && !m.bars().isEmpty()) {
                store.upsert(m.bars(), code, market, KlineStore.Period.MONTHLY, adjust);
                written++;
            }
        } catch (Exception ignored) {
            // best-effort — 周/月线是派生数据，失败不影响日线采集
        }
        return written;
    }
}
