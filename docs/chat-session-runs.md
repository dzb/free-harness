# 会话运行准入（ChatSessionRuns）

> P0 Infra：会话级单飞、运行状态、停止。目标不是做完整 HarnessHost/队列，
> 而是先修掉“同一会话两个 chat run 并发”和“无法停止/删除在途会话”的正确性问题。

## 1. 问题

旧 chat 链路里：

- `POST /api/chat` / `POST /api/chat/stream`（兼容 GET）直接进入 `ChatAgent.chat`；
  `ChatSessionStore` 只同步消息列表的单次写入，不阻止两个 run 同时跑同一会话。
- 同一会话并发请求会同时 `bumpTurn`、追加 user/assistant 消息、争用工具绑定与
  `ToolRuntime` 的 ThreadLocal 状态，最终 history 交错、结论互相覆盖。
- chat 没有停止入口；前端“停止”只关闭 SSE，服务端继续跑完。
- `clearSession` 不检查活跃运行，可能在 run 写入历史时删掉会话文件。
- 没有统一的地方回答“这个会话现在忙不忙、有没有待审批、能不能删”。

## 2. 设计

### 2.1 准入

`free-harness-app/.../chat/ChatSessionRuns`：

- `tryAcquire(sessionId)` 用 `ConcurrentHashMap.putIfAbsent` 完成“判定 + 占位”；
  返回 `null` 表示已有运行。
- `ActiveRun` 是占位凭据：`bind(Thread)` 绑定执行线程，`cancel()` 置位并 interrupt，
  `close()` 只移除自己的登记（迟到的旧 run 不会误清新 run）。
- 占位有 30 分钟陈旧上限；异常退出留下的孤儿不会永久堵住会话。
- 占位在 `chatInternal` / `resume` / 消息截断（编辑重发）的 `finally` 释放。

### 2.2 未决审批也算占用

chat 入口在准入前检查 `ChatHitlStore.list(sessionId)`：

- 有未决批次 → 直接返回 `BUSY`（POST 409 / SSE error condition=`busy`），
  不创建新 run、不写 history。
- 审批恢复 `resume` 也先占位再 `decide`；如果会话正被另一条 run 占用，
  返回 `BUSY` 且**不消耗**这次审批决策。
- 因此同一会话不会出现“审批挂起 + 新 chat 并行推进”的半批状态。

### 2.3 状态

`ChatAgent.status(sessionId)` 组合两层事实：

```java
record ChatSessionStatus(
    String sessionId,
    boolean busy,            // 有活跃 run
    boolean admitting,       // 保留字段；当前同步形态恒 false
    int pendingHitl,         // 未决审批卡数量
    String activeRunId,
    long startedAt,
    boolean cancelRequested,
    boolean occupied,        // busy || 有未决审批批次
    boolean removable)       // !occupied
```

`GET /api/chat/status?sessionId=&userId=&accountId=` 返回同形 JSON；
不传 `sessionId` 时取当前会话。

### 2.4 停止

`POST /api/chat/stop`：

1. `ChatSessionRuns.cancel(sessionId)` 置 `cancelRequested` 并 interrupt 执行线程；
2. `AgentRunner.Options.cancelled` 在每轮开始、工具批次内、工具批次结束后检查；
3. 阻塞中的 LLM turn 由 `FutureTask.cancel(true)` 打断；
4. 阻塞中的工具预算等待由 `ToolRuntime.executeWithBudget` 捕获 interrupt，
   interrupt worker 后抛 `ToolRuntime.CancelledException`；
5. `AgentRunner` 的失败/超时出口优先返回 `StopReason.CANCELLED`，`ChatAgent.chatReply`
   落“已停止本次回答”；若收尾已产出非空正文，迟到的停止保留正文并返回
   `StopReason.BUDGET_EXHAUSTED`，不把整段回答替换成停止提示。`ChatAgent` finally
   清掉线程中断位并释放占位；`ChatSessionStore.persistSession` 也会在落盘前清一次，
   保证“停止”与“已完成回答”撞车时历史仍能写入。

停止只结束当前 chat run：不清 history、不删会话、不消费未决审批。审批卡仍需
用户批准/拒绝/跳过。

Web 停止按钮先 `POST /api/chat/stop`，再关闭 SSE；TUI 提供 `/stop`（可用于
另一客户端发起的运行）。

### 2.5 删除保护

`ChatAgent.clearSession` 先 `tryAcquire(sessionId)` 占住会话：

- 占不到 → `SessionBusyException`，HTTP 层 409；
- 占到了但有未决审批 → 409，不删；
- 都没有 → 清 `hitlStore`、记忆、block sidecar，finally 释放占位。

消息截断（编辑重发）同样先占位：run 中或有未决审批时返回 409，避免截断正在
写入的历史；归属校验按 `sessionOwner` + 账户，不要求该会话是“当前会话”。

