# 会话目标 v2（Phase 5）

> v1 是用户驱动的目标状态机；v2 增加**可选的后台自动推进**，但默认不开启。
> 复用 `ProgramScheduler` 与 `ProgramExecutor`，不新建第二套调度器。

## 开关

- `goal.auto.enabled`（默认 `true`）：是否启动 Goal 自动推进 tick；关闭后
  `goal_auto` 仍可写策略，但不会执行。
- 每个目标自己的自动策略默认 `enabled=false`；用户/模型必须显式 `goal_auto` 开启。
- `goal_auto` 是写工具，标 `alwaysAsk` 硬闸（启动后台成本不能由 AUTO 静默放行）。

## 自动策略

`GoalAutoState`（随目标同一 JSON 的 `auto` 字段持久化）：

```text
enabled, intervalMs,
maxRounds, roundsUsed,
maxDurationMs, startedAt, deadlineAt,
nextRunAt, lastRunAt,
consecutiveErrors, maxConsecutiveErrors,
stagnantRounds, maxStagnantRounds,
lastGoalVersion, lastStatus, lastError
```

默认：interval 5 分钟、maxRounds 10、maxDuration 2 小时、连续错误 3 次、
连续无进展 3 轮。校验范围：interval 1–1440 分钟、maxRounds 1–100、
maxDuration 0（不限）–10080 分钟。

## 运行时

`GoalAutoService`：

- 自己持有 `SessionProgramScheduler`，避免与 LoopService 争抢同一个 scheduler
- `start()` 加载所有 `auto.enabled=true` 且目标 `pursuing` 的目标
- `tick(now)`：`claimDue` → 虚拟线程执行
- 每轮 prompt：继续推进当前目标；检查进度；需要用户决策时置 blocked；
  达成时置 achieved；不要空喊完成
- 执行完成：
  - goal 已删除/非 pursuing → 停用自动
  - `WAITING`（审批挂起）→ 停用自动，用户处理后 `goal_auto` 重新开启
  - `SKIPPED`（会话忙）→ 60s 后重试，不消耗轮次
  - 成功/失败 → roundsUsed+1
  - 达到 maxRounds / maxDuration → 停用自动，目标置 blocked，原因“预算耗尽”
  - 连续错误 ≥ maxConsecutiveErrors → blocked
  - goal.version 未变化连续 ≥ maxStagnantRounds → blocked（避免空转烧钱）
  - 正常 → nextRunAt = now + intervalMs
- 停止自动时写 `auto.enabled=false, nextRunAt=0`；**只有预算耗尽/连续错误/连续无进展**
  才把目标置 `blocked`。`WAITING`（等审批）、用户 stop、目标已终态都不 block。

## 工具

在现有 `goal` 能力增加：

| 工具 | 读/写 | 参数 |
|---|---|---|
| `goal_auto` | 写（alwaysAsk） | `enabled` 必填；`interval_minutes` / `max_rounds` / `max_duration_minutes` 可选 |

`goal_get` 同时返回 `auto` 策略；`goal_create/update/clear` 不变。

## 边界

- 不执行 shell 验证器；达成仍由模型 + 用户判断（validator 留后续切片）
- 不新增 WebUI；`GET /api/goals` 可带 `auto` 字段供后续 UI 使用
- 自动推进使用正常 `ChatAgent.chat`，因此仍受单飞、审批、停止、历史与工具权限约束
- 自动策略与目标同文件，clearSession/GoalStore.clear 一起清理

## 停止通知（C7c）

自动推进停止/终态时写入程序通知：目标 ACHIEVED→success、预算/连续失败/停滞 BLOCKED→blocked、
WAITING→waiting、CANCELLED→cancelled；继续下一轮、普通对话手动 goal_update、目标/会话删除不通知。
同一停止状态只发一次（startedAt+status 去重）。见 `docs/program-inbox.md`。
