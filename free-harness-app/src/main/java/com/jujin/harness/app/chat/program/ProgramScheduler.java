package com.jujin.harness.app.chat.program;

import java.util.List;

/**
 * 会话后台程序轮调度端口。
 *
 * <p>Phase 2 只定义接缝：任务一次性到期，{@link #tick(long)} 同步执行所有到期任务；
 * 调用方负责把 tick 放在调度线程/虚拟线程上。Loop 的周期重排、Goal 的预算和
 * Subagent 的生命周期都在上层实现，不把策略塞进调度器。
 */
public interface ProgramScheduler {
    /** 登记任务；同一 taskId 替换旧任务。 */
    void schedule(ProgramTask task);

    /** @return false = 任务不存在 */
    boolean cancel(String taskId);

    /** 删除某会话的全部任务。 */
    void cancelSession(String sessionId);

    /** 某会话尚未执行的任务，按 runAt 升序。 */
    List<ProgramTask> pending(String sessionId);

    /**
     * 执行所有 runAt <= now 的任务（runAt 升序），执行后从调度器移除。
     * 单个任务异常映射为 FAILED，不影响后续任务。
     */
    List<ProgramRun> tick(long nowMillis);

    record ProgramRun(ProgramTask task, ProgramResult result) {}
}
