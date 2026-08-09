package com.jujin.agent.data.db;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.indicator.TechnicalSummary;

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
     * 从日线派生并写入周线/月线（幂等 MERGE）。
     *
     * @return 成功写入的周期数（0-2）；日线不足 20 根或失败返回 0
     */
    public static int derive(KlineStore store, String code, LocalDate from, LocalDate to) {
        int written = 0;
        try {
            var daily = store.query(code, Market.CN, KlineStore.Period.DAILY, from, to);
            if (daily == null || daily.size() < 20) return 0;
            var w = TechnicalSummary.computeWeekly(daily);
            if (w != null && !w.bars().isEmpty()) {
                store.upsert(w.bars(), code, Market.CN, KlineStore.Period.WEEKLY);
                written++;
            }
            var m = TechnicalSummary.computeMonthly(daily);
            if (m != null && !m.bars().isEmpty()) {
                store.upsert(m.bars(), code, Market.CN, KlineStore.Period.MONTHLY);
                written++;
            }
        } catch (Exception ignored) {
            // best-effort — 周/月线是派生数据，失败不影响日线采集
        }
        return written;
    }
}
