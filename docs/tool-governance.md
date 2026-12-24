# 工具治理与资源预算（D2a/D2b）

`ToolDef` 在既有 `readOnly/alwaysAsk/timeoutMs` 之外增加四个治理字段。
D2a-1 只做元数据/观测；D2a-2 已把 `HEAVY`/`TRADE` 接入 `ToolRuntime.preflight`，
限流/输出上限/沙箱仍是后续切片。

## 字段

| 字段 | 取值 | 默认 |
|---|---|---|
| `resourceClass` | `LIGHT` / `NETWORK` / `HEAVY` / `FINANCIAL` | `LIGHT` |
| `sideEffect` | `READ` / `WRITE` / `TRADE` | readOnly→`READ`，否则 `WRITE` |
| `maxConcurrent` | ≥0（0=未声明） | 0 |
| `maxOutputChars` | ≥0（0=未声明） | 0 |

Builder：`.resource(...)` `.sideEffect(...)` `.heavy()` `.network()` `.financial()`
`.trade()` `.maxConcurrent(n)` `.maxOutputChars(n)`；`.trade()` 自动加 alwaysAsk。

## 校验

- `readOnly=true` 必须 `READ`；`readOnly=false` 不能 `READ`
- `TRADE` 必须 `alwaysAsk`
- `maxConcurrent/maxOutputChars` 不得为负

违反在 build/构造时抛 `IllegalArgumentException`（fail-fast）。

## MCP / 降级

- `fromRawSchema`：只读→`LIGHT/READ`；非只读→`HEAVY/WRITE`
- `degraded()` 保留全部治理字段（只换描述/schema）

### >100 MCP 代理的嵌套审批

- `mcp_call_tool` 通过 `ToolRuntime.dispatchNested` 走真实 inner 工具 preflight/守卫/审计。
- 若 inner 预检为 ASK（尤其是 `permissions.json` 明示的逐工具 ASK），在已批准外层后不会用
  “外层批准”静默放行：`dispatchNested` 抛 `PendingApprovalException`，AgentRunner 生成新的
  `Suspended`（含 `NESTED_CONTINUATION` 外层续跑 + `NESTED_APPROVAL` 内层审批卡）。
- 内层审批按 `nestedApprovalKey(toolName,args)` 绑定原调用；批准后 resume 完成外层 call id 的
  tool 消息。拒绝/跳过则不执行；支持修改参数、备注与 remember。外层已完成的前序调用和预算不重放。

## 第一批显式分类

- **HEAVY**：`backfill_data` `ensure_data` `refresh_data` `batch_analyze` `run_diagnosis`
  `screen_strategy` `screen_fundamentals` `batch_valuations` `aigu_diagnose`
  `submit_backtest` `submit_calibration`
- **NETWORK**：`web_search` `web_fetch` `search_news` `search_research_reports`
  （`search_documents` / `search_announcements` 是本地缓存/知识库，不标 NETWORK）
- **TRADE**：当前无模型交易工具，不伪造；枚举与校验保留。
- 其余非只读默认 `WRITE/LIGHT`。

## /api/tools

每个工具在原有 `name/description/readOnly/alwaysAsk` 后追加
`resourceClass`（小写）/`sideEffect`（小写）/`maxConcurrent`/`maxOutputChars`；
旧字段、顺序与值不变。

## 审批策略（D2a-2 落地）

`ToolRuntime.preflight` 判定顺序：

1. 用户规则 DENY/ASK（permissions.json，永远最高）
2. READONLY 模式 + 非只读 → DENY
3. `sideEffect=TRADE` → ASK（AUTO/用户显式 ALLOW/remembered 都不能绕过；READONLY 先 DENY）
4. 用户显式 ALLOW → ALLOW（heavy/write 可由用户规则显式放行）
5. `alwaysAsk` → ASK
6. `resourceClass=HEAVY` → ASK（即使只读；owner autoAllow/AUTO/记忆都不能绕过；仅用户显式 ALLOW 或 owner 的显式 `autoAllowHeavy` opt-in 可放行）
7. owner autoAllow → ALLOW
8. AUTO + 非只读 + owner 已知 → ALLOW
9. 会话 remembered → ALLOW
10. 其余 ASK

长尾 `tool_invoke` 也走同一 `preflight(ApprovalScope.ask())`：只有 ALLOW 才执行，
heavy/trade/需要审批的工具返回明确错误，不能经目录绕过。

