package com.jujin.harness.market.collector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** 水位线：推进只往前、续跑不重跑已完成窗口、源端无此段留档、落盘往返。 */
class BackfillWatermarkTest {

    private static final LocalDate SINCE = LocalDate.of(2015, 1, 1);

    @Test
    void markCoveredAdvancesOnlyForward() {
        var wm = new BackfillWatermark();
        wm.markCovered(BackfillWatermark.TOPIC_KLINE, "600519", LocalDate.of(2022, 1, 1));
        assertEquals(LocalDate.of(2022, 1, 1),
            wm.coveredTo(BackfillWatermark.TOPIC_KLINE, "600519").orElseThrow());

        // 更老的窗口 → 往前推
        wm.markCovered(BackfillWatermark.TOPIC_KLINE, "600519", LocalDate.of(2019, 8, 5));
        assertEquals(LocalDate.of(2019, 8, 5),
            wm.coveredTo(BackfillWatermark.TOPIC_KLINE, "600519").orElseThrow());

        // 更新的窗口不能把水位线拉回去（否则会重复补已完成的段）
        wm.markCovered(BackfillWatermark.TOPIC_KLINE, "600519", LocalDate.of(2024, 6, 1));
        assertEquals(LocalDate.of(2019, 8, 5),
            wm.coveredTo(BackfillWatermark.TOPIC_KLINE, "600519").orElseThrow());
    }

    @Test
    void coversToIsInclusive() {
        var wm = new BackfillWatermark();
        wm.markCovered(BackfillWatermark.TOPIC_KLINE, "000001", LocalDate.of(2020, 1, 1));
        assertTrue(wm.coversTo(BackfillWatermark.TOPIC_KLINE, "000001", LocalDate.of(2020, 1, 1)));
        assertTrue(wm.coversTo(BackfillWatermark.TOPIC_KLINE, "000001", LocalDate.of(2021, 5, 1)));
        assertFalse(wm.coversTo(BackfillWatermark.TOPIC_KLINE, "000001", LocalDate.of(2019, 12, 31)));
        assertFalse(wm.coversTo(BackfillWatermark.TOPIC_KLINE, "999999", SINCE), "未知代码不算覆盖");
    }

    @Test
    void topicsAreIndependent() {
        var wm = new BackfillWatermark();
        wm.markCovered(BackfillWatermark.TOPIC_KLINE, "600519", LocalDate.of(2019, 1, 1));
        assertFalse(wm.coversTo(BackfillWatermark.TOPIC_FUNDAMENTALS, "600519", SINCE),
            "kline 的水位线不能冒充 fundamentals");
    }

    @Test
    void missingSegmentAdvancesButIsRecorded() {
        var wm = new BackfillWatermark();
        var w = new BackfillWindow.Window(LocalDate.of(2015, 1, 1), LocalDate.of(2017, 6, 1));
        wm.markSegmentMissing(BackfillWatermark.TOPIC_KLINE, "000002", w);

        assertEquals(LocalDate.of(2015, 1, 1),
            wm.coveredTo(BackfillWatermark.TOPIC_KLINE, "000002").orElseThrow(),
            "确认源端无此段后水位线必须推进，否则永远卡住");
        assertEquals("[2015-01-01,2017-06-01]",
            wm.exceptions().get(BackfillWatermark.TOPIC_KLINE).get("000002"),
            "必须留档（覆盖报告的 exceptions）");
    }

    @Test
    void roundTripResumesWithoutRedoingFinishedWindows(@TempDir Path dir) throws Exception {
        Path file = BackfillWatermark.fileFor(dir, SINCE);
        assertEquals(dir.resolve("deep-2015-01-01.json"), file);

        var wm = BackfillWatermark.load(file, SINCE);
        wm.markCovered(BackfillWatermark.TOPIC_KLINE, "600519", LocalDate.of(2022, 1, 1));
        wm.markCovered(BackfillWatermark.TOPIC_KLINE, "000001", LocalDate.of(2024, 6, 1));
        wm.markSegmentMissing(BackfillWatermark.TOPIC_KLINE, "000002",
            new BackfillWindow.Window(LocalDate.of(2019, 8, 5), LocalDate.of(2022, 1, 4)));
        wm.save(file);
        assertTrue(Files.exists(file));

        // 模拟 kill -9 后重启：读回来水位线还在 → 已完成窗口会被跳过
        var resumed = BackfillWatermark.load(file, SINCE);
        assertEquals(SINCE, resumed.since());
        assertEquals("deep-2015-01-01", resumed.taskId());
        assertEquals(LocalDate.of(2022, 1, 1),
            resumed.coveredTo(BackfillWatermark.TOPIC_KLINE, "600519").orElseThrow());
        assertTrue(resumed.coversTo(BackfillWatermark.TOPIC_KLINE, "600519", LocalDate.of(2022, 1, 1)),
            "已完成的窗口必须跳过");
        assertFalse(resumed.coversTo(BackfillWatermark.TOPIC_KLINE, "600519", LocalDate.of(2015, 1, 1)),
            "没做过的老窗口必须继续做");
        assertEquals("[2019-08-05,2022-01-04]",
            resumed.exceptions().get(BackfillWatermark.TOPIC_KLINE).get("000002"));
    }

    @Test
    void corruptFileFallsBackToEmpty(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("deep-2015-01-01.json");
        Files.writeString(file, "{not json");
        var wm = BackfillWatermark.load(file, SINCE);
        assertTrue(wm.coveredTo(BackfillWatermark.TOPIC_KLINE, "600519").isEmpty(),
            "坏文件不能让深补崩，退化为从头开始");
        assertEquals(SINCE, wm.since());
    }

    @Test
    void taskIdDependsOnSince() {
        assertEquals("deep-2020-01-01", BackfillWatermark.taskIdFor(LocalDate.of(2020, 1, 1)));
        assertNotEquals(BackfillWatermark.taskIdFor(LocalDate.of(2020, 1, 1)),
            BackfillWatermark.taskIdFor(LocalDate.of(2021, 1, 1)),
            "换 sinceDate = 新任务（新水位线文件）");
    }
}
