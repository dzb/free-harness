package com.jujin.harness.app.scheduler;

import com.jujin.harness.market.TimeUtils;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 墙钟判定（2026-11-23 休眠事故回归钉）：
 * 旧 {@code schedule(delay)} 依赖 nanoTime，休眠期间不走 → 醒来后当天任务整体迟到。
 * 现在由 {@code shouldRunNow} 用 CN 墙钟判断「今天过点且今天没跑」。
 */
class SchedulerPlanTest {

    private static final LocalDateTime NOV23_1830 = LocalDateTime.of(2026, 11, 23, 18, 30);

    private static long epochOf(LocalDateTime cn) {
        return cn.atZone(TimeUtils.CN_ZONE).toInstant().toEpochMilli();
    }

    // ── shouldRunNow ────────────────────────────────────────

    @Test
    void beforeTargetNeverRuns() {
        assertFalse(SchedulerPlan.shouldRunNow(
            LocalDateTime.of(2026, 11, 23, 14, 59), 15, 30, 0L));
    }

    @Test
    void afterTargetRunsWhenNeverRun() {
        assertTrue(SchedulerPlan.shouldRunNow(NOV23_1830, 15, 30, 0L));
        // 正好到点也算到点（不等到 15:31）
        assertTrue(SchedulerPlan.shouldRunNow(
            LocalDateTime.of(2026, 11, 23, 15, 30), 15, 30, 0L));
    }

    @Test
    void afterTargetDoesNotRerunWhenRanToday() {
        long ranAt1531 = epochOf(LocalDateTime.of(2026, 11, 23, 15, 31));
        assertFalse(SchedulerPlan.shouldRunNow(NOV23_1830, 15, 30, ranAt1531));
    }

    @Test
    void yesterdayRunDoesNotCountForToday() {
        // 事故核心：昨天 15:31 跑过，今天 15:30 必须再跑
        long yesterday = epochOf(LocalDateTime.of(2026, 11, 22, 15, 31));
        assertTrue(SchedulerPlan.shouldRunNow(NOV23_1830, 15, 30, yesterday));
    }

    @Test
    void ranTodayIsJudgedByCnDateAcrossMidnight() {
        // CN 2026-11-24 00:10 = UTC 2026-11-23 16:10 —— 必须算"24 号跑过"
        long cnAfterMidnight = epochOf(LocalDateTime.of(2026, 11, 24, 0, 10));
        assertTrue(SchedulerPlan.ranToday(cnAfterMidnight, LocalDate.of(2026, 11, 24)));
        assertFalse(SchedulerPlan.ranToday(cnAfterMidnight, LocalDate.of(2026, 11, 23)));
    }

    @Test
    void midnightBoundaryKeepsDailyTaskOncePerCnDay() {
        // 23:59 跑过 → 00:05 不算过点、也不重跑；跨到下一个 04:00 之后才重新到期
        long ranAt2359 = epochOf(LocalDateTime.of(2026, 11, 23, 23, 59));
        var justAfterMidnight = LocalDateTime.of(2026, 11, 24, 0, 5);
        assertFalse(SchedulerPlan.shouldRunNow(justAfterMidnight, 4, 0, ranAt2359),
            "04:00 还没到点");
        assertTrue(SchedulerPlan.shouldRunNow(
            LocalDateTime.of(2026, 11, 24, 4, 1), 4, 0, ranAt2359),
            "新的一天过点后应再跑");
    }

    @Test
    void clockRollbackDoesNotRerunSameDay() {
        // NTP 把墙钟从 21:00 拨回 20:40：lastRunAt 仍是"今天"，不得重复执行
        long ranAt2100 = epochOf(LocalDateTime.of(2026, 11, 23, 21, 0));
        assertFalse(SchedulerPlan.shouldRunNow(
            LocalDateTime.of(2026, 11, 23, 20, 40), 20, 30, ranAt2100));
    }

    // ── dueTasks：启动/唤醒补跑顺序 ─────────────────────────

    @Test
    void launchAfterCloseCatchesUpAllTasksInTimeOrder() {
        // 20:45 启动/唤醒：七个任务全部错过，按时刻顺序补
        var due = SchedulerPlan.dueTasks(LocalDateTime.of(2026, 11, 23, 20, 45), n -> 0L);
        assertEquals(List.of("cleanup", "auto_reflect", "invalidation_check", "pre_market",
            "data_collect", "auto_diag", "batch_score"), due);
    }

    @Test
    void launchAt2000SkipsNotYetDueBatchScore() {
        var due = SchedulerPlan.dueTasks(LocalDateTime.of(2026, 11, 23, 20, 0), n -> 0L);
        assertEquals(List.of("cleanup", "auto_reflect", "invalidation_check", "pre_market",
            "data_collect", "auto_diag"), due, "batch_score 20:30 还没到点");
    }

    @Test
    void launchBeforeDawnRunsNothing() {
        assertTrue(SchedulerPlan.dueTasks(LocalDateTime.of(2026, 11, 23, 3, 0), n -> 0L).isEmpty());
    }

    @Test
    void alreadyRunTasksAreExcludedButOrderIsPreserved() {
        long today15 = epochOf(LocalDateTime.of(2026, 11, 23, 15, 31));
        long yesterday = epochOf(LocalDateTime.of(2026, 11, 22, 4, 0));
        var due = SchedulerPlan.dueTasks(LocalDateTime.of(2026, 11, 23, 20, 45), name -> switch (name) {
            case "data_collect" -> today15;     // 今天跑过 → 排除
            case "cleanup" -> yesterday;        // 昨天跑过 → 今天应补
            default -> 0L;
        });
        assertEquals(List.of("cleanup", "auto_reflect", "invalidation_check", "pre_market",
            "auto_diag", "batch_score"), due);
    }

    // ── statusLine 文案 ────────────────────────────────────

    @Test
    void statusLineFormatsPendingAndDone() {
        long ranToday = epochOf(LocalDateTime.of(2026, 11, 23, 15, 31));

        assertEquals("ok @15:31 · next 15:30 (明天 · 今天已跑)",
            SchedulerPlan.statusLine("ok @15:31", NOV23_1830, LocalTime.of(15, 30), ranToday, false));
        assertEquals("未运行 · next 17:00 (今天待补跑)",
            SchedulerPlan.statusLine(null, NOV23_1830, LocalTime.of(17, 0), 0L, false));
        assertEquals("未运行 · next 20:30 (今天)",
            SchedulerPlan.statusLine(null, NOV23_1830, LocalTime.of(20, 30), 0L, false));
        assertEquals("error: 源限流 · next 15:30 (今天待补跑)",
            SchedulerPlan.statusLine("error: 源限流", NOV23_1830, LocalTime.of(15, 30), 0L, false));
    }

    @Test
    void statusLineMarksQueuedAndRunning() {
        assertTrue(SchedulerPlan.statusLine("queued @17:00", NOV23_1830,
            LocalTime.of(17, 0), 0L, true).startsWith("排队中 · "));
        assertTrue(SchedulerPlan.statusLine("ok @15:31", NOV23_1830,
            LocalTime.of(15, 30), 0L, true).startsWith("运行中 · "));
    }
}