### 审批最小化（2026-12-24）

HEAVY 本身不再等于逐次审批：owner 需要的是**显式声明**可用 `Ability.autoAllowHeavy`。
当前安全放行的 owner opt-in：

- 只读分析/计算：`batch_valuations`、`screen_fundamentals`、`screen_strategy`、`aigu_diagnose`、
  `factor_validate`、`screen_factor`、`refresh_data`（HEAVY 仍按 `maxConcurrent` 限并发）。
- 用户发起、可重入的分析任务：`run_diagnosis`、`batch_analyze`、`ensure_data`、`submit_backtest`。
- 低风险本地写入走普通 `autoAllow`：`factor_create`（只存不可执行 draft）、`factor_run_cancel`、
  `thesis_save`、`thesis_close`、`research_note_save`、`reflect_diagnosis`、`run_research_task`、
  `propose_experiment`、`save_calibration`。

仍保留 `alwaysAsk` 硬闸：`backfill_data`、`submit_calibration`、`factor_run`、`goal_auto`、
`goal_validate`、`loop_create`、`loop_update`、`loop_delete`、`delete_research_task`；
仍逐次确认的轻写：`memory_write`、`create_research_task`。用户 `permissions.json` 的 DENY/ASK
规则、`TRADE` 与 READONLY 边界不变。

## 资源预算（D2b-1）

- HEAVY 且未声明 `maxConcurrent` → 构建时默认 **1**；其余 0 = 不限。
- `ToolRuntime` 按工具维护**全局**公平 Semaphore（容量 = `maxConcurrent`），并按
  `sessionId + tool` 维护会话级 Semaphore（容量 1，同会话同工具串行）。
- 获取顺序：全局 → 会话；等待上限 `tool.resource.waitMs`（默认 30000）。
  超时返回“工具资源繁忙（排队超时）”并带 `RESOURCE_BUSY`（不重试）；中断抛 `CancelledException`。
- 许可由执行 worker 在 finally 释放：工具超时被弃置时 worker 仍持有许可直到真正结束；
  worker 启动失败立即释放。
- `[tool-resource] tool/session/waitedMs/permits` 日志（不打印参数）。
- `ChatAgent.chatInternal` / `runSubagentInternal` 设置当前会话，结束清理；
  `clearSession` 清理该会话许可表。
- 输出上限：`maxOutputChars>0` 用它，否则沿用 20000；成功结果截断标记 degraded
  （原因写明上限），错误结果截断仍保持失败状态，不伪装成成功。

## 审计 seam（D2c-1）

- `ToolAuditEvent`（auditId/timestamp/sessionId/tool/argsFingerprint/resourceClass/
  sideEffect/status/errorKind/elapsedMs/outputChars/degraded/legacy/reason）与
  `ToolAuditSink`（默认 `NOOP`）；`ToolRuntime.setAuditSink` 注入。
- 每次工具调用恰好一条：DENIED（用户/preDecision/preflight）、APPROVAL_REQUIRED、
  OK/FAILED/TIMEOUT/RESOURCE_BUSY（执行结果）、CANCELLED（中断）、未知工具 FAILED。
  重试只记最终一条；sink 异常被吞掉，不影响执行/审批/返回值。
- `argsFingerprint = ApprovalScope.fingerprint(tool,args)`；**不记录参数/结果原文**，
  reason 只放策略原因/errorKind。当前仅内存 seam：不落盘、无 API、无 MetricsCollector 接线。

## 边界

- 治理元数据本身不改审批；D2a-2 只把 heavy/trade 接入审批顺序。
- D2b-1 只做并发/输出预算，不改变审批；沙箱隔离仍属后续切片。
- 分类以工具定义处声明为准；`refresh_data` 仅在 session 绑定时展开。


### 验收回归

- `McpExternalAbilityTest.hundredPlusMcpToolsNestedAskThroughRealAbilitySuspendsTwiceAndResumes`：101 个 MCP 工具经真实 ability/runner 两次挂起；外层 modifiedArgs 到达内层。
- `McpNestedHitlLiveTest`：真实 stdio 子进程 + 文件配置 + ability + AgentRunner；CI 以 `HARNESS_LIVE=1` 单独运行（仅本地 Python fixture，无网络）。
