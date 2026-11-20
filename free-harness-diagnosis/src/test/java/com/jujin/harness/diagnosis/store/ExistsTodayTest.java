package com.jujin.harness.diagnosis.store;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.TimeUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code existsToday} 的判定口径：**CN 日期的 date 字段** + 风格严格匹配 + 正式序列。
 *
 * <p>实测回归（2026-11-20）：600519 的今日诊断时间戳是 {@code 2026-11-19T23:58Z}
 * （= 北京 07:58），date 字段写的是 {@code 2026-11-20}。若按 UTC 日期或时间戳判定会漏判，
 * 这里用固定构造把「UTC 跨日但 CN 同日」的场景钉死。
 */
class ExistsTodayTest {

    private static final ZoneId CN = TimeUtils.CN_ZONE;

    private static JsonlDiagnosisStore store(Path dir) {
        return new JsonlDiagnosisStore(dir, null);   // dir/history 直指，无 FTS
    }

    private static void write(Path dir, String code, String... lines) throws Exception {
        Path history = dir.resolve("history");
        Files.createDirectories(history);
        Files.writeString(history.resolve("CN_" + code + ".jsonl"), String.join("\n", lines) + "\n");
    }

    private static String entry(String code, LocalDate date, String style, String orchestration,
                                String timestamp) {
        return "{\"code\":\"" + code + "\",\"name\":\"测试\",\"date\":\"" + date + "\""
            + ",\"decision\":\"BUY\",\"confidence\":70,\"position\":10"
            + ",\"investStyle\":\"" + style + "\",\"orchestration\":\"" + orchestration + "\""
            + ",\"timestamp\":\"" + timestamp + "\",\"reasoning\":\"test\"}";
    }

    @Test
    void cnTodayCountsEvenWhenTimestampIsUtcYesterday(@TempDir Path dir) throws Exception {
        LocalDate today = TimeUtils.nowCn();
        // 北京今日 00:30 → UTC 是前一日 16:30（跨日），date 字段写 CN 今日
        var ts = today.atTime(0, 30).atZone(CN).toInstant();
        assertEquals(today.minusDays(1), ts.atZone(ZoneId.of("UTC")).toLocalDate(),
            "前提：该时刻的 UTC 日期确实是前一日");
        write(dir, "600519", entry("600519", today, "value", "dag", ts.toString()));

        assertTrue(store(dir).existsToday("600519", Market.CN, "value"),
            "判定必须用 CN 的 date 字段，不能用时间戳/UTC 日期");
    }

    @Test
    void yesterdayDoesNotCount(@TempDir Path dir) throws Exception {
        LocalDate today = TimeUtils.nowCn();
        write(dir, "600519", entry("600519", today.minusDays(1), "value", "dag",
            today.minusDays(1).atTime(15, 0).atZone(CN).toInstant().toString()));

        assertFalse(store(dir).existsToday("600519", Market.CN, "value"));
    }

    @Test
    void styleIsStrictlyMatched(@TempDir Path dir) throws Exception {
        // 真实案例：今日诊断落的是 momentum，查 value → false（这正是 T2 跳过失败的原因之一）
        LocalDate today = TimeUtils.nowCn();
        write(dir, "600519", entry("600519", today, "momentum", "dag",
            today.atTime(7, 58).atZone(CN).toInstant().toString()));

        var store = store(dir);
        assertFalse(store.existsToday("600519", Market.CN, "value"),
            "风格严格匹配：value 查不到 momentum 条目");
        assertTrue(store.existsToday("600519", Market.CN, "momentum"));
    }

    @Test
    void quickEntriesDoNotCountAsFormal(@TempDir Path dir) throws Exception {
        LocalDate today = TimeUtils.nowCn();
        write(dir, "600519", entry("600519", today, "value", "pm-loop",
            today.atTime(9, 0).atZone(CN).toInstant().toString()));

        assertFalse(store(dir).existsToday("600519", Market.CN, "value"),
            "quick/pm-loop 条目不算正式诊断（existsToday 只认 FORMAL）");
    }
}
