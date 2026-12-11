# 对话流事件（SAEP Phase 0）

> 状态：Phase 0 已落地。SSE 同时输出 SAEP 信封与旧版扁平字段；TUI/ACP 适配器待后续。

## 信封

```json
{
  "event": "message.delta",
  "sessionId": "sess_x",
  "runId": "run_...",
  "reasonId": "run_...",
  "agentName": "chat",
  "timestamp": 1771123456789,
  "payload": { "index": 0, "delta": "你好" },
  "status": "block_delta",
  "index": 0,
  "text": "你好"
}
```

- `runId`：**一次 SSE 响应**的 id；与 `/api/chat/status` 的 `activeRunId`、journal 的
  `r-...` 不是同一命名空间（Phase 0 暂不对齐）
- `reasonId`：同一推理轮次；Phase 0 暂等于 `runId`，后续子代理/多轮可分裂
- `taskId`：预留给子代理任务；工具事件不占用它，工具调用 id 在 `payload.callId`
- `sessionId`：已有会话会下发；新会话第一条消息在服务端建会话前可能缺席，Phase 1 补
- 旧字段（`status/index/text/...`）在迁移期保留，TUI 和旧客户端无需同步升级

## 事件

| event | 旧 status | 说明 |
|---|---|---|
| `system.reset` | `reset` | 恢复流重新开始 |
| `system.start` | `start` | 运行开始 |
| `message.start` | `block_start` + `text` | 首个正文增量前建块 |
| `message.delta` | `block_delta` | 正文增量 |
| `tool.start` | `block_start` + `tool_use` | 工具调用 |
| `tool.end` | `block_start` + `tool_result` | 工具结果 |
| `usage.update` | `usage` | token 用量 |
| `run.result` | `result` | 最终响应 |
| `run.error` | `error` | 运行错误 |
| `system.done` | `done` | 流结束（初始流与 HITL 续流都会在 finally 发） |

## payload 字段

| event | payload |
|---|---|
| `message.start` | `index` |
| `message.delta` | `index`, `delta` |
| `tool.start` | `index`, `callId`, `name`, `args` |
| `tool.end` | `index`, `callId`, `name`, `result`, `isError`, `elapsedMs` |
| `usage.update` | `prompt`, `cacheHit`, `completion` |
| `run.result` | `data`（与旧 `data` 同一响应对象） |
| `run.error` | `message`, `condition` |

`isError` 仅在工具状态为 `OK` 时为 false；`TIMEOUT/FAILED/EMPTY/SKIPPED` 均为 true，旧字段 `toolStatus` 保留原始枚举。Phase 0 中 `agentName` 固定为 `chat`，`reasonId` 暂等于 `runId`；Phase 1 接子代理时再拆分。

## 代码边界

- `app/chat/event/ChatEvent`：信封与 `toWire()`
- `ChatEvents`：事件名、payload、旧字段的唯一映射点
- `ChatEventSink`：传输适配接口
- `SseChatEventSink`：SSE 实现
- `ChatPanel.vue` / `utils/diagnosisFormat.ts`：优先消费 `event/payload`，无 `event` 时继续走旧字段
- 当前迁移期每帧同时带 `payload.*` 与旧扁平字段，体积约 2–3 倍；Phase 1 客户端全部切换后移除重复字段
- 旧字段缺省回退：SAEP payload 缺 `delta` 时读取旧 `text`；工具失败状态同时进入 `isError` 与 `toolStatus`

后续 Loop、Goal、Subagent 只向 `ChatEventSink` 发事件，不再直接拼 SSE JSON。ACP/TUI 适配器接入时复用同一套事件。
