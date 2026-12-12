# 程序通知收件箱（C7a/C7b/C7c）

> 会话级通知收件箱：保存后台任务终态（Loop / Goal / 异步子代理）的可读通知。
> C7a：模型、存储、HTTP 与会话级联。C7b：子代理终态生产者 + TUI `/notices`。
> C7c：Loop / Goal 自动推进终态接入。

## 模型

`ProgramNotice`：

```text
id, sessionId, source, taskId, status, title, summary, createdAt, readAt
```

- `source`: `loop` / `goal` / `subagent`
- `status`: `success` / `failed` / `cancelled` / `waiting` / `blocked`
- `title` ≤ 200 字符，`summary` ≤ 2000 字符，保留换行/制表并剔除控制字符
- `readAt=0` 未读
- 同一 `(source, taskId)` 合并：保留首次 `id`/`createdAt`；内容或状态变化重置未读，
  完全相同则保留原已读状态

`ProgramNoticeSink` 是生产者发布出口；`ProgramInboxStore implements ProgramNoticeSink`，
`emit` 写失败只告警。

## 子代理终态通知（C7b）

`SubagentTaskManager` 在任务终态（锁外、每任务一次）emit：

| 子代理结果 | 通知 status | title |
|---|---|---|
| SUCCESS | success | 子代理任务完成 |
| FAILED / 执行异常 | failed | 子代理任务失败 |
| TIMEOUT | failed | 子代理任务超时 |
| CANCELLED（stop/中断） | cancelled | 子代理任务已取消 |

- `source=subagent`，`taskId=子代理 taskId`，`id=pn-{taskId}`
- `summary` = answer 或 error + `turns/tools` 摘要（≤2000）
- sink 异常被吞掉，不影响任务终态与 `task_wait`
- `cancelSession` 的取消通知随后由 `clearSession` 清空收件箱

## Loop / Goal 接入（C7c）

**Loop**（`LoopService`，注入可选 Sink）：

- 一次性任务（`intervalMs=0`）的 SUCCESS/FAILED/CANCELLED → success/failed/cancelled
- WAITING（审批挂起等）→ waiting
- 周期任务的普通成功/失败不按轮通知；用户手动停用/删除、会话删除不通知
- `id=pn-loop-{loopId}`、`taskId=loopId`、summary=结果文本或错误

**Goal**（`GoalAutoService`，注入可选 Sink）：

- 自动推进停止/终态才通知：目标 ACHIEVED→success；BLOCKED（预算/连续失败/停滞）→blocked；
  `lastStatus=waiting`→waiting；CANCELLED→cancelled
- 自动继续下一轮不通知；普通对话手动 `goal_update`、目标/会话删除不通知
- `id=pn-goal-{goalId}`、`taskId=goalId`、summary=reason/lastResult
- 同一停止状态（startedAt+status）只发一次；sink 异常只告警

## 会话关闭竞态

- `ChatAgent.clearSession` 先 `closeSession`（迟到 emit 直接丢弃）再 `clear`（删文件）
- `createSession` / 首次活跃 `getOrCreate` 调 `openSession` 恢复接收
- `ProgramInboxStore.clear` 仍删除文件；closed 状态不影响显式 API 读写

## 存储

```text
sessions/inbox/{sessionId}.json
```

- 受 `chat.session.persist` 控制；关闭时只驻内存
- 每会话最多 50 条、保留 7 天；`list` 按 `createdAt` 倒序
- `AtomicWrite` 落盘；写失败回滚缓存并返回错误
- 损坏文件回落空收件箱并告警，不阻塞会话
- 会话 id 只接受 `[A-Za-z0-9._-]{1,64}`
- `ChatAgent.clearSession` 级联清空；`clearCount` 用于 HTTP 返回清除条数

## HTTP

| 方法 | 路径 | 说明 |
|---|---|---|
| `GET` | `/api/program/notices` | `sessionId`（空=当前）、`unreadOnly` |
| `POST` | `/api/program/notices/read` | `noticeId` 为空=全部已读；重复幂等 |
| `DELETE` | `/api/program/notices` | 清空并返回 `cleared` 条数 |

响应：

```json
{"sessionId":"s1","unread":2,"notices":[]}
{"sessionId":"s1","updated":1}
{"sessionId":"s1","cleared":3}
```

归属复用 `ChatAgent` 的 `sessionOwner/sessionAccount`；非法参数 400，不归属 404。
`/api/program/**` 纳入 `ChatAuthFilter` 严格鉴权，`/api/programmatic` 不误判。

## 边界

- 通知是 UI/API 数据，不进入 system prompt，不触发模型轮次或工具
- 不发送跨设备推送
- 不保存完整推理过程，只保存生产者提供的终态标题/摘要
- 列表 API/TUI 默认不自动已读；`/notices read` 才标记
