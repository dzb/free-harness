package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** TUI 状态行：在线/离线、审批/排队/插话摘要、会话缩写。 */
class TuiStatusLineTest {

    @Test
    void onlineStatusShowsAccountSessionAndEmptyCounts() {
        var line = TuiStatusLine.render(new TuiStatusLine.Snapshot(
            true, "local", "sess_abcdef123456", false, 0, 0, 0, "", 0));
        assertTrue(line.startsWith("● local · 会话 sess_abcdef123456"), line);
        assertTrue(line.contains("待审批 0"), line);
        assertTrue(line.contains("排队 0"), line);
        assertTrue(line.endsWith("/help"), line);
    }

    @Test
    void pendingApprovalQueueAndSteerAreSummarized() {
        var line = TuiStatusLine.render(new TuiStatusLine.Snapshot(
            true, "A", "sess_1234", true, 2, 1, 3, "running", 0));
        assertTrue(line.contains("运行中"), line);
        assertTrue(line.contains("待审批 2"), line);
        assertTrue(line.contains("排队 1（执行中）"), line);
        assertTrue(line.contains("插话 3"), line);
    }

    @Test
    void offlineAndUnbornSessionAreExplicit() {
        assertTrue(TuiStatusLine.render(new TuiStatusLine.Snapshot(
            false, "local", "sess_x", false, 1, 1, 0, "queued", 0)).contains("离线"));
        var unborn = TuiStatusLine.render(new TuiStatusLine.Snapshot(
            true, "default", "", false, 0, 0, 0, "", 0));
        assertTrue(unborn.contains("会话 未建立"), unborn);
        assertTrue(unborn.startsWith("● default"), unborn);
    }

    @Test
    void longSessionIdIsTruncatedWithoutBreakingSummary() {
        var line = TuiStatusLine.render(new TuiStatusLine.Snapshot(
            true, "local", "sess_1234567890abcdef", false, 0, 0, 0, "", 0));
        assertTrue(line.contains("sess_1234567890abc…"), line);
        assertTrue(line.contains("待审批 0"), line);
    }

    @Test
    void unreadNoticesShownOnlyWhenPositive() {
        var none = TuiStatusLine.render(new TuiStatusLine.Snapshot(
            true, "local", "s1", false, 0, 0, 0, "", 0));
        assertFalse(none.contains("通知"), none);

        var some = TuiStatusLine.render(new TuiStatusLine.Snapshot(
            true, "local", "s1", false, 0, 0, 0, "", 3));
        assertTrue(some.contains("· 通知 3"), some);

        var offline = TuiStatusLine.render(new TuiStatusLine.Snapshot(
            false, "local", "s1", false, 0, 0, 0, "", 3));
        assertFalse(offline.contains("通知"), "离线不显示通知数");
    }
}
