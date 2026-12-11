# ChatRunCoordinator（Phase 4）

> 会话运行控制的第一刀：把准入、队列、插话、停止从 `ChatAgent` 抽成独立对象。
> HITL 审批、journal、SSE 投递仍留在 `ChatAgent`，下一刀再抽。

## 职责

`ChatRunCoordinator` 持有：

- `ChatSessionRuns`：每会话单飞、停止信号、插话邮箱
- `ChatQueue`：单会话一条排队消息
- 当前线程的 `ActiveRun` ThreadLocal

对外 API：

```text
tryAcquire(sessionId)        -- 占会话；null = 忙
active(sessionId)            -- 当前 run
current()                    -- 当前线程的 run
clearCurrent()
status(sessionId)            -- busy/runId/startedAt/cancelRequested/pendingSteers
stop(sessionId)              -- 取消排队 + 当前 run
steer(sessionId, text)       -- 运行中插话
enqueue(QueuedMessage)       -- 运行中排队
queueStatus(sessionId)
claimQueued(sessionId)       -- 当前 run 收尾后取一条
newQueueId()
completeQueued/failQueued/cancelQueued/clearQueue
queueCancelled(queueId)
```

## 不搬的东西

- `ChatHitlStore`、审批模式：仍在 `ChatAgent`
- 运行旁路 journal、SSE：仍在 `ChatAgent`
- 排队消息执行循环：仍在 `ChatAgent`（只通过 coordinator 取/完成队列）
- 会话归属/账户校验：handler 层

## 兼容策略

- `ChatAgent` 的公开方法名与语义保持（`stop/steer/enqueue/queueStatus/clearQueue/status`），
  返回 record 类型迁到 `ChatRunCoordinator`；handlers 只依赖 accessor
- 现有 660 测试作为 characterization；新增 coordinator 直接测试
- 不做一次性大重构；HITL/journal 下一个 Phase 4 切片
