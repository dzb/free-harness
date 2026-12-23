package com.jujin.harness.app.diagnosis;

import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.TimeUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 批量跳过的两套口径（真 store，临时目录）：
 * light/full 只认今日**正式 DAG**；quick 只认今日 **pm-loop** 条目。
 */
class BatchTodayDoneTest {

    private static final ZoneId CN = TimeUtils.CN_ZONE;

    private static void write(Path dir, String code, String... lines) throws Exception {
        Path history = dir.resolve("history");
        Files.createDirectories(history);
        Files.writeString(history.resolve("CN_" + code + ".jsonl"), String.join("\n", lines) + "\n");
    }

    private static String entry(String code, String style, String orchestration) {
        String today = TimeUtils.nowCn().toString();
        return "{\"code\":\"" + code + "\",\"name\":\"测试\",\"date\":\"" + today + "\""
            + ",\"decision\":\"BUY\",\"confidence\":70,\"position\":10"
            + ",\"investStyle\":\"" + style + "\",\"orchestration\":\"" + orchestration + "\""
            + ",\"timestamp\":\"" + today + "T01:00:00Z\",\"reasoning\":\"test\"}";
    }

    @Test
    void quickScopeCountsPmLoopEntriesOnly(@TempDir Path dir) throws Exception {
        write(dir, "600519", entry("600519", "value", "pm-loop"));
        var done = BatchAnalyzeAbility.todayDoneOf(new JsonlDiagnosisStore(dir, null));

        assertTrue(done.test("600519", "quick"), "quick 批次：今日 pm-loop 条目算已诊");
        assertTrue(done.test("600519", "pm-loop"), "canonical pm-loop mode shares quick policy");
        assertFalse(done.test("600519", "light"), "light/full：pm-loop 不算正式诊断");
        assertFalse(done.test("600519", "full"));
    }

    @Test
    void formalScopeCountsDagEntriesOnly(@TempDir Path dir) throws Exception {
        write(dir, "600519", entry("600519", "value", "dag"));
        var done = BatchAnalyzeAbility.todayDoneOf(new JsonlDiagnosisStore(dir, null));

        assertTrue(done.test("600519", "light"), "今日正式 DAG → light 批次跳过");
        assertTrue(done.test("600519", "full"));
        assertFalse(done.test("600519", "quick"), "quick 口径不看正式 DAG 条目");
    }

    @Test
    void noHistoryMeansNotDone(@TempDir Path dir) {
        var done = BatchAnalyzeAbility.todayDoneOf(new JsonlDiagnosisStore(dir, null));
        assertFalse(done.test("600519", "quick"));
        assertFalse(done.test("600519", "light"));
    }
}
