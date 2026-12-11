package com.jujin.harness.app.chat.program;

import java.util.List;

/**
 * 会话后台程序轮调度端口。
 *
 * <p>Phase 2 只定义接缝：任务一次性到期，{@link #tick(long)} 同步执行所有到期任务；
 * 调用方负责把 tick 放在调度线程/虚拟线程上。Loop 的周期重排、Goal 的预算和
 * Subagent 的生命周期都在上层实现，不把策略塞进调度器。
 *
 * <p>任务键是 {@code (sessionId, taskId)}：不同会话可以复用同一个 taskId。
 * {@link #cancel} 只作用于尚未执行的 pending 任务；已经认领并正在执行的任务
 * 由 ChatRunCoordinator / ChatSessionRuns 负责停止，调度器不持有取消句柄。
 * ProgramExecutor 应把用户停止映射为 {@link ProgramResult.Status#CANCELLED}（或抛
 * InterruptedException）；tick 见到 CANCELLED 会停止本批，剩余到期任务留在 pending。
 *
 * <p>tick 语义：一次 tick 内按 runAt 串行执行，执行前先从任务表移除；
 * 并发 tick 只有在 {@link ProgramExecutor} 线程安全时才安全。若单个任务返回
 * SKIPPED，它是终态，不会自动重试；Loop 层需要按策略重新 schedule。
 */
public interface ProgramScheduler {
    /** 登记任务；同一 (sessionId, taskId) 替换旧任务。 */
    void schedule(ProgramTask task);

    /** @return false = 任务不存在 */
    boolean cancel(String sessionId, String taskId);

    /** 删除某会话尚未执行的 pending 任务。 */
    void cancelSession(String sessionId);

    /** 某会话尚未执行的任务，按 runAt 升序。 */
    List<ProgramTask> pending(String sessionId);

    /**
     * 原子取出所有 runAt <= now 的任务（runAt 升序），任务从调度器移除；
     * 执行责任交给调用方（Loop 等异步运行时用）。与 {@link #tick(long)} 不同，
     * 它不经过 {@link ProgramExecutor}，也不会因为某个任务取消而停批。
     */
    List<ProgramTask> claimDue(long nowMillis);

    /**
     * 执行所有 runAt <= now 的任务（runAt 升序），执行前（认领时）从调度器移除。
     * 单个任务异常映射为 FAILED，不影响后续任务；CANCELLED/InterruptedException
     * 恢复中断位（若适用）并停止本批，剩余到期任务留在 pending。
     */
    List<ProgramRun> tick(long nowMillis);

    record ProgramRun(ProgramTask task, ProgramResult result) {}
}
