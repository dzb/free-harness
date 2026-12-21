package com.jujin.harness.factor.panel;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** E5c-2 新锁模型并发回归：多线程 read/write/delete/stats 不抛异常、不损坏 JSON。 */
class CustomFactorPanelStoreConcurrencyTest {

    @TempDir
    Path dir;

    @Test
    void concurrentReadWriteDeleteStatsAreSafe() throws Exception {
        var root = dir.resolve("stress");
        var store = new CustomFactorPanelStore(root, null, () -> "r1");
        var key = new CustomFactorPanelStore.PanelKey(
            "custom:fa@1", 1, "src", 1, 1, "ph", "CN", "r1");
        String[] dates = {"2026-12-01", "2026-12-02", "2026-12-03"};
        store.write(key, dates[0], Map.of("c", 1.0));

        var errors = new ConcurrentLinkedQueue<Throwable>();
        var pool = Executors.newFixedThreadPool(4);
        var ready = new CountDownLatch(4);
        var start = new CountDownLatch(1);
        for (int t = 0; t < 4; t++) {
            final int tid = t;
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int i = 0; i < 80; i++) {
                        String date = dates[(i + tid) % dates.length];
                        try {
                            switch (tid) {
                                case 0 -> store.write(key, date,
                                    Map.of("c", (double) (i + 1)));
                                case 1 -> {
                                    store.write(key, date, Map.of("c", (double) (i + 0.5)));
                                    var v = store.read(key, date);
                                    for (double d : v.values()) {
                                        assertTrue(Double.isFinite(d), "读到非有限值: " + v);
                                    }
                                }
                                case 2 -> {
                                    store.delete(key, date);
                                    store.has(key, date);
                                }
                                default -> {
                                    var st = store.stats();
                                    assertNotNull(st.get("root"));
                                    assertTrue(st.get("files") instanceof Number);
                                    assertTrue(st.get("keys") instanceof Number);
                                    assertTrue(st.get("bytes") instanceof Number);
                                    var v = store.read(key, dates[i % dates.length]);
                                    assertNotNull(v);
                                }
                            }
                        } catch (Throwable e) {
                            errors.add(e);
                        }
                    }
                } catch (Throwable e) {
                    errors.add(e);
                }
            });
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS), "并发压力任务未在超时内结束");
        assertTrue(errors.isEmpty(), "并发操作出现异常: " + errors);

        // 结束后落盘的所有面板文件都必须是完整可解析 JSON（写原子性未破坏）。
        try (var files = Files.walk(root)) {
            for (Path p : files.filter(Files::isRegularFile)
                    .filter(f -> f.getFileName().toString().endsWith(".json")).toList()) {
                var text = Files.readString(p, StandardCharsets.UTF_8);
                var parsed = JsonUtils.parseObject(text);
                assertNotNull(parsed, "损坏 JSON 文件: " + p + " content=" + text);
            }
        }
        var st = store.stats();
        long remainingFiles = ((Number) st.get("files")).longValue();
        assertTrue(remainingFiles >= 0);
        if (remainingFiles == 0) {
            assertNull(st.get("firstDate"), "空面板目录 firstDate 应为 null");
        } else {
            assertNotNull(st.get("firstDate"));
        }
        for (String d : dates) {
            var v = store.read(key, d);
            for (double score : v.values()) {
                assertTrue(Double.isFinite(score));
            }
        }
        // 并发结束后再写入一天，确认 stats firstDate 恢复正常
        store.write(key, dates[0], Map.of("c", 42.0));
        var st2 = store.stats();
        assertNotNull(st2.get("firstDate"));
        assertEquals(dates[0], st2.get("firstDate"));
    }
}
