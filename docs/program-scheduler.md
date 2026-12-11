# ProgramScheduler 接缝

> 后台程序轮的调度端口，不把 Loop/Goal/Subagent 的策略塞进调度器。
> 已装配：ChatModule 提供 `SessionProgramScheduler` + `LoopProgramExecutor`，
> `LoopService` 经 `claimDue` 领取任务并在虚拟线程执行（15s tick）。

## 模型

- `ProgramTask`：一次待执行的后台轮（taskId/sessionId/source/prompt/runAt/metadata）
- `ProgramResult`：SUCCESS / SKIPPED / WAITING / FAILED / CANCELLED
- `ProgramExecutor`：实际执行一轮（忙态判断、AgentRunner、结果映射由上层实现）
- `ProgramScheduler`：登记、取消、查询、`tick(now)` 执行到期任务

任务键是 `(sessionId, taskId)`，不同会话可以复用同一个 taskId；同一会话同一 taskId
再次登记表示替换。

## 语义

- 任务一次性到期；执行前从任务表移除，执行后不自动重排
- `tick` 按 `runAt` 升序同步执行；调用方负责放到调度线程/虚拟线程
- `claimDue` 原子取出到期任务、不执行，交给 Loop 等异步运行时自行派发；
  认领前检查线程中断位，中断时不认领（任务留在 pending）
- 一次 tick 内串行执行；并发 tick 只有在 `ProgramExecutor` 线程安全时才安全
- 单个任务异常（含 Error）映射为 FAILED，不阻断后续任务
- 执行器把用户停止映射为 `CANCELLED`（或抛 `InterruptedException`）；调度器恢复中断位并停止本批。
  当前 Loop 适配器只有抛中断才产生 CANCELLED，ChatAgent 的普通「已停止」文本仍按成功处理
- 执行器把「等待人工审批」映射为 `WAITING`：调度器只记录结果，不重试；
  Loop 层见到后停用任务，等用户处理后用 `loop_update` 重新启用
- `cancel(sessionId, taskId)` 只作用于 pending；已认领/执行中的轮次由 ChatRunCoordinator/ChatSessionRuns 停止
- `SKIPPED` 是终态，不会自动重试；Loop 层需要按策略重新 schedule
- Loop 的周期重排、Goal 的预算/验收、Subagent 的生命周期都在上层，不进入调度器

## 不在本接缝内

- 持久化（Loop 需要时由 LoopTaskStore 负责）
- 忙态/审批判断（由 ProgramExecutor 返回 SKIPPED / WAITING）
- 执行中取消（由 ChatRunCoordinator/ChatSessionRuns 负责）
- 任务数量上限/TTL（由 Loop/Goal/Subagent 各自策略负责）
- 异步派发策略（Phase 3 已定：Loop 用 `claimDue` + 可关闭虚拟线程执行器，
  `LoopService.stop()` 在容器 stop 时中断在途任务）
