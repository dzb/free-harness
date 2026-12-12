# 会话 Loop（Phase 3）

> 会话级定时任务：用户在当前会话里创建一个会重复执行的 prompt，后台到点调用
> ChatAgent，把结果作为该会话的一轮对话落历史。基于 `ProgramScheduler` 接缝。

## 范围

- 一个会话最多 10 条 loop；全局最多 100 条（store 层硬上限）
- 支持间隔（分钟）与一次性（`run_at`）；暂不支持 cron
- 只从当前会话创建，任务绑定 sessionId；执行使用该会话的 userId/account
- 后台轮次走正常 `ChatAgent.chat`：写用户消息、助手回复、工具轨迹与审批
- WebUI 暂不维护；TUI/HTTP 通过 agent 工具触发

## 模型

`LoopTask`（不可变）：

```text
id, sessionId, prompt,
intervalMs, nextRunAt, enabled,
createdAt, updatedAt, lastRunAt, lastStatus, lastError
```

- `intervalMs == 0` = 一次性；执行后 `enabled=false`
- `nextRunAt` = epoch ms；`0` 表示无下次
- `lastStatus`: never / running / success / failed / skipped / waiting / cancelled

`LoopTaskStore`：

- 落盘 `${HARNESS_DATA_DIR}/sessions/loops/{sessionId}.json`（`chat.session.persist=false` 时纯内存）
- `AtomicWrite`；按 session 分文件；启动时扫描全部
- 提供 list/get/all/create/update/delete/markRunning/markFinished/apply
- **读失败闭锁**：整个文件读取/解析失败会把该会话标记为 loadFailed，后续 create/update/
  apply/delete/mark 一律返回明确错误，绝不拿空表覆盖旧文件；`all()` 跳过该会话；
  修复文件后重启生效。单个条目损坏只跳过该条，其余照常加载

## 工具

能力 id `loop`，4 个工具：

| 工具 | 读/写 | 参数 |
|---|---|---|
| `loop_create` | 写（默认审批 + 硬闸） | `prompt` 必填；`interval_minutes`（1–10080）；`run_at`（`yyyy-MM-dd HH:mm`，CN）；`run_now` |
| `loop_list` | 只读 | 无 |
| `loop_update` | 写（默认审批 + 硬闸） | `task_id`；`prompt` / `interval_minutes` / `enabled` / `run_now` 至少一个 |
| `loop_delete` | 写（默认审批 + 硬闸） | `task_id` |

三个写工具都标 `alwaysAsk`：即使会话处于 AUTO 或已「总是允许」，创建/修改/删除
也必须逐次人工确认（防止模型自行安排后台任务）。`loop_list` 只读自动放行。

- 缺少 interval 与 run_at → 错误
- interval 任务默认第一次在 `now + interval`；`run_now=true` 时立即到期
- interval + run_at：第一次在 run_at，之后按 interval
- update 改 interval 或重新 enabled 时，下次执行从 now 重新计算；`run_now=true` 立即到期
- list 只返回当前会话；输出含 `nextRunAt` 与 CN 文本

## 运行时

`LoopService`：

- `start()`：从 store 加载 enabled 任务并登记到 `ProgramScheduler`；过期任务按 now 补一次；
  **会话已不存在的任务直接停用**（`enabled=false, nextRunAt=0`），不登记
- `tick(now)`：先检查停止/中断，`ProgramScheduler.claimDue(now)` → 每条任务交给
  可关闭的虚拟线程执行器；容器 stop 时 `stop()` 关闭执行器并中断在途任务，
  已领取未派发的任务放回调度器
- `ProgramExecutor`（`LoopProgramExecutor`）经两个接缝执行：
  - `SessionLookup`：反查 userId/account（生产实现走 `ChatSessionRepository`）
  - `ChatInvoker`：调 `ChatAgent.chat(userId, prompt, null, sessionId, null, accountId)`，
    ChatAgent 在执行时才经 supplier 解析（破构造环）
  - 会话不存在 → `FAILED`
  - `BusyResponse` 且 `pendingHitl > 0` / `ApprovalResponse` → `WAITING`（等用户审批）
  - `BusyResponse` 且无未决审批 → `SKIPPED`（60s 后重试）
  - `ErrorResponse` → `FAILED`
  - 其他 → `SUCCESS`
- 完成后（在 store 锁内基于**最新任务**计算，不读旧快照）：
  - 已被删除 → 不再登记
  - 会话已删除 → 不再重排（即使执行失败）
  - interval 且仍 enabled → `nextRunAt = now + intervalMs`，重新登记
  - 一次性 → `enabled=false`，`nextRunAt=0`
  - `SKIPPED` → 60s 后重试
  - `WAITING` → `nextRunAt=0, enabled=false`；用户处理审批后用 `loop_update` 重新启用
  - `CANCELLED` → 按 interval 继续；一次性则结束（当前只有 executor 抛
    `InterruptedException` 才产生；ChatAgent 的普通「已停止」文本仍记 SUCCESS）
- tick 驱动：ChatModule 的 RuntimeHook，15s 一次 daemon 线程；容器 stop 时
  先关 tick，再 `LoopService.stop()` 中断在途任务
- `chat.loop.enabled`（默认 true）；关闭时不启动 tick、启动时也不登记任务，
  工具仍可管理任务（新建任务只落 store，不进入调度）

## 边界

- 不做 cron、不做跨会话共享、不做 HTTP CRUD（工具面足够）
- 不自动删除已删除会话的 loop 文件（Phase 4 补）；无主会话的 enabled 任务在
  `start()` / 完成后被停用
- 后台轮次若需要审批，`ChatAgent` 会挂起；本轮记 `WAITING` 并停用任务，
  审批卡由现有 HITL 面展示，处理完用 `loop_update` 重新启用
- 并发：任务 claim 后异步执行；同一任务不会重复 claim；最多由 store 上限约束
- 落盘失败不静默：create/update/delete/mark 都回滚内存并以 error 返回，
  调用方（工具）把错误原样报给用户

## 终态通知（C7c）

一次性任务终态（成功/失败/取消）与 WAITING 会写入会话程序通知收件箱（`pn-loop-{id}`），
周期任务的普通成功/失败不逐轮通知；用户停用/删除、会话删除不通知。见 `docs/program-inbox.md`。
