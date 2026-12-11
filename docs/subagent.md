# 只读子代理（Phase 6）

> 对话里把一段独立的只读研究委托给子代理：子代理有独立的 system/历史/工具循环，
> 用完即走，不污染父会话历史，也不允许写操作。

## 范围

- 同步 `task` 工具：父回合等待子代理完成，返回子代理结论
- 子代理工具面只选只读能力；`ApprovalScope(READONLY)` 是第二道硬保险
- 不给子代理 `subagent` 能力（禁止递归委派）
- `task_start/task_wait/task_stop`（后台并行、每会话 2 并发）

## 子代理画像

`SubagentProfile.SPEC`：

```text
quotes, market-data, fundamentals, web-research,
diagnosis-history, research-reports, macro, moneyflow, data-router
```

- `deniedTools` 额外剔除写工具（backfill/ensure/rebuild/sync/refresh/audit 等）
- `ApprovalScope(READONLY)`：即使模型漏调用写工具，ToolRuntime 也会直接拒绝
- 预算：4 轮 / 12 万字符历史 / 180 秒墙钟；工具等待上限 200 秒
- 子代理在虚拟线程中跑，父线程的 `ToolRuntime` 守卫 ThreadLocal 不被污染

## 接口

`ChatAgent.runSubagent(prompt, sessionId, accountId)`：

- 构造子 `AgentRunner`（复用 LlmTurnChat / ToolRuntime / AbilityRegistry）
- 不传父历史；只传子代理 preamble + 任务
- 父 run 取消信号透传为子代理 cancellation
- 返回 `SubagentResult(answer, status, turns, tools, error)`

## 异步任务（C5）

| 工具 | 参数 | 说明 |
|---|---|---|
| `task_start` | `prompt` | 立即返回 `{taskId, status:"queued"}` |
| `task_wait` | `task_id`；`timeout_seconds`（1–200，默认 60） | 等终态；超时返回当前 `status`（排队=queued、执行中=running），**不取消**任务 |
| `task_stop` | `task_id` | 排队中直接取消、执行中中断；终态原样返回（幂等） |

边界：

- 每会话最多 8 个未终态任务、最多 2 个并发；满额返回明确错误
- 终态结果保留 30 分钟（`SubagentTaskManager` 启动新任务时顺带清理）；纯内存、不跨重启
- 不绑定父 chat turn 生命周期：`task_start` 走 detached 执行，父 run 结束/被停止都不影响；
  只有 `task_stop` 或清空会话（`clearSession` 级联 `cancelSession`）会取消
- 子代理仍为 READONLY、不写父历史
- `task_wait` 工具超时 200s；`task_start/task_stop` 为快速操作

`SubagentAbility.task`（同步）：

| 参数 | 说明 |
|---|---|
| `prompt` | 必填，委托给子代理的任务/问题 |

- 工具标记 `readOnly`，超时 200 秒（子代理自身 180 秒 + 余量）
- 成功返回 `{taskId:"", status, answer, turns, tools, error}`；失败返回中文错误
- `task` 不写父会话历史

## 边界

- 异步任务纯内存、不跨重启；不做子会话持久化、不做主动通知
- 子代理无 HITL 暂停：需要审批的写工具直接被 READONLY 拒绝
- 不做子代理工具调用轨迹嵌套展示（父 tool trace 只显示 task 结果摘要）
