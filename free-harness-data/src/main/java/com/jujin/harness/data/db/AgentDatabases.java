package com.jujin.harness.data.db;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.data.DataLayout;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * agent 级库连接 — experiments.db（回测 runs + 假设验证账本）与
 * diagnosis/search.db（诊断 FTS 派生索引，真源是 JSONL 文件）。
 * AccountDbManager 同款惯例：懒打开 + 缓存；进程退出统一关闭。
 *
 * <p>替代原 UserDatabases（registry.db 已取消，2026-11-07）：账号注册并入
 * accounts/{id}.db 的 account_info，实验类数据归 agent 而非 OS 用户——
 * 一个 agent 服务所有 OS 用户，实验闭环（回测对照/验证单）是 agent 的认知。
 */
public class AgentDatabases {

    private volatile Database experiments;
    private volatile Database diagnosisIndex;

    @Inject
    public AgentDatabases() { }

    /** 实验库连接（懒打开）：backtest_runs + invalidation_tickets。 */
    public Database experiments() {
        Database d = experiments;
        if (d != null) return d;
        synchronized (this) {
            if (experiments == null)
                experiments = open(DataLayout.experimentsDb());
            return experiments;
        }
    }

    /** 诊断 FTS 索引库连接（懒打开；索引可重建，坏了删文件即可）。 */
    public Database diagnosisIndex() {
        Database d = diagnosisIndex;
        if (d != null) return d;
        synchronized (this) {
            if (diagnosisIndex == null)
                diagnosisIndex = open(DataLayout.diagnosisIndexDb());
            return diagnosisIndex;
        }
    }

    private static Database open(Path file) {
        try {
            Files.createDirectories(file.getParent());
        } catch (Exception ignored) { }
        return Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + file + "?journal_mode=WAL&synchronous=NORMAL&busy_timeout=60000",
            "sa", ""));
    }

    public void close() {
        synchronized (this) {
            for (Database d : new Database[]{experiments, diagnosisIndex}) {
                if (d != null) {
                    try { d.close(); } catch (Exception ignored) { }
                }
            }
            experiments = null;
            diagnosisIndex = null;
        }
    }
}
