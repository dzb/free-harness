package com.jujin.harness.app.backtest;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.Row;
import com.jujin.harness.market.store.BacktestRunRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** D 组独立回归：runStore 重启恢复 (result_file/hash/strategySpecId)、安全降级、旧库迁移。 */
class BacktestRunStoreRecoveryRegressionTest {

    @TempDir
    Path dir;

    private static String sha256(byte[] bytes) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(bytes);
        var sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static BacktestRunService service(BacktestRunRepository repo) {
        // 与生产同构的最小 service（内存 jobs 为空 → 每次 get 都走库回落）。
        return new BacktestRunService(null, null, null, null, null, repo, null, null, 20);
    }

    private Database open(String name) {
        return Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve(name) + "?busy_timeout=10000", "sa", ""));
    }

    @Test
    void getRestoresResultSpecAndMetricsWhileListStaysLightAndBadInputsDegradeSafely()
            throws Exception {
        var db = open("experiments-recovery.db");
        try {
            var repo = new BacktestRunRepository(db);
            String resultJson = "{\"metrics\":{\"totalReturn\":0.123,\"trades\":42},"
                + "\"outcome\":{\"completed\":true},\"records\":[{\"nav\":101230.0}]}";
            byte[] bytes = resultJson.getBytes(StandardCharsets.UTF_8);
            Path resultFile = dir.resolve("bt-good.json");
            Files.write(resultFile, bytes);
            String hash = sha256(bytes);
            var metrics = new BacktestRunRepository.Metrics(0.123, 0.045, 1.5, 0.55, 42);
            repo.upsert("bt-good", "momentum", "2025-01-02", "2025-06-30", 1_000_000,
                "completed", "2025-07-01T00:00:00Z", "2025-07-01T00:01:00Z",
                metrics, resultFile.toString(), hash, null, "spec-momentum@2");

            // 新 service 实例（无内存 jobs）模拟重启恢复。
            var svc = service(repo);
            var job = svc.get("bt-good").orElseThrow();
            assertEquals("bt-good", job.id());
            assertEquals("completed", job.status());
            assertEquals("spec-momentum@2", job.strategySpecId(),
                "strategy_spec_id 应跨实例恢复");
            assertNotNull(job.result(), "result_file+hash 匹配应恢复 result");
            assertNotNull(job.result().get("metrics"),
                "恢复的 result 应包含 metrics: " + job.result().keySet());
            assertEquals(Boolean.TRUE,
                ((Map<?, ?>) job.result().get("outcome")).get("completed"));
            // 结构化指标列也可从 repository 读回。
            var row = repo.findById("bt-good").orElseThrow();
            assertEquals("0.123", String.valueOf(row.get("total_return")));
            assertEquals("0.045", String.valueOf(row.get("max_drawdown")));
            assertEquals("1.5", String.valueOf(row.get("sharpe")));
            assertEquals("0.55", String.valueOf(row.get("win_rate")));
            assertEquals(42, ((Number) row.get("trades")).intValue());
            assertEquals(hash, row.get("content_hash"));
            assertEquals("spec-momentum@2", row.get("strategy_spec_id"));

            // list() 不读大结果文件（result=null），但仍保留 spec/status。
            var listed = svc.list();
            assertEquals(1, listed.size());
            assertNull(listed.get(0).result(), "list 不得加载 result 文件");
            assertEquals("spec-momentum@2", listed.get(0).strategySpecId());
            assertNull(listed.get(0).toJson().get("result"), "list job JSON 不应含 result");
            assertNotNull(job.toJson().get("result"), "get job JSON 应含恢复的 result");

            // 内容被篡改（hash 不匹配）→ 安全降级 result=null，不抛。
            Files.writeString(resultFile, resultJson.replace("101230", "999999"),
                StandardCharsets.UTF_8);
            var tampered = service(repo).get("bt-good").orElseThrow();
            assertNull(tampered.result(), "hash 不匹配必须安全降级 null");
            assertEquals("spec-momentum@2", tampered.strategySpecId());

            // 文件缺失 → 安全降级 null，不抛。
            repo.upsert("bt-missing", "value", "2025-01-02", "2025-06-30", 1_000_000,
                "completed", "2025-07-02T00:00:00Z", "2025-07-02T00:01:00Z",
                metrics, dir.resolve("no-such-file.json").toString(), hash, null, "spec-v@1");
            var missing = service(repo).get("bt-missing").orElseThrow();
            assertNull(missing.result());
            assertEquals("spec-v@1", missing.strategySpecId());

            // 坏 JSON（即使 hash 匹配）→ 安全降级 null，不抛。
            Path badJson = dir.resolve("bt-corrupt.json");
            byte[] badBytes = "{broken-json".getBytes(StandardCharsets.UTF_8);
            Files.write(badJson, badBytes);
            repo.upsert("bt-corrupt", "garp", "2025-01-02", "2025-06-30", 1_000_000,
                "completed", "2025-07-03T00:00:00Z", "2025-07-03T00:01:00Z",
                metrics, badJson.toString(), sha256(badBytes), null, "spec-g@1");
            var corrupt = service(repo).get("bt-corrupt").orElseThrow();
            assertNull(corrupt.result());
            assertEquals("spec-g@1", corrupt.strategySpecId());

            // list 不触发结果文件读取（篡改/损坏/缺失行 result 均为 null）。
            assertTrue(service(repo).list().stream().allMatch(j -> j.result() == null));
            // 不存在的 job 安全返回 empty。
            assertTrue(service(repo).get("bt-unknown").isEmpty());
        } finally {
            db.close();
        }
    }

    @Test
    void oldSchemaWithoutNewColumnsMigratesAndRemainsReadable() {
        var db = open("experiments-old.db");
        try {
            // 旧 schema：缺 content_hash / result_file / strategy_spec_id。
            db.execute("""
                CREATE TABLE backtest_runs (
                  id TEXT PRIMARY KEY,
                  strategy_id TEXT NOT NULL,
                  start_date TEXT NOT NULL,
                  end_date TEXT NOT NULL,
                  capital TEXT NOT NULL,
                  status TEXT NOT NULL,
                  submitted_at TEXT NOT NULL,
                  finished_at TEXT,
                  total_return TEXT,
                  max_drawdown TEXT,
                  sharpe TEXT,
                  win_rate TEXT,
                  trades INTEGER,
                  error TEXT
                )""");
            db.execute("INSERT INTO backtest_runs(id, strategy_id, start_date, end_date, "
                    + "capital, status, submitted_at, total_return, trades) "
                    + "VALUES(?,?,?,?,?,?,?,?,?)",
                "old-1", "momentum", "2025-01-02", "2025-06-30", "1000000.0",
                "completed", "2025-07-01T00:00:00Z", "0.08", 3);

            // 新 repository 打开旧库：ensureTable 应补列且不破坏旧数据。
            var repo = new BacktestRunRepository(db);
            var cols = new LinkedHashMap<String, Boolean>();
            for (Row r : db.query("PRAGMA table_info(backtest_runs)").list(Row.class)) {
                cols.put(r.asString("name"), true);
            }
            assertTrue(cols.containsKey("content_hash"), "迁移应补 content_hash: " + cols.keySet());
            assertTrue(cols.containsKey("result_file"), "迁移应补 result_file: " + cols.keySet());
            assertTrue(cols.containsKey("strategy_spec_id"),
                "迁移应补 strategy_spec_id: " + cols.keySet());

            var oldRow = repo.findById("old-1").orElseThrow();
            assertEquals("momentum", oldRow.get("strategy_id"));
            assertEquals("0.08", String.valueOf(oldRow.get("total_return")));
            assertNull(oldRow.get("strategy_spec_id"), "旧行 spec 应为空");
            assertNull(oldRow.get("result_file"));

            // 旧行经 service 恢复：result=null、无异常。
            var oldJob = service(repo).get("old-1").orElseThrow();
            assertNull(oldJob.result());
            assertNull(oldJob.strategySpecId());

            // 旧库迁移后新写入可带 strategy_spec_id + result_file/hash。
            String json = "{\"metrics\":{\"totalReturn\":0.08}}";
            Path f = dir.resolve("old-new.json");
            try {
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                Files.write(f, bytes);
                repo.upsert("migrated-2", "value", "2025-01-02", "2025-06-30", 1_000_000,
                    "completed", "2025-07-04T00:00:00Z", "2025-07-04T00:01:00Z",
                    null, f.toString(), sha256(bytes), null, "spec-migrated@1");
            } catch (Exception e) {
                fail(e);
            }
            var newJob = service(repo).get("migrated-2").orElseThrow();
            assertEquals("spec-migrated@1", newJob.strategySpecId());
            assertNotNull(newJob.result());
            assertEquals(2, repo.listRecent(10).size());
        } finally {
            db.close();
        }
    }
}
