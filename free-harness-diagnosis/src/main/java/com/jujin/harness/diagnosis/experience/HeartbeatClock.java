package com.jujin.harness.diagnosis.experience;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;

/**
 * 心跳节拍时钟 — 四相判定（agent-autonomy-design §7.2），纯函数可测。
 *
 * <p>调度器只当 5 分钟闹钟；<b>节拍表在这里</b>（与触发机制分离——换调度框架不动决策）：
 * <pre>
 *   交易日  [08:30, 09:30)  PRE_MARKET   每日一次
 *           [09:30, 15:00)  INTRADAY     每 intervalMinutes 一次（缺省 30）
 *           [15:30, 16:30)  POST_MARKET  每日一次
 *   非交易日 [09:00, 17:00)  IDLE_DAY     每日一次（数据自愈类轻巡检）
 * </pre>
 * 相位互斥按窗口先后判定（15:30 后是盘后不是盘中）。
 */
public final class HeartbeatClock {

    public enum Phase { PRE_MARKET, INTRADAY, POST_MARKET, IDLE_DAY }

    /** 节拍判定结果。fire=false 时 reason 说明为何不触发（非窗口/当日已触发/间隔未到）。 */
    public record Decision(Phase phase, boolean fire, String reason) {
        public static final Decision SILENT = new Decision(null, false, "非节拍窗口");
    }

    public static final int DEFAULT_INTERVAL_MINUTES = 30;

    private final int intervalMinutes;

    public HeartbeatClock() {
        this(DEFAULT_INTERVAL_MINUTES);
    }

    public HeartbeatClock(int intervalMinutes) {
        this.intervalMinutes = intervalMinutes > 0 ? intervalMinutes : DEFAULT_INTERVAL_MINUTES;
    }

    /**
     * @param lastPreMarket/lastIntraday/lastPostMarket/lastIdle 各相上次触发时刻
     *        （null = 本进程从未触发；跨重启由状态文件回填）
     */
    /**
     * 纯时间 → 相位（不含 freshness 判定）。null = 所有节拍窗口之外。
     * 手动触发与观测面共用同一份窗口定义。
     */
    public static Phase phaseOf(ZonedDateTime now) {
        LocalTime t = now.toLocalTime();
        if (TradingCalendar.isTradingDay(now.toLocalDate(), Market.CN)) {
            if (!t.isBefore(LocalTime.of(15, 30)) && t.isBefore(LocalTime.of(16, 30)))
                return Phase.POST_MARKET;
            if (!t.isBefore(LocalTime.of(9, 30)) && t.isBefore(LocalTime.of(15, 0)))
                return Phase.INTRADAY;
            if (!t.isBefore(LocalTime.of(8, 30)) && t.isBefore(LocalTime.of(9, 30)))
                return Phase.PRE_MARKET;
            return null;   // 开盘前/午休边缘/收盘后窗口外
        }
        if (!t.isBefore(LocalTime.of(9, 0)) && t.isBefore(LocalTime.of(17, 0)))
            return Phase.IDLE_DAY;
        return null;
    }

    public Decision decide(ZonedDateTime now, ZonedDateTime lastPreMarket,
                           ZonedDateTime lastIntraday, ZonedDateTime lastPostMarket,
                           ZonedDateTime lastIdle) {
        Phase phase = phaseOf(now);
        if (phase == null) return Decision.SILENT;
        LocalDate today = now.toLocalDate();
        boolean fresh = switch (phase) {
            case POST_MARKET -> lastPostMarket == null
                || !lastPostMarket.toLocalDate().equals(today);
            case PRE_MARKET -> lastPreMarket == null
                || !lastPreMarket.toLocalDate().equals(today);
            case IDLE_DAY -> lastIdle == null || !lastIdle.toLocalDate().equals(today);
            case INTRADAY -> lastIntraday == null
                || Duration.between(lastIntraday, now).toMinutes() >= intervalMinutes;
        };
        String reason = switch (phase) {
            case POST_MARKET -> fresh ? "盘后节拍" : "盘后今日已触发";
            case PRE_MARKET -> fresh ? "盘前节拍" : "盘前今日已触发";
            case IDLE_DAY -> fresh ? "非交易日轻巡检" : "非交易日今日已巡检";
            case INTRADAY -> fresh
                ? "盘中节拍（间隔 " + intervalMinutes + " 分钟）"
                : "盘中间隔未到（距上次触发不足 " + intervalMinutes + " 分钟）";
        };
        return new Decision(phase, fresh, reason);
    }
}