这样“status 看到空闲 → 另一个 chat 抢进来 → 删除/截断”的竞态被消除。

## 3. 边界

- 只覆盖 chat 会话；诊断有 `DiagnosisInFlight`，回测有 `BacktestGuard`，各自单飞。
- 不做排队/插话（Queue/Steer）；忙时直接拒绝。后续若做，准入层是地基。
- 不做多节点/多租户；本机单进程。
- SSE 断连仍不自动停止服务端运行（语义未变）；需要显式 stop。
- 停止对 `AgentRunner` 自由循环、LLM 轮次和工具预算等待是确定性的；chat 内触发的
  诊断/回测子流水线若自身不响应 interrupt，可能继续完成，但会话准入会保持占用直到它返回。

## 4. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/chat/status?sessionId=&userId=&accountId=` | 运行态快照；空白 sessionId 取当前会话 |
| POST | `/api/chat/stop` | body `{sessionId?, userId?, accountId?}`；返回 `{stopped, sessionId, status}` |
| POST | `/api/chat` | 忙/待审批时 409，body `type=BUSY` |
| POST | `/api/chat/stream` | 忙/待审批时发 `error {condition:"busy"}`；message 走 JSON body，兼容 GET query |
| DELETE | `/api/chat/session` | 占用时 409，带 `status` |
| POST | `/api/chat/session/truncate` | 编辑重发：按 `content` 定位（同内容时用 `index` 作为 hint）；无匹配 404；`index` 单独传仍兼容旧客户端；run/待审批时 409；响应 `persisted=false` 表示主消息文件未落盘，服务端已回滚内存视图（与磁盘旧快照一致），前端仍保留落盘告警 |
| POST | `/api/chat/session/regenerate` | 从最后一条 user 起截断（重新生成），返回 `message`/`attachmentIds`/`persisted` 供客户端重发；LLM 未就绪 503、无 user/未知会话 404、run/待审批 409；`persisted=false` 同样回滚内存并提示 |

## 5. 测试

- `ChatSessionRunsTest`：同会话单飞、取消幂等、释放后可重新占位、未知会话 idle。
- `AgentRunnerTest.cancellationBeforeFirstTurnReturnsCancelled`：取消信号在首轮前生效，不调用 LLM。
- `AgentRunnerTest.cancellationInterruptsBlockedTurn`：阻塞中的 LLM 轮被 interrupt 后返回 CANCELLED。
- `AgentRunnerTest.wrapupTimeoutChecksCancellationBeforeReportingTimeout`：收尾超时与停止撞车时返回 CANCELLED。
- `AgentRunnerTest.completedWrapupAnswerIsKeptEvenIfCancelledLate`：迟到取消不丢已产出的非空收尾正文。
- `AgentRunnerTest.cancelledEmptyWrapupAnswerReturnsCancelled`：收尾只有空白正文且已取消时返回 CANCELLED。
- `ChatPanel.spec.ts`：truncate/regenerate `persisted=false` 显示落盘警告；`persisted=true` 不误报并断言对应 API 真被调用；regenerate 另覆盖缺字段按成功处理。
- `AgentAppSmokeTest`：完整容器下未知会话 404、已有消息但不匹配 404；truncate 200
  响应包含 `persisted:true` / `truncatedFrom:"content"`，并断言消息真的截掉；
  `index` 旧路径返回 `truncatedFrom:"index"`；regenerate 成功返回
  `message`/`persisted:true`；truncate content 分支用同名 `.tmp` 目录确定性注入
  `persisted:false`，并断言磁盘仍是旧快照。
- `AgentAppSmokeTest`：`/api/chat/status` 与 `/api/chat/stop` 路由可用，空闲 stop 返回 `stopped=false`。
- 前端 `ChatPanel.spec.ts`：停止按钮会调用 `/api/chat/stop` 并关闭 SSE。

## 6. 后续

- Queue/Steer（solon-ai `BusyPolicy` / `SteerInterceptor`）——依赖本层的占位与代际。
- 诊断/回测的运行也纳入同一套 `RunHandle` + `/api/runs/status`（目前各自单飞）。
- 多节点/多租户时再引入 owner/forwarding；本层刻意不提前做。

## 运行中补充

运行中插话（`POST /api/chat/steer`）复用本层的 `ActiveRun` 邮箱，不改变单飞语义：
同一会话仍只有一条 run；插话进入当前 run 的下一个推理边界，不新起 run。
详见 [chat-steer.md](chat-steer.md)。

## 排队

运行中排队（`POST /api/chat/queue`）由独立的 `ChatQueue` 保存「当前 run 结束后执行」
的一条消息；准入层仍保证同一会话单飞。停止会同时取消当前 run 与队列。
详见 [chat-queue.md](chat-queue.md)。
