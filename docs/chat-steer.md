# 运行中插话（Steer）

长时间诊断/工具循环进行时，用户常常想补一句「重点看风险」「别用后复权」。
此前 HTTP 是同步的，会话准入（[chat-session-runs.md](chat-session-runs.md)）会直接
409 `BUSY`，这句话只能等回答完再发——但那时语境已经变了。

Steer 把这类补充送进**当前运行**的下一个推理边界，不新起一轮、不重跑工具。

```mermaid
sequenceDiagram
  participant U as 用户
  participant A as ChatAgent
  participant R as AgentRunner
  participant L as LLM
  U->>A: POST /api/chat/steer
  A->>A: ActiveRun.steer(text) 入邮箱
  R->>L: 第 1 轮（不注入）
  L-->>R: tool_calls
  R->>R: 执行工具，tool_calls 闭合
  R->>R: 第 2 轮开始 drain 邮箱
  R->>L: + user「[用户实时补充] ...」
  L-->>R: 结合补充继续
```

## 语义

- **显式动作**：Web 运行中输入框保持可用，回车或 `💬 插话` 调 `POST /api/chat/steer`；
  不点就不插，默认没有运行中输入。
- **只进当前 run**：插话写入 `ChatSessionRuns.ActiveRun` 的邮箱，由 `AgentRunner`
  在每轮开始时取走；不创建新 run、不写会话历史、不落盘。
- **下一推理边界生效**：第 1 轮不注入（保留初始提示词采样）；之后在上一批
  `tool_calls` 已全部闭合后注入，避免产生悬空 call id。
- **零持久化**：插话不写入 `ChatSessionStore`，刷新页面/重启后消失；Web 本地显示的
  `[插话] ...` 只是本轮可见标记。
- **不绕过审批**：插话只是用户消息，不改变工具权限、审批模式或 `alwaysAsk`。

## 上限

| 项 | 值 | 位置 |
|---|---|---|
| 单条字符 | 2000 | `ChatSessionRuns.MAX_STEER_CHARS` |
| 单 run 邮箱 | 5 条 | `ChatSessionRuns.MAX_STEERS` |
| 注入前缀 | `[用户实时补充] ` | `AgentRunner` |
| 生效轮次 | `turn > 1` | `AgentRunner` |

超限返回 `steer_queue_full` / `message_too_long`；run 已停止或不存在返回
`no_active_run`。停止（`POST /api/chat/stop`）会清空邮箱。

## API

```http
POST /api/chat/steer
Content-Type: application/json

{"sessionId":"sess_xxx","message":"重点看风险","userId":"local","accountId":"default"}
```

- `200`：`{steered:true, sessionId, queuedSteers, status}`
- `400`：空消息 / 超过 2000 字符
- `404`：会话不属于当前用户/账户
- `409`：没有活跃 run（含审批挂起期间）、邮箱已满

`GET /api/chat/status` 新增 `queuedSteers`（当前邮箱条数）。Web 在运行中显示插话按钮；
TUI 仍是同步阻塞，可在另一个客户端调 API 插话。

## 边界与已知竞态

- **收尾竞态**：如果插话在最后一轮 LLM 调用之后才到，run 可能已经不再取邮箱；
  返回 `steered:true` 但本轮可能未生效。插话是补充，不是保证送达的队列。
- **附件**：插话不带附件；Web 在有待上传附件时禁用插话，先发送附件消息。
- **不是排队**：Steer 改当前 run；Queue 是当前 run 结束后自动执行的下一条消息，
  见 [chat-queue.md](chat-queue.md)。不调用排队接口时，busy 时发新消息仍按准入层
  原语义拒绝（`BUSY`/409）。
- **不是协作**：同一会话仍然单飞；插话只面向当前 run 的用户补充，不支持多用户共享。

## 观测

- `AgentRunner` 注入时打 `AgentRunner injects N steer message(s) at turn T`。
- `ChatAgent.steer` 的拒绝原因经 API 返回，不写审计（不是工具/审批动作）。
- `GET /api/chat/status` 的 `queuedSteers` 可用于前端显示积压。

## 测试

- `ChatSessionRunsTest`：入队/取空顺序、空白与超长拒绝、邮箱上限、停止/关闭清空。
- `AgentRunnerTest`：第 1 轮不注入、第 2 轮注入并带前缀；插话源异常不中断主流程。
- `AgentAppSmokeTest`：无活跃 run 时 `POST /api/chat/steer` 返回 409。
- `ChatPanel.spec.ts`：运行中输入可用、点击插话 POST 并本地标记。
