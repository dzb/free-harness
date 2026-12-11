# 只读子代理（Phase 6）

> 对话里把一段独立的只读研究委托给子代理：子代理有独立的 system/历史/工具循环，
> 用完即走，不污染父会话历史，也不允许写操作。

## 范围

- 同步 `task` 工具：父回合等待子代理完成，返回子代理结论
- 子代理工具面只选只读能力；`ApprovalScope(READONLY)` 是第二道硬保险
- 不给子代理 `subagent` 能力（禁止递归委派）
- `task_start/task_wait/task_stop`（后台并行）留 Phase 6b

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

`SubagentAbility.task`：

| 参数 | 说明 |
|---|---|
| `prompt` | 必填，委托给子代理的任务/问题 |

- 工具标记 `readOnly`，超时 200 秒（子代理自身 180 秒 + 余量）
- 成功返回 `{status, answer, turns, tools}`；失败返回中文错误
- `task` 不写父会话历史

## 边界

- 不做异步任务、不做子会话持久化、不做通知
- 子代理无 HITL 暂停：需要审批的写工具直接被 READONLY 拒绝
- 不做子代理工具调用轨迹嵌套展示（父 tool trace 只显示 task 结果摘要）
