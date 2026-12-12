# 工具治理元数据（D2a）

`ToolDef` 在既有 `readOnly/alwaysAsk/timeoutMs` 之外增加四个**纯元数据**字段，
供后续限流/沙箱/观测消费；本切片**不接** ToolRuntime / PermissionEngine / autoAllow，
审批与执行行为不变。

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

## 边界

- 仅是元数据：不改变审批、不改变执行、不限流；限流/沙箱接线属后续切片（D2b+）。
- 分类以工具定义处声明为准；`refresh_data` 仅在 session 绑定时展开。
