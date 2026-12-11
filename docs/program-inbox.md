# 程序通知收件箱（C7a）

> 会话级通知收件箱：保存后台任务终态（Loop / Goal / 异步子代理）的可读通知。
> C7a 只做模型、存储、HTTP 与会话级联；生产者接入（C7b）、TUI（C7b）、
> Loop/Goal 接入（C7c）留后续切片。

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

`ProgramNoticeSink` 是后续生产者的发布出口；C7a 只定义接口。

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
- 生产者接入前（C7a）收件箱只会由 API 测试或后续切片写入
