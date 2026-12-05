package com.jujin.harness.diagnosis.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** thesis 账本：修订递增、最新读取、结案、列表。 */
class ThesisStoreTest {

    @Test
    void revisionsAccumulateAndLatestWins(@TempDir Path dir) {
        var store = new ThesisStore(dir);
        var r1 = store.save(Map.of("code", "600519", "title", "首版", "thesis", "低估"));
        assertEquals(1, ((Number) r1.get("revision")).intValue());
        assertEquals("active", r1.get("status"));
        var r2 = store.save(Map.of("code", "600519", "title", "二版", "thesis", "更低估"));
        assertEquals(2, ((Number) r2.get("revision")).intValue());
        var latest = store.latest("600519").orElseThrow();
        assertEquals("二版", latest.get("title"));
        assertEquals(2, ((Number) latest.get("revision")).intValue());
    }

    @Test
    void closeAppendsStatusAndOutcome(@TempDir Path dir) {
        var store = new ThesisStore(dir);
        store.save(Map.of("code", "000001", "title", "银行修复"));
        var closed = store.close("000001", "invalidated", "营收继续下滑");
        assertEquals("invalidated", closed.get("status"));
        assertEquals("营收继续下滑", closed.get("outcome"));
        assertEquals(2, ((Number) closed.get("revision")).intValue());
    }

    @Test
    void partialUpdatePreservesClosedStateAndInvalidation(@TempDir Path dir) {
        var store = new ThesisStore(dir);
        var first = store.save(Map.of("code", "600036", "title", "招行",
            "invalidation", "营收继续下滑", "targetPrice", "40"));
        var closed = store.close("600036", "closed", "目标达成");
        var updated = store.save(Map.of("code", "600036", "targetPrice", "45"));

        assertEquals("closed", updated.get("status"));
        assertEquals("营收继续下滑", updated.get("invalidation"));
        assertEquals(first.get("createdAt"), updated.get("createdAt"));
        assertEquals(3, ((Number) updated.get("revision")).intValue());
        assertEquals("目标达成", updated.get("outcome"));
        assertEquals("45", updated.get("targetPrice"));
        assertEquals(closed.get("outcome"), updated.get("outcome"));
    }

    @Test
    void latestAllListsEachCodeOnce(@TempDir Path dir) {
        var store = new ThesisStore(dir);
        store.save(Map.of("code", "600519", "title", "A"));
        store.save(Map.of("code", "600519", "title", "A2"));
        store.save(Map.of("code", "000858", "title", "B"));
        List<Map<String, Object>> all = store.latestAll(10);
        assertEquals(2, all.size());
        assertTrue(all.stream().anyMatch(m -> "A2".equals(m.get("title"))));
    }
}
