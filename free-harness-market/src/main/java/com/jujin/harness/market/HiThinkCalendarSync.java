package com.jujin.harness.market;

import com.jujin.harness.market.client.HiThinkClient;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.LocalDate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 启动时用同花顺官方交易日历同步 {@link TradingCalendar} 的 CN 休市覆盖层。
 *
 * <p>官方日历窗口为近一年；同步失败（无 Key/网络/限流）只告警不阻断，
 * 静态节假日表（2022-2027）继续兜底。
 */
public final class HiThinkCalendarSync implements RuntimeHook {

    private static final Logger LOG = LoggerFactory.getLogger(HiThinkCalendarSync.class);

    private final HiThinkClient client;

    @Inject
    public HiThinkCalendarSync(HiThinkClient client) {
        this.client = client;
    }

    @Override
    public void start(Container container) {
        syncQuietly();
    }

    /**
     * 幂等同步官方交易日历到 CN 覆盖层（全量替换语义）。
     * 启动跑一次；SchedulerModule pre_market 每日再跑 — 常驻数周后
     * "未来交易日"不再只剩静态表（审计 3.5/19）。
     *
     * @return 应用的覆盖条目数；-1 = 源不可用（保留现覆盖层）
     */
    public int syncQuietly() {
        if (!client.enabled()) {
            LOG.info("HiThinkCalendarSync: hithink disabled (no API key) — static CN holiday table in effect");
            return -1;
        }
        try {
            var days = client.tradingDays();
            if (days.isEmpty()) {
                LOG.warn("HiThinkCalendarSync: official calendar returned empty — keeping current overlay");
                return -1;
            }
            LocalDate now = com.jujin.harness.market.TimeUtils.nowCn();
            // 窗口可宽报 — syncCnTradingDays 会把实际生效区间钳到官方日历覆盖内,
            // 官方源若含未来交易日则自动吃到, 不含则绝不误标未来休市。
            int applied = TradingCalendar.replaceCnOverlay(days, now.minusYears(1), now.plusYears(1));
            LOG.info("HiThinkCalendarSync: {} official trading days ({}..{}), {} overlay entries",
                days.size(), days.get(0), days.get(days.size() - 1), applied);
            return applied;
        } catch (Exception e) {
            LOG.warn("HiThinkCalendarSync: sync failed ({}) — keeping current overlay", e.getMessage());
            return -1;
        }
    }
}
