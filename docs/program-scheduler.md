# ProgramScheduler 接缝

> Phase 2 第一步：只定后台程序轮的调度端口，不把 Loop/Goal/Subagent 的策略塞进调度器。
> 当前未装配：没有 ProgramExecutor 实现，也没有 tick driver。

## 模型

- `ProgramTask`：一次待执行的后台轮（taskId/sessionId/source/prompt/runAt/metadata）
- `ProgramResult`：SUCCESS / SKIPPED / FAILED / CANCELLED
- `ProgramExecutor`：实际执行一轮（忙态判断、AgentRunner、结果映射由上层实现）
- `ProgramScheduler`：登记、取消、查询、`tick(now)` 执行到期任务

任务键是 `(sessionId, taskId)`，不同会话可以复用同一个 taskId；同一会话同一 taskId
再次登记表示替换。

## 语义

- 任务一次性到期；执行前从任务表移除，执行后不自动重排
- `tick` 按 `runAt` 升序同步执行；调用方负责放到调度线程/虚拟线程
- 一次 tick 内串行执行；并发 tick 只有在 `ProgramExecutor` 线程安全时才安全
- 单个任务异常（含 Error）映射为 FAILED，不阻断后续任务
- 执行器把用户停止映射为 `CANCELLED`（或抛 `InterruptedException`）；调度器恢复中断位并停止本批
- `cancel(sessionId, taskId)` 只作用于 pending；已认领/执行中的轮次由 ChatRunCoordinator/ChatSessionRuns 停止
- `SKIPPED` 是终态，不会自动重试；Loop 层需要按策略重新 schedule
- Loop 的周期重排、Goal 的预算/验收、Subagent 的生命周期都在上层，不进入调度器

## 不在本接缝内

- 持久化（Loop 需要时由 LoopTaskStore 负责）
- 忙态/审批判断（由 ProgramExecutor 返回 SKIPPED）
- 执行中取消（由 ChatRunCoordinator/ChatSessionRuns 负责）
- 任务数量上限/TTL（由 Loop/Goal/Subagent 各自策略负责）
- 并行 tick/异步 dispatch（Phase 3 有 executor 后再定 claim/execute 模型）
