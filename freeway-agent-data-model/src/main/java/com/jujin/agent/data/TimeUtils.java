package com.jujin.agent.data;

import java.time.LocalTime;

/** Shared time calculation utilities. */
public final class TimeUtils {

    private TimeUtils() {}

    /** Minutes until the given time today, wrapping to next day if already past. */
    public static long minutesUntil(LocalTime target) {
        LocalTime now = LocalTime.now();
        long mins = (target.toSecondOfDay() / 60) - (now.toSecondOfDay() / 60);
        return mins <= 0 ? mins + 24 * 60 : mins;
    }

    public static long minutesUntil(int hour, int minute) {
        return minutesUntil(LocalTime.of(hour, minute));
    }
}
