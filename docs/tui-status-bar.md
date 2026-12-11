# TUI 状态行

每次命令/每轮对话结束后，TUI 在正文下方打印一行状态，吸收 jujin-local TUI 的
「命令后状态栏」布局，但不做固定底栏/备用屏，保留原生 scrollback。

## 显示

```text
● local · 会话 sess_ab12cd34 · 待审批 2 · 排队 1（执行中） · 插话 1 · 通知 3 · /help
```

| 段 | 来源 | 说明 |
|---|---|---|
| `● / ○` | `/api/chat/status` 是否可达 | 不可达显示 `○ 离线 · /help` |
| 账号 | TUI 当前账户 | `default` 显示为 `local` |
| 会话 | `activeSessionId` | 空 = `未建立`；超过 18 字符截断 |
| 运行中 | status.busy | 只在有活跃 run 时出现 |
| 待审批 | status.pendingHitl | 未决审批卡数 |
| 排队 | `/api/chat/queue` | `queued`/`running` 记为 1；running 标“执行中” |
| 插话 | status.queuedSteers | 只有 >0 时出现 |
| 通知 | `/api/program/notices` 的 `unread` | 只有 >0 时出现；接口失败保留上一快照值（首次 0）；无会话不发请求 |
| `/help` | 固定提示 | 命令入口 |

## 刷新策略

- 启动时同步取一次，确定首屏在线/审批状态；
- 启动后后台虚拟线程每 **1.5s** 刷新快照；`printStatusBar` 只读缓存，
  **不在命令/对话路径里发 HTTP**；
- 对话结束本地先把 busy 清掉，避免 poller 下一次刷新前误报“运行中”；
- 离线时 5s 内复用失败快照，避免后台线程频繁等两个 2s 超时；
- 状态请求超时 2s，失败不打印错误，不阻塞命令；
- `/quit` 不打印。

## 实现

- `TuiStatusLine`：纯函数 `Snapshot → 一行文本`，单测覆盖在线/离线/计数/通知/会话缩写；
- `TuiStatusController.fetchSnapshot`：轻量 GET（status + queue + program notices）+ 本地账户/会话；
- `TuiStatusController.startPoller`：启动时同步一次，之后虚拟线程每 1.5s 更新；
- `TuiStatusController.printStatusBar`：只读快照 + `DIM` 输出，不在对话结束路径发请求；
- `TuiStatusController.markChatFinished`：对话结束本地清 busy。

## /notices（C7b）

- `/notices`：列表（不自动已读）；显示未读/总数、状态图标/颜色、标题、相对时间、摘要首行（≤120）
- `/notices read`：全部已读；`/notices read <id>`：单条已读
- `/notices clear`：清空
- HTTP 失败只打印错误，不打断 REPL；无会话提示“尚未建立会话”

## 边界

- 只显示汇总，不替代 `/status`（LLM/联网/数据详细状态仍在 `/status`）；
- 不做固定底栏/TUI 全屏，不改变现有 scrollback 与输入模型；
- 后端不可达时只提示离线，不自动重连（命令照常会报连接错误）。
