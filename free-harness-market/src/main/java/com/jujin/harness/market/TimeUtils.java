package com.jujin.harness.market;

import java.time.LocalTime;

/** Shared time calculation utilities. */
public final class TimeUtils {

    /** CN 市场锚定时区 — 主机时区非 UTC+8 时裸 LocalDate.now() 会错位交易日/采集窗口（审计 3.4）。 */
    public static final java.time.ZoneId CN_ZONE = java.time.ZoneId.of("Asia/Shanghai");

    /** 今天的 CN 交易日语义日期。 */
    public static java.time.LocalDate nowCn() {
        return java.time.LocalDate.now(CN_ZONE);
    }

    /** 当前 CN 时区时刻（会话/报告时间戳——全平台统一 CN 口径，审计 2026-11-18-R2 A7）。 */
    public static java.time.LocalDateTime nowCnDateTime() {
        return java.time.LocalDateTime.now(CN_ZONE);
    }

    private TimeUtils() {}

    /** Minutes until the given time today, wrapping to next day if already past（CN 时区锚定）。 */
    public static long minutesUntil(LocalTime target) {
        LocalTime now = LocalTime.now(CN_ZONE);
        long mins = (target.toSecondOfDay() / 60) - (now.toSecondOfDay() / 60);
        return mins <= 0 ? mins + 24 * 60 : mins;
    }

    public static long minutesUntil(int hour, int minute) {
        return minutesUntil(LocalTime.of(hour, minute));
    }
}
