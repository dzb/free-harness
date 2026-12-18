package com.jujin.harness.app.backtest;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.market.store.BacktestRunRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;

import static org.junit.jupiter.api.Assertions.*;

/** runStore 重启恢复：strategySpecId + result_file(sha256 校验) + list 不读大结果文件。 */
class BacktestRunRecoveryTest {

    @TempDir
    Path dir;

    private static String sha256(byte[] bytes) throws Exception {
        var d = MessageDigest.getInstance("SHA-256").digest(bytes);
        var sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private BacktestRunService service(BacktestRunRepository repo) {
        return new BacktestRunService(null, null, null, null, null, repo, null, null, 20);
    }

    @Test
    void getRestoresResultAndStrategySpecIdButListDoesNotReadResultFile() throws Exception {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("experiments.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var repo = new BacktestRunRepository(db);
            String json = "{\"metrics\":{\"totalReturn\":0.12},\"outcome\":{\"completed\":true}}";
            Path resultFile = dir.resolve("bt-result.json");
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            Files.write(resultFile, bytes);
            String hash = sha256(bytes);
            repo.upsert("bt-1", "momentum", "2025-01-02", "2025-06-30", 1_000_000,
                "completed", "2025-07-01T00:00:00Z", "2025-07-01T00:01:00Z", null,
                resultFile.toString(), hash, null, "spec-momentum@2");

            // 新 service 实例（模拟重启，内存 jobs 为空）
            var svc = service(repo);
            var job = svc.get("bt-1").orElseThrow();
            assertEquals("spec-momentum@2", job.strategySpecId());
            assertNotNull(job.result(), "result 应从 result_file 恢复");
            assertNotNull(job.result().get("metrics"), "metrics 应从 result.metrics 恢复");

            var listed = svc.list();
            assertEquals(1, listed.size());
            assertNull(listed.get(0).result(), "list 不得读取大结果文件");

            // content_hash 不匹配 → 安全降级 null
            repo.upsert("bt-2", "value", "2025-01-02", "2025-06-30", 1_000_000,
                "completed", "2025-07-02T00:00:00Z", "2025-07-02T00:01:00Z", null,
                resultFile.toString(), "deadbeef", null, "spec-value@1");
            var badHash = service(repo).get("bt-2").orElseThrow();
            assertNull(badHash.result());

            // 文件缺失 → 安全降级 null，不抛
            repo.upsert("bt-3", "value", "2025-01-02", "2025-06-30", 1_000_000,
                "completed", "2025-07-03T00:00:00Z", "2025-07-03T00:01:00Z", null,
                dir.resolve("missing.json").toString(), hash, null, "spec-value@2");
            var missing = service(repo).get("bt-3").orElseThrow();
            assertNull(missing.result());
            assertEquals("spec-value@2", missing.strategySpecId());

            // 损坏 JSON（hash 匹配但内容非法）→ null
            Path corrupt = dir.resolve("corrupt.json");
            byte[] fixed = "{broken".getBytes(StandardCharsets.UTF_8);
            Files.write(corrupt, fixed);
            repo.upsert("bt-4", "garp", "2025-01-02", "2025-06-30", 1_000_000,
                "completed", "2025-07-04T00:00:00Z", "2025-07-04T00:01:00Z", null,
                corrupt.toString(), sha256(fixed), null, "spec-garp@1");
            assertNull(service(repo).get("bt-4").orElseThrow().result());
        } finally {
            db.close();
        }
    }

    @Test
    void blankHashInvalidPathAndMalformedCapitalDegradeSafely() throws Exception {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("experiments2.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var repo = new BacktestRunRepository(db);
            Path f = dir.resolve("ok.json");
            byte[] bytes = "{\"metrics\":{}}".getBytes(StandardCharsets.UTF_8);
            Files.write(f, bytes);

            // content_hash 空白：拒绝恢复（安全策略）并 WARN
            repo.upsert("bt-blank", "momentum", "2025-01-02", "2025-06-30", 1_000_000,
                "completed", "t", "t", null, f.toString(), "   ", null, "spec@1");
            var blank = service(repo).get("bt-blank").orElseThrow();
            assertNull(blank.result(), "无 content_hash 必须拒绝恢复");

            // 非法路径（NUL 字符）不得抛异常
            repo.upsert("bt-badpath", "momentum", "2025-01-02", "2025-06-30", 1_000_000,
                "completed", "t", "t", null, "bad\u0000path.json", "abc", null, "spec@1");
            var badPath = service(repo).get("bt-badpath").orElseThrow();
            assertNull(badPath.result());

            // capital 非数字：安全降级 0
            repo.upsert("bt-badcap", "momentum", "2025-01-02", "2025-06-30", 1_000_000,
                "completed", "t", "t", null, null, null, null, "spec@1");
            db.execute("UPDATE backtest_runs SET capital = 'not-a-number' WHERE id = ?", "bt-badcap");
            var badCap = service(repo).get("bt-badcap").orElseThrow();
            assertEquals(0.0, badCap.capital(), 0.0);
        } finally {
            db.close();
        }
    }

    @Test
    void cancelledJobIsNotOverwrittenByBeginRunning() throws Exception {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("experiments3.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var repo = new BacktestRunRepository(db);
            var svc = service(repo);
            var jobsField = BacktestRunService.class.getDeclaredField("jobs");
            jobsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            var jobs = (java.util.Map<String, BacktestRunService.Job>) jobsField.get(svc);
            String id = "bt-cancel-race";
            jobs.put(id, new BacktestRunService.Job(id, "momentum", "2025-01-02", "2025-06-30",
                1_000_000, "queued", "t", null, null, null, "spec@9"));
            assertTrue(svc.cancel(id));
            assertEquals("cancelled",
                String.valueOf(repo.findById(id).orElseThrow().get("status")));

            var begin = BacktestRunService.class.getDeclaredMethod("beginRunning", String.class);
            begin.setAccessible(true);
            assertEquals(false, begin.invoke(svc, id), "已取消 job 不得进入 running");
            assertEquals("cancelled",
                String.valueOf(repo.findById(id).orElseThrow().get("status")),
                "DB 不得被 running 覆盖");
            assertEquals("cancelled", svc.get(id).orElseThrow().status());
        } finally {
            db.close();
        }
    }
}
