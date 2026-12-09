# TUI 状态行

每次命令/每轮对话结束后，TUI 在正文下方打印一行状态，吸收 jujin-local TUI 的
「命令后状态栏」布局，但不做固定底栏/备用屏，保留原生 scrollback。

## 显示

```text
● local · 会话 sess_ab12cd34 · 待审批 2 · 排队 1（执行中） · 插话 1 · /help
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
| `/help` | 固定提示 | 命令入口 |

## 刷新策略

- 启动后、每条命令/每轮对话后调用 `printStatusBar`；
- 在线时每条命令重新取（审批/排队会变化）；
- 离线时 5s 内复用失败快照，避免每条命令等两个 2s 超时；
- 状态请求超时 2s，失败不打印错误，不阻塞命令；
- `/quit` 不打印。

## 实现

- `TuiStatusLine`：纯函数 `Snapshot → 一行文本`，单测覆盖在线/离线/计数/会话缩写；
- `TuiMain.fetchStatusSnapshot`：两个轻量 GET（status + queue）+ 本地账户/会话；
- `TuiMain.printStatusBar`：`DIM` 输出，保持与正文的视觉层级。

## 边界

- 只显示汇总，不替代 `/status`（LLM/联网/数据详细状态仍在 `/status`）；
- 不做固定底栏/TUI 全屏，不改变现有 scrollback 与输入模型；
- 后端不可达时只提示离线，不自动重连（命令照常会报连接错误）。
