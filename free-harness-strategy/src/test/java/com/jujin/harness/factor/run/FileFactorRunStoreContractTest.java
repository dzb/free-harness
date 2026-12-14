package com.jujin.harness.factor.run;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** E4 FileFactorRunStore 边界：非法 runId、损坏/串文件返回 null，latest 倒序。 */
class FileFactorRunStoreContractTest {

    @TempDir
    Path dir;

    private static FactorRunStatus status(String runId, FactorRunState state,
                                          long startedAt, long finishedAt) {
        return new FactorRunStatus(runId, "custom:rf@1", state, 1.0, 10, 2, 0.5,
            "", startedAt, finishedAt);
    }

    @Test
    void invalidRunIdsAndCorruptFilesReturnNull() throws Exception {
        var store = new FileFactorRunStore(dir.resolve("status"));
        assertNull(store.read(null));
        assertNull(store.read(""));
        assertNull(store.read("../evil"));
        assertNull(store.read("a/b"));
        assertNull(store.read("fr ok"));   // 含空格非法

        Files.createDirectories(dir.resolve("status"));
        Files.writeString(dir.resolve("status").resolve("fr-corrupt.json"),
            "not-json", StandardCharsets.UTF_8);
        assertNull(store.read("fr-corrupt"), "损坏 JSON 必须返回 null");

        Files.writeString(dir.resolve("status").resolve("fr-missing-state.json"),
            "{\"runId\":\"fr-missing-state\"}", StandardCharsets.UTF_8);
        assertNull(store.read("fr-missing-state"), "缺 state 必须返回 null");
    }

    @Test
    void mismatchedRunIdInFileReturnsNull() throws Exception {
        var store = new FileFactorRunStore(dir.resolve("status"));
        store.write(status("fr-other", FactorRunState.COMPLETED, 1, 2));
        Path file = dir.resolve("status").resolve("fr-other.json");
        Path renamed = dir.resolve("status").resolve("fr-a.json");
        Files.move(file, renamed);

        assertNull(store.read("fr-a"),
            "文件内容 runId 与请求不符（串文件）必须返回 null");
    }

    @Test
    void latestSortsByStartOrFinishDescendingAndLimits() {
        var store = new FileFactorRunStore(dir.resolve("status"));
        store.write(status("fr-old", FactorRunState.COMPLETED, 100, 200));
        store.write(status("fr-mid", FactorRunState.FAILED, 300, 0));
        store.write(status("fr-new", FactorRunState.CANCELLED, 0, 400));
        store.write(status("fr-latest", FactorRunState.COMPLETED, 500, 600));

        List<FactorRunStatus> latest = store.latest(3);
        assertEquals(3, latest.size());
        assertEquals(List.of("fr-latest", "fr-new", "fr-mid"),
            latest.stream().map(FactorRunStatus::runId).toList());
        assertEquals(1, store.latest(1).size());
        assertEquals("fr-latest", store.latest(1).get(0).runId());
        assertTrue(store.latest(100).size() >= 4);
    }
}
