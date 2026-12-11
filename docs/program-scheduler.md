# ProgramScheduler 接缝

> Phase 2 第一步：只定后台程序轮的调度端口，不把 Loop/Goal/Subagent 的策略塞进调度器。

## 模型

- `ProgramTask`：一次待执行的后台轮（taskId/sessionId/source/prompt/runAt/metadata）
- `ProgramResult`：SUCCESS / SKIPPED / FAILED
- `ProgramExecutor`：实际执行一轮（忙态判断、AgentRunner、结果映射由上层实现）
- `ProgramScheduler`：登记、取消、查询、`tick(now)` 执行到期任务

## 语义

- 任务一次性到期；执行后移除
- 同一 `taskId` 再次登记表示替换
- `tick` 按 `runAt` 升序同步执行；调用方负责放到调度线程/虚拟线程
- 单个任务异常映射为 FAILED，不阻断后续任务
- Loop 的周期重排、Goal 的预算/验收、Subagent 的生命周期都在上层，不进入调度器

## 不在本接缝内

- 持久化（Loop 需要时由 LoopTaskStore 负责）
- 忙态/审批判断（由 ProgramExecutor 返回 SKIPPED）
- 并发策略（由调用方或后续 ChatRunCoordinator 决定）
