# 工具治理元数据（D2a）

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
6. `resourceClass=HEAVY` → ASK（即使只读；owner autoAllow/AUTO/记忆都不能绕过）
7. owner autoAllow → ALLOW
8. AUTO + 非只读 + owner 已知 → ALLOW
9. 会话 remembered → ALLOW
10. 其余 ASK

长尾 `tool_invoke` 也走同一 `preflight(ApprovalScope.ask())`：只有 ALLOW 才执行，
heavy/trade/需要审批的工具返回明确错误，不能经目录绕过。

## 边界

- 治理元数据本身不改审批；D2a-2 只把 heavy/trade 接入审批顺序。
- 限流/输出上限/沙箱接线仍属后续切片（D2b+）。
- 分类以工具定义处声明为准；`refresh_data` 仅在 session 绑定时展开。
