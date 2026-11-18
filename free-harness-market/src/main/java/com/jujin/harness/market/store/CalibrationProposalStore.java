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
 * 标定提案账本 — agent 实验闭环的落表端（experiments.db，agent 级）。
 *
 * <p>安全栏的持久化形态（agent-autonomy-design §3.3）：agent 拥有实验权
 * （propose/run/read），但 {@code -Dvalue.*} 产线参数<b>永远不自动改</b>——
 * 实验结论以 proposal（status=proposed）落账，人工审批（approved/rejected）
 * 或下次标定会话采纳。状态机：proposed → approved|rejected（一次定型）。
 */
public final class CalibrationProposalStore {

    private final Database db;

    @Inject
    public CalibrationProposalStore(AppDatabases agent) {
        this(agent.experiments());
    }

    /** 测试/迁移用直接构造。 */
    public CalibrationProposalStore(Database db) {
        this.db = db;
        ensureTable();
    }

    private void ensureTable() {
        db.execute("""
            CREATE TABLE IF NOT EXISTS calibration_proposals (
              id              TEXT PRIMARY KEY,
              strategy_id     TEXT NOT NULL,
              knob            TEXT NOT NULL,
              current_value   TEXT,
              proposed_value  TEXT NOT NULL,
              hypothesis      TEXT,
              matrix_id       TEXT,
              baseline_metrics TEXT,
              candidate_metrics TEXT,
              status          TEXT NOT NULL,
              created_at      TEXT NOT NULL,
              decided_at      TEXT,
              decided_by      TEXT,
              note            TEXT
            )""");
    }

    /** 提案（落账时从矩阵提取基线/候选指标快照——大 JSON 不进库）。 */
    public String propose(String strategyId, String knob, String currentValue,
                          String proposedValue, String hypothesis, String matrixId,
                          Map<String, Object> baselineMetrics, Map<String, Object> candidateMetrics) {
        String id = "prop-" + Long.toHexString(System.currentTimeMillis())
            + "-" + (int) (Math.random() * 1000);
        db.execute("""
            INSERT INTO calibration_proposals
              (id, strategy_id, knob, current_value, proposed_value, hypothesis, matrix_id,
               baseline_metrics, candidate_metrics, status, created_at)
            VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
            id, strategyId, knob, currentValue, proposedValue, hypothesis, matrixId,
            baselineMetrics != null ? com.jujin.freeway.commons.json.JsonUtils.toJson(baselineMetrics) : null,
            candidateMetrics != null ? com.jujin.freeway.commons.json.JsonUtils.toJson(candidateMetrics) : null,
            "proposed", java.time.Instant.now().toString());
        return id;
    }

    public Optional<Map<String, Object>> findById(String id) {
        var rows = db.query("SELECT * FROM calibration_proposals WHERE id = :id", id)
            .list(Row.class);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rowToMap(rows.get(0)));
    }

    /** 最近 N 条（新→旧）。 */
    public List<Map<String, Object>> listRecent(int limit) {
        return db.query("SELECT * FROM calibration_proposals ORDER BY created_at DESC LIMIT :n", limit)
            .list(Row.class).stream().map(CalibrationProposalStore::rowToMap).toList();
    }

    /** 按状态过滤（审批面吃 proposed）。 */
    public List<Map<String, Object>> listByStatus(String status, int limit) {
        return db.query("SELECT * FROM calibration_proposals WHERE status = :s "
                + "ORDER BY created_at DESC LIMIT :n", status, limit)
            .list(Row.class).stream().map(CalibrationProposalStore::rowToMap).toList();
    }

    /** 审批裁定 — 仅 proposed 可决（一次定型，不可改判）。 */
    public boolean decide(String id, String decision, String decidedBy, String note) {
        if (!List.of("approved", "rejected").contains(decision))
            throw new IllegalArgumentException("decision 必须是 approved|rejected: " + decision);
        return db.execute("UPDATE calibration_proposals SET status = ?, decided_at = ?, "
                + "decided_by = ?, note = ? WHERE id = ? AND status = 'proposed'",
            decision, java.time.Instant.now().toString(), decidedBy, note, id).rows() > 0;
    }

    private static Map<String, Object> rowToMap(Row r) {
        var m = new LinkedHashMap<String, Object>();
        for (String k : List.of("id", "strategy_id", "knob", "current_value", "proposed_value",
                "hypothesis", "matrix_id", "baseline_metrics", "candidate_metrics",
                "status", "created_at", "decided_at", "decided_by", "note")) {
            String v = r.asString(k);
            if (v != null) m.put(k, v);
        }
        return m;
    }
}
