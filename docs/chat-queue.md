# 会话排队（Queue）

运行中的回答还没结束时，用户往往已经想好下一句。准入层（
[chat-session-runs.md](chat-session-runs.md)）默认直接 409 `BUSY`；Queue 把这句话
收下，**当前 run 结束后自动执行**，仍然保持同一会话单飞。

```mermaid
sequenceDiagram
  participant U as 用户
  participant A as ChatAgent
  participant Q as ChatQueue
  participant L as LLM
  U->>A: POST /api/chat/queue
  A->>Q: 存入一条 QUEUED（单会话 1 条）
  A-->>U: 202 {queueId}
  Note over A,L: 当前 run 继续
  A->>Q: finally: claim → RUNNING
  A->>L: 虚拟线程执行排队消息（无 SSE）
  L-->>A: 完整回答
  A->>A: 写入会话历史
  U->>A: GET /api/chat/queue → done
  U->>A: GET /api/chat/history → 刷新
```

## 语义

- **只在有活跃 run 时受理**：没有活跃 run（含审批挂起）返回 409 `no_active_run`；
  客户端应正常发消息，而不是排队。
- **单会话一条**：已有 `QUEUED` / `RUNNING` 时再排返回 409 `queue_full`；
  `DONE/FAILED/CANCELLED` 可被下一条覆盖。
- **不新起并发 run**：排队消息在当前 run 的 `finally` 里 claim，再在虚拟线程中
  走正常 `ChatAgent.chat`；准入层仍保证同一会话单飞。
- **执行结果写会话历史**：排队 run 没有 SSE，客户端轮询状态后刷新历史。
- **停止会取消排队**：`POST /api/chat/stop` 同时取消当前 run 与队列；
  清空会话也会取消并清理队列。
- **不跨重启**：队列在内存；服务重启后未执行的排队消息丢失。
- **附件**：API 可带 `attachmentIds`；Web 队列入口暂只支持文本（有待上传附件时禁用）。

## API

```http
POST /api/chat/queue
Content-Type: application/json

{"sessionId":"sess_xxx","message":"等我回来再看估值","userId":"local","accountId":"default"}
```

- `202`：`{queued:true, sessionId, queueId, position:1}`
- `400`：空消息 / 超过 2000 字符
- `404`：会话不属于当前用户/账户
- `409`：`no_active_run` / `queue_full`

```http
GET /api/chat/queue?sessionId=sess_xxx&userId=local&accountId=default
```

- `200`：`{queued, sessionId, queueId?, state, preview?, createdAt?, error?}`
- `state`：`queued | running | done | failed | cancelled`
- 无队列：`{queued:false, sessionId}`

```http
DELETE /api/chat/queue?sessionId=sess_xxx&userId=local&accountId=default
```

进行中转 `cancelled`；终态清理条目。返回 `{cleared:boolean}`。

## Web 行为

- 运行中显示 `⏳ 排队`（与 `💬 插话` 并列）；提交后本地显示
  `[排队] ...` 和 `⏳ 已排队…` 占位。
- 每 2 秒轮询 `GET /api/chat/queue`；`running` 时提示后台执行；
  `done` 后调用 `restoreHistory()` 显示真实回答，并 `DELETE` 清理状态。
- `failed/cancelled` 时把原文放回输入框，避免丢字。
- 页面刷新会丢失本地轮询，但服务端排队/执行仍在继续；回答完成后刷新历史可见。

## 边界与风险

- **无流式输出**：排队 run 使用后台线程，不能推送 SSE；用户只能看到
  「执行中」占位，完成后刷新。需要流式排队要另做 job/stream 协议。
- **等待上限 15 分钟**：执行线程每 500ms 重试 `BusyResponse`（例如审批挂起），
  超时落 `failed: queue_wait_timeout`。
- **审批挂起期间**：有未决审批时不 claim 队列；最后一张审批卡续跑结束后由
  `ChatAgent.resume` 的 finally 触发，避免后台队列线程空等 15 分钟。
- **不是跨客户端队列**：单会话单条；多客户端同时排队时只有一个成功。
- **不清空输入**：失败时 Web 把原文放回输入框；成功由历史恢复。
- **与 Steer 独立**：Steer 改当前 run；Queue 是当前 run 结束后的一条新消息。
  同一会话可以「先插话、再排队」，两者不共享邮箱。
- **TUI**：TUI 对话是同步阻塞，没有排队输入入口；可让 Web/API 排队，结果仍写同一
  会话历史，TUI 刷新/重新进入后可见。

## 测试

- `ChatQueueTest`：单条/QUEUED→RUNNING→DONE/FAILED、取消、清理、预览上限。
- `AgentAppSmokeTest`：无活跃 run 时 `POST /api/chat/queue` 409；GET 返回
  `queued:false`。
- `ChatPanel.spec.ts`：运行中点击排队 POST、显示占位、请求体包含消息。
