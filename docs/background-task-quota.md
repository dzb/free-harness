# 后台任务配额与资源指标（D2b-2）

## 配额（kernel.BackgroundTaskQuota）

按 kind（`backtest` / `backfill`）的单飞 + 最小提交间隔，**上层可观测/限流门**，
不替代底层互斥（`BacktestGuard` / `DataBackfillService.running`）。

| 配置（系统属性） | 默认 | 说明 |
|---|---|---|
| `background.<kind>.concurrency` | 1 | 同时允许的提交数 |
| `background.<kind>.minIntervalMs` | 5000 | 两次成功提交的最小间隔 |

- `tryAcquire()`：成功返回持有许可的 `Lease`（`close()` 幂等释放）；失败返回
  `acquired=false` 且 `reason=busy|too_fast`，并计入 `rejected`。
- 每次成功获取计 `submitted` 与 `active+1`；`Lease.close` 释放 `active`。

## 接线

- **回测**：`BacktestRunService.submit` 先取配额；拒绝抛“回测提交过快/已有回测”。
  `Lease` 传入 `runJob`，在其 finally 释放；`runJob` 入口计 `started`，终态按 job
  status 计 `completed`（completed）或 `failed`（其余，含取消/失败/stopped）。
- **补数**：`DataBackfillService.backfill/resume/resumeDeep` 先取配额；拒绝时返回
  现有 progress（不破坏既有“返回进度”语义）并计 `rejected`；finally 按 progress.status
  计 completed/failed 后释放。补数真实限速/冷却逻辑不变。

## 指标（kernel.BackgroundTaskMetrics）

进程级静态计数器，按 kind：`submitted/started/completed/failed/rejected/active`；
`snapshot()` 返回 `{kind: {...}}`，`reset()` 清零（测试/运维）。

## 暴露

`/api/metrics` 新增（旧键不变）：

```json
{
  "backgroundTasks": {"backtest": {...}, "backfill": {...}},
  "toolResource": {"acquired": 0, "busy": 0, "active": 0, "abandoned": 0}
}
```

`toolResource` 来自 `ToolRuntime.snapshot()`：acquired（成功获取许可次数）、
busy（排队超时次数）、active（当前持有许可数）、abandoned（累计弃置 worker 数）。

## 边界

- 配额是提交节奏门：底层仍可能因既有 guard/维护窗口拒绝。
- 每个服务实例各持一份配额（配置在构造时读取）；跨实例的并发仍由底层互斥兜底。
- 指标是进程级内存计数，重启清零。
