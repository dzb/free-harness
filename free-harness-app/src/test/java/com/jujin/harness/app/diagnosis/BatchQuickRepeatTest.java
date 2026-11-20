package com.jujin.harness.app.diagnosis;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.TimeUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 沙箱往返（不触发任何真实诊断）：quick 批次写 pm-loop 条目 → 第二次全跳过；
 * light 批次不被 quick 条目跳过（口径互不相认）。
 *
 * <p>这是"quick 跳过判定必须按 quick 口径算"的端到端钉子：假 runner 只负责把 pm-loop
 * 条目落进真 {@link JsonlDiagnosisStore}（临时目录），判定走生产实现 {@code todayDoneOf}。
 */
class BatchQuickRepeatTest {

    private static final List<String> WATCHLIST = List.of("600519", "000001");

    private static void writePmLoop(Path storeDir, String code) throws Exception {
        Path history = storeDir.resolve("history");
        Files.createDirectories(history);
        String today = TimeUtils.nowCn().toString();
        String line = "{\"code\":\"" + code + "\",\"name\":\"测试\",\"date\":\"" + today + "\""
            + ",\"decision\":\"BUY\",\"confidence\":70,\"position\":10"
            + ",\"investStyle\":\"value\",\"orchestration\":\"pm-loop\""
            + ",\"timestamp\":\"" + today + "T01:00:00Z\",\"reasoning\":\"quick 批次产出\"}";
        Files.writeString(history.resolve("CN_" + code + ".jsonl"), line + "\n");
    }

    @Test
    void quickTwiceSkipsAllThenLightStillRuns(@TempDir Path dir) throws Exception {
        var store = new JsonlDiagnosisStore(dir, null);
        var tracker = new BatchAnalyzeTracker();
        var done = BatchAnalyzeAbility.todayDoneOf(store);
        var ran = new java.util.ArrayList<String>();
        BatchAnalyzeAbility a = BatchAnalyzeAbility.withDeps(
            id -> WATCHLIST,
            done,
            (code, style, mode) -> {
                ran.add(code + "/" + mode);
                writePmLoop(dir, code);   // 模拟 DiagnosisRunService 落 quick 结果（pm-loop 条目）
                return new BatchAnalyzeAbility.Result("BUY", 70);
            },
            () -> true, id -> "value", tracker);

        // ① 第一次 quick 批次：两只都跑
        var first = JsonUtils.parseObject(a.start("CN", "quick", false));
        assertEquals(2, first.getInt("total").intValue());
        assertEquals(0, first.getInt("skippedToday").intValue());
        assertEquals("quick", first.getString("skipScope"));
        waitDone(tracker);
        assertEquals(List.of("600519/quick", "000001/quick"), ran);

        // ② 第二次 quick 批次：今日已有 pm-loop 条目 → 全跳过
        var second = JsonUtils.parseObject(a.start("CN", "quick", false));
        assertEquals("done", second.getString("state"));
        assertEquals(2, second.getInt("skippedToday").intValue(), "第二次必须整批跳过");
        assertEquals(0, second.getInt("wouldRunCount").intValue());
        assertEquals(2, second.getInt("total").intValue(), "total 仍是自选总数");
        assertEquals("quick", second.getString("skipScope"));
        assertEquals(2, ran.size(), "第二次不得再调用诊断");

        // ③ light 批次：quick 条目不算正式诊断 → 两只都要跑
        var light = JsonUtils.parseObject(a.start("CN", "light", false));
        assertEquals(0, light.getInt("skippedToday").intValue(), "quick 条目不得让 light 跳过");
        assertEquals(2, light.getInt("wouldRunCount").intValue());
        assertEquals("formal", light.getString("skipScope"));
        waitDone(tracker);
        assertEquals(4, ran.size(), "light 批次重新跑两只");
        assertTrue(ran.subList(2, 4).stream().allMatch(s -> s.endsWith("/light")));
    }

    private static void waitDone(BatchAnalyzeTracker tracker) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (tracker.running("CN") && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        assertFalse(tracker.running("CN"), "批次应在 5s 内结束");
    }
}
