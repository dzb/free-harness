package com.jujin.harness.data;

import com.jujin.harness.data.client.HiThinkClient;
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
        if (!client.enabled()) {
            LOG.info("HiThinkCalendarSync: hithink disabled (no API key) — static CN holiday table in effect");
            return;
        }
        try {
            var days = client.tradingDays();
            if (days.isEmpty()) {
                LOG.warn("HiThinkCalendarSync: official calendar returned empty — keeping static table");
                return;
            }
            LocalDate to = LocalDate.now();
            int added = TradingCalendar.syncCnTradingDays(days, to.minusYears(1), to);
            LOG.info("HiThinkCalendarSync: {} official trading days ({}..{}), {} extra holidays applied",
                days.size(), days.get(0), days.get(days.size() - 1), added);
        } catch (Exception e) {
            LOG.warn("HiThinkCalendarSync: sync failed ({}) — static CN holiday table in effect", e.getMessage());
        }
    }
}
