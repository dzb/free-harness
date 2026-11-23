package com.jujin.harness.strategy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 批量评分收尾报告（2026-11-23 P0）：旧日志只报"failed"（异常数），
 * 被 DB 事务拒绝而静默跳过的股票完全看不见 —— 现在查询数、股票数都要报出来。
 */
class BatchScoreSummaryTest {

    @Test
    void summaryReportsBothExceptionAndRejectionCounts() {
        String line = BatchScoreEngine.summaryLine(81, 0, 12209, 42, 1024);

        assertEquals("Scored 81 stocks (0 exceptions, 12209 db-rejected queries, "
            + "42 db-rejected stocks) in 1024ms", line);
        assertTrue(line.contains("db-rejected queries"));
        assertTrue(line.contains("db-rejected stocks"));
        assertFalse(line.contains(" failed"), "旧的单字段 failed 口径必须去掉: " + line);
    }

    @Test
    void cleanRunStillReportsZeroRejections() {
        String line = BatchScoreEngine.summaryLine(5533, 1, 0, 0, 5000);
        assertTrue(line.contains("(1 exceptions, 0 db-rejected queries, 0 db-rejected stocks)"),
            line);
    }

    @Test
    void warnsOnlyWhenQueriesWereRejected() {
        assertTrue(BatchScoreEngine.shouldWarn(1));
        assertTrue(BatchScoreEngine.shouldWarn(12209));
        assertFalse(BatchScoreEngine.shouldWarn(0), "0 failed 且 0 被拒时无需 WARN");
    }
}
