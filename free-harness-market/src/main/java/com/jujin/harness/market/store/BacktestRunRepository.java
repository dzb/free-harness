package com.jujin.harness.market.store;
import com.jujin.harness.market.store.db.AppDatabases;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 回测运行历史 — job 凭据跨重启有效 + 历史结构化可查（experiments.db，agent 级）。
 *
 * <p>写时机：job 状态每次变更 upsert 一行（queued/running/completed/failed/cancelled）；
 * completed 行带指标列与结果文件路径（完整 JSON 仍由 BacktestResultWriter 落
 * outputs/backtest/，库中只存指标 + 指针——大 JSON 不进库）。
 *
 * <p>为什么进库：内存 job 表重启即失，agent 手里的 bt-xxx 凭据一天后就 404；
 * 有了表，"value 策略 11 月跑过哪几轮、收益各多少" 是一条 SQL，实验闭环
 * （调参→对照回测→diff）的地基。
 */
public final class BacktestRunRepository {

    private final Database db;

    @Inject
    public BacktestRunRepository(AppDatabases agent) {
        this(agent.experiments());
    }

    /** 测试/迁移用直接构造。 */
    public BacktestRunRepository(Database db) {
        this.db = db;
        ensureTable();
    }

    private void ensureTable() {
        db.execute("""
            CREATE TABLE IF NOT EXISTS backtest_runs (
              id           TEXT PRIMARY KEY,
              strategy_id  TEXT NOT NULL,
              start_date   TEXT NOT NULL,
              end_date     TEXT NOT NULL,
              capital      TEXT NOT NULL,
              status       TEXT NOT NULL,
              submitted_at TEXT NOT NULL,
              finished_at  TEXT,
              total_return TEXT,
              max_drawdown TEXT,
              sharpe       TEXT,
              win_rate     TEXT,
              trades       INTEGER,
              result_file  TEXT,
              content_hash TEXT,
              error        TEXT,
              strategy_spec_id TEXT
            )""");
        // 先查 PRAGMA 再 ALTER：已存在列时盲 ALTER 会让 SQLite 抛 duplicate column，
        // freeway QueryImpl 打 WARN + 堆栈，每次启动刷屏（同 MemoryStore 迁移写法）。
        addColumnIfMissing("content_hash", "TEXT");
        addColumnIfMissing("strategy_spec_id", "TEXT");
        addColumnIfMissing("result_file", "TEXT");
    }

    private void addColumnIfMissing(String column, String type) {
        for (Row r : db.query("PRAGMA table_info(backtest_runs)").list(Row.class)) {
            if (column.equals(r.asString("name"))) return;
        }
        try {
            db.execute("ALTER TABLE backtest_runs ADD COLUMN " + column + " " + type);
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(BacktestRunRepository.class)
                .warn("backtest_runs.{} 加列失败: {}", column, e.getMessage());
        }
    }

    /** 指标快照（从 BacktestResult.metrics.toJson 取我们关心的列）。 */
    public record Metrics(Double totalReturn, Double maxDrawdown, Double sharpe,
                          Double winRate, Integer trades) {}

    /** job 状态变更时 upsert（幂等）。 */
    public void upsert(String id, String strategyId, String startDate, String endDate,
                       double capital, String status, String submittedAt, String finishedAt,
                       Metrics metrics, String resultFile, String error) {
        upsert(id, strategyId, startDate, endDate, capital, status, submittedAt, finishedAt,
            metrics, resultFile, null, error);
    }

    /** 完成态写入：结果文件路径与 sha256 同一条记录绑定。 */
    public void upsert(String id, String strategyId, String startDate, String endDate,
                       double capital, String status, String submittedAt, String finishedAt,
                       Metrics metrics, String resultFile, String contentHash, String error) {
        upsert(id, strategyId, startDate, endDate, capital, status, submittedAt, finishedAt,
            metrics, resultFile, contentHash, error, null);
    }

    /** 带 strategySpecId 的 upsert（重启恢复策略规格）。 */
    public void upsert(String id, String strategyId, String startDate, String endDate,
                       double capital, String status, String submittedAt, String finishedAt,
                       Metrics metrics, String resultFile, String contentHash, String error,
                       String strategySpecId) {
        db.execute("""
            INSERT OR REPLACE INTO backtest_runs
              (id, strategy_id, start_date, end_date, capital, status,
               submitted_at, finished_at, total_return, max_drawdown, sharpe,
               win_rate, trades, result_file, content_hash, error, strategy_spec_id)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            id, strategyId, startDate, endDate, String.valueOf(capital), status,
            submittedAt, finishedAt,
            metrics != null && metrics.totalReturn() != null ? metrics.totalReturn().toString() : null,
            metrics != null && metrics.maxDrawdown() != null ? metrics.maxDrawdown().toString() : null,
            metrics != null && metrics.sharpe() != null ? metrics.sharpe().toString() : null,
            metrics != null && metrics.winRate() != null ? metrics.winRate().toString() : null,
            metrics != null && metrics.trades() != null ? metrics.trades() : null,
            resultFile, contentHash, error, strategySpecId);
    }

    /** 按 id 查（job 凭据跨重启的关键）。 */
    public Optional<Map<String, Object>> findById(String id) {
        var rows = db.query("SELECT * FROM backtest_runs WHERE id = :id", id).list(Row.class);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rowToMap(rows.get(0)));
    }

    /** 最近 N 条（新→旧）。 */
    public List<Map<String, Object>> listRecent(int limit) {
        return db.query("SELECT * FROM backtest_runs ORDER BY submitted_at DESC LIMIT :n", limit)
            .list(Row.class).stream().map(BacktestRunRepository::rowToMap).toList();
    }

    /** 按策略过滤的历史（实验闭环的 diff 基础）。 */
    public List<Map<String, Object>> listByStrategy(String strategyId, int limit) {
        return db.query("SELECT * FROM backtest_runs WHERE strategy_id = :s "
                + "ORDER BY submitted_at DESC LIMIT :n", strategyId, limit)
            .list(Row.class).stream().map(BacktestRunRepository::rowToMap).toList();
    }

    private static Map<String, Object> rowToMap(Row r) {
        var m = new LinkedHashMap<String, Object>();
        for (String k : List.of("id", "strategy_id", "start_date", "end_date", "capital",
                "status", "submitted_at", "finished_at", "total_return", "max_drawdown",
                "sharpe", "win_rate", "result_file", "content_hash", "error",
                "strategy_spec_id")) {
            String v = r.asString(k);
            if (v != null) m.put(k, v);
        }
        Integer trades = r.asInt("trades");
        if (trades != null) m.put("trades", trades);
        return m;
    }
}
