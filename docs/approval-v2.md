# 工具审批 v2（HITL）设计

> 现状文档：审批域模型、会话级模式/记忆、批挂起与恢复、TUI/Web/HTTP 接口。
> 对标对象：`solon-ai`（`solon-ai-agent` 的 HITLInterceptor / `solon-ai-harness-core` 的
> PermissionEngine、BashCommandClassifier、RememberedApprovals）与 `soloncode`（JLine
> 逐卡审批、headless `--permission-mode`、ACP/Desktop 的决策回传）。两者与 free-harness
> 同为 Java + JLine 生态，但宿主形态不同：soloncode 是编码 agent，free-harness 是
> 选股/研究/交易辅助 agent，审批的风险面与「一次对话里并发多个工具」的形态不同。

## 1. 为什么重构

旧实现（2026-11 之前）是「单卡 + allow/deny + 可挂起异常」：

- `ToolRuntime` 在遍历同一助手的 tool_calls 时，遇到第一张待批卡就抛出；
  同批兄弟调用被写成「未派发」占位，**前序已执行的调用不回滚**。
  一次回复里「读行情 → 写记忆 → 查事件」会形成半批副作用。
- 决策只有 `allow/deny` 两个布尔值；不能跳过、不能带理由、不能记住同类操作、
  不能修正参数。用户拒绝后模型拿到一句「用户拒绝执行该工具」，容易继续尝试。
- TUI 用主循环里的 `y/n` 文本分支处理，审批卡和聊天输入混在一起；
  没有「记住」「跳过」「高风险」的语义。
- 挂起态只有内存 + 元数据落盘；重启后只能返回「请重新发起」。

solon-ai 的 HITL 设计解决了其中大部分问题，值得吸收的四个点：

1. **三态决策**：APPROVE / REJECT / SKIP，拒绝与跳过在模型侧语义不同；
2. **批级预检**：同一批存在未决卡时整批零执行；
3. **会话级「总是允许」**：只对本会话、逐字参数匹配、有上限；
4. **稳定投影**：宿主只接触 `HitlCard`，不接触引擎内部的挂起实体。

soloncode 的 CLI 又补了两点工程细节：

1. **逐卡提问的交互循环**（`HitlCard.next` + 决策回填 + 续流）；
2. **权限模式**（`default | acceptEdits | plan | dontAsk | bypassPermissions`），
   其中 `bypassPermissions` 在 Web 端被服务端永久拒绝——模式必须受服务端上限约束。

## 2. 采用 / 改造 / 不采用

| solon-ai / soloncode 设计 | free-harness 决策 | 理由 |
|---|---|---|
| `HITLDecision`（action/comment/modifiedArgs/alwaysAllow） | **采用** → `ApprovalDecision` | 三态 + 备注 + 参数修正是审批界面的最小完整集 |
| 批级零执行 + 整批决策齐备再续跑 | **采用** → `AgentRunner.Suspended.batch` | 消除半批副作用；每个 call id 都补 tool 消息，防悬空 |
| `RememberedApprovals`（会话级、逐字匹配、上限 100） | **采用** → `ApprovalScope` | 工具级放行太粗；参数指纹保证「批准 600519 不等于批准 000001」 |
| `HitlCard` 稳定投影 | **采用** → `ApprovalRequest` + 宿主 `ApprovalCard` | 引擎内部挂起态可演进，UI 只依赖卡片事实 |
| `PermissionEngine` 的 priority/glob/shell 分段 | **部分采用**：已有规则引擎不变 | free-harness 没有 bash 工具；现有 `PermissionEngine` 已有 DENY/ASK/ALLOW + 参数匹配器 |
| `--permission-mode` 五档 | **收窄为三档**：`ask / auto / readonly` | 不提供 `bypassPermissions`；`auto` 也受 `alwaysAsk` 与用户 DENY 规则约束 |
| 子代理不弹审批（ASK 即拒绝） | **沿用**：诊断/研究循环不可挂起 | `AgentRunner` 在不可挂起运行的工具面上剔除 preflight=ASK 的工具（显式用户 ALLOW 例外），不再把只能「待人工审批」的工具交给模型；残余 ASK 仍返回可执行的降级说明 |
| REJECT → 流程 END | **改为**「拒绝 observation + 不重试指令」 | 选股对话里用户拒绝一次写操作后，仍希望助手解释/换方案，而不是整轮静默结束 |
| alwaysAllow 回调写会话规则 | **采用**，但只写 `ApprovalScope`，不写全局规则 | 一个人的「总是允许」不能放大到全进程/其它会话 |
| 审批卡逐张提问 | **采用**（TUI 阻塞式逐卡；Web 原地切下一张） | 与批级决策齐备语义一致 |

**不采用的**：solon-ai 的完整 HarnessHost / AdmissionGate / 多租户受理骨架。
free-harness 的 chat 是单进程、单用户的本地服务，审批只需要会话级隔离；
引入宿主骨架会扩大改动面，收益不在本次范围内。

## 3. 域模型

### 3.1 决策

```java
record ApprovalDecision(ApprovalAction action, String comment,
                        boolean remember, Map<String,Object> modifiedArgs)
```

- `APPROVE`：执行；`modifiedArgs` **按键覆盖**模型参数（未给出的键保留原值，
  置 `null` 可清空该键）；`comment` 作为批准备注回给模型。
- `REJECT`：不执行；tool 结果写入「不要重试该操作」的指令，循环继续。
- `SKIP`：不执行；tool 结果写入「已跳过，可以换一种方式继续」。
- `remember`：仅对 APPROVE 生效，且 `alwaysAsk` 工具永不记忆。

### 3.2 会话级审批上下文

`ApprovalScope` 由 ChatAgent 按 `sessionId` 持有：

- `mode`：`ASK`（缺省）/ `AUTO` / `READONLY`；
- `remembered`：工具名 + 规范化参数的 SHA-256 指纹，最多 100 条，插入序淘汰；
- 重启丢失（不落盘）——宁可多问一次，不跨会话/跨进程放行。

### 3.3 硬审批闸

`ToolDef.alwaysAsk()` 标记「不可恢复 / 重资源 / 资金类」工具。当前标记：

| 工具 | 原因 |
|---|---|
| `delete_research_task` | 删除不可恢复 |
| `backfill_data` | 全市场/长窗口回填，重资源 |
| `submit_calibration` | 网格 = 多次完整回测，重资源 |
| `factor_run` | 全市场自定义因子重算，重资源 |
| `goal_auto` | 启动后台自动推进（持续消耗 LLM） |
| `goal_validate` | 配置 test/build 验证器 |
| `loop_create` / `loop_update` / `loop_delete` | 会话级后台定时任务：创建/修改/删除 |

`alwaysAsk` 在预检中的优先级：用户显式 DENY/ASK > 只读模式 > 用户显式 ALLOW >
`alwaysAsk` > owner `autoAllow` > `AUTO` 模式 > 会话记忆 > 默认 ASK。
即：`AUTO` 和「总是允许」都不能绕过它；用户手写的 ALLOW 规则可以（那是更明确的授权）。
`HEAVY` 工具默认同档 ASK，owner `autoAllow`/AUTO/记忆不能绕过；用户显式 ALLOW 或
owner 的显式 `autoAllowHeavy` opt-in（如 MCP_APPROVAL=allow）可放行。
`TRADE` 是更强硬闸：即使 AUTO、用户显式 ALLOW 或已记忆，也必须逐次确认；READONLY 先 DENY。

另外两条 fail-closed 边界：

- `AUTO` 只自动放行**有 owner** 的非只读工具；owner 未知时保持询问（无法确认归属策略）。
- `READONLY` 压过用户显式 ALLOW（当前会话的只读意图更强），但用户 DENY/ASK 规则仍最高。

### 3.4 免审批范围（2026-12-24 审批最小化）

审批只留给不可恢复、会改变未来自主行为或重资源的操作。已由 owner 显式放行：

- **只读分析/计算（HEAVY 仅限并发，不再逐次确认）**：`batch_valuations`、`screen_fundamentals`、
  `screen_strategy`、`aigu_diagnose`、`factor_validate`、`screen_factor`、`refresh_data`。
- **可重入的用户发起分析任务**：`run_diagnosis`、`batch_analyze`、`ensure_data`、`submit_backtest`。
- **低风险本地写入**：`factor_create`（只存不可执行 draft）、`factor_run_cancel`、
  `thesis_save`、`thesis_close`、`research_note_save`、`reflect_diagnosis`、`run_research_task`、
  `propose_experiment`、`save_calibration`。

仍逐次确认的轻写：`memory_write`（进入后续 system prompt）、`create_research_task`（新增未来排程）。
`permissions.json` 的用户 DENY/ASK 规则、会话 AUTO/READONLY 模式、`alwaysAsk` 仍按原优先级生效。

## 4. 执行流

### 4.1 正常一轮（无待批）

```
LLM 返回 tool_calls
  → buildBatch：为每个 call 冻结预检结果（NOTES / DIRECTORY / TOOL）
  → 没有 ASK → executeBatch 按原顺序执行
  → 每个 call 都写 tool 消息 + ToolUse 轨迹
  → 继续下一轮
```

### 4.2 批挂起

```
LLM 返回 tool_calls
  → buildBatch
  → 存在至少一个 ASK 且 suspendOnAsk=true
  → 整批零执行，抛 Suspended(messages, batch, pendingApprovals, ...)
  → ChatAgent 把 pendingApprovals 登记为 ChatHitlStore 批次
  → 返回 APPROVAL_REQUEST（cards）
```

**零执行**是刻意的：如果先执行读调用、再挂在写调用上，用户看到的工具轨迹与
最终执行的批次不一致；如果先执行一个已放行的写调用、再挂在另一个写上，就会产生
半批副作用。代价是读调用也要等审批，但这只发生在同一批里确实有写操作时。

### 4.3 逐卡决策

```
POST /api/chat/hitl/respond {sessionId, userId?, accountId?, toolCallId, decision, comment?, remember?, modifiedArgs?}
  → ChatHitlStore.decide 记录一张卡
  → 本批未齐备：返回 APPROVAL_REQUEST（剩余 cards）
  → 本批齐备：原子移出批次，进入 4.4
```

`decide` 是原子的：同一张卡重复提交返回 `duplicate=true`，不会覆盖第一次决策；
同一批次最终只有一次「齐备」返回，防止双击把写操作执行两次。

### 4.4 续跑

```
AgentRunner.resume(spec, bindings, opts, suspension, decisions)
  → 按原顺序执行整批：
       NOTES       → 更新 scratchpad，tool 结果 "saved"
       DIRECTORY   → 检索/调用长尾工具
       TOOL 已批准 → dispatch(preDecision=ALLOW, modifiedArgs)
       TOOL 跳过   → tool 结果「已跳过」，status=SKIPPED
       TOOL 拒绝   → tool 结果「不要重试」，status=SKIPPED
       TOOL 自动   → 重新预检；规则变严则写「未执行」observation
  → 每个 call id 都有 tool 消息（防悬空）
  → 回到自由循环
```

- 自动放行的调用在续跑时**重新预检**：审批期间用户可能改了 `permissions.json`
  或切了只读模式；规则变严就不执行，并给模型一条可解释的 observation。
- 已人工批准的调用用 `preDecision=ALLOW` 压过重新预检（人工授权是更高优先级）。
- `REJECT`/`SKIP` 不计入 `toolsUsed`，但会在 `toolTrace` 里留下 `SKIPPED` 记录，
  执行账本会单独计数「未执行/跳过」，避免模型把用户拒绝说成工具故障。

## 5. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/chat/hitl/respond` | 单卡决策；`decision` 接受 `approve/allow`、`reject/deny`、`skip`；可选 `comment`/`remember`/`modifiedArgs`；`userId`/`accountId` 做会话归属校验（缺省 local/default）；仅 loopback 或 admin token |
| POST | `/api/chat/hitl/respond?stream=1` | 同上，但最后一张卡齐备后的恢复轮返回 SSE（reset/start→block→result/error→done）；未齐备时只返回剩余卡 |

> 跨版本兼容：Web/TUI 先看 `Content-Type`；旧后端仍返回 `application/json` 时走
> 非流式 JSON 分支。Web 读到 result 后会 `reader.cancel()`，不留未读完的响应体。
| GET | `/api/chat/hitl/pending?sessionId=&userId=&accountId=` | 当前会话未决批次（TUI `/approvals`、刷新页面恢复）；校验会话归属；仅 loopback 或 admin token |
| GET | `/api/chat/approval/mode?sessionId=&userId=&accountId=` | 当前模式 + 记忆条数；校验会话归属；仅 loopback 或 admin token |
| POST | `/api/chat/approval/mode` | `{sessionId, userId?, accountId?, mode: ask|auto|readonly}`；校验会话归属；仅 loopback 或 admin token |

响应 `APPROVAL_REQUEST` 同时带新旧字段：

```json
{
  "type": "APPROVAL_REQUEST",
  "sessionId": "sess_x",
  "batchId": "b-...",
  "cards": [
    {"callId": "call_1", "toolName": "memory_write", "title": "写入长期记忆（会注入后续对话）",
     "summary": "type=stock · key=...", "argsJson": "{...}", "reason": "owner=memory ...",
     "alwaysAsk": false, "expiresAt": "..."}
  ],
  "toolCallId": "call_1", "toolName": "memory_write", "toolArgsJson": "{...}"
}
```

旧前端只读单卡字段仍可用；新前端读 `cards` 逐张展示。

审批卡支持**参数编辑**：Web 点「修改参数」编辑 JSON，TUI 单卡按 `e`；保存后批准时
把 `modifiedArgs` 随决策回传。语义是按键覆盖（未给出的键保留原值，置 `null` 清空该键），
不是整包替换——与 solon-ai `HITLDecision.modifiedArgs` 的 `putAll` 语义一致。

## 6. 失效与恢复

- TTL 1 小时；过期批次在 `get/list/decide` 时清理。
- **完整挂起态**原子落盘 `sessions/hitl-pending.json`（文件权限 600）：
  - `suspension`：到挂起点为止的完整 messages（system + history + assistant
    tool_calls）、本批 `batch`/`pendingApprovals`、`toolTrace`（含 fullResult）、
    scratchpad、toolsUsed、gaveUp、已用轮次 `turn` 与挂起前墙钟 `elapsedMs`；
  - `run`：运行绑定的可持久化投影（market/code/account/userId 等简单值）；
    `DataFetchSnapshot` 不序列化，重启时按 code **重建新快照**（旧快照本来也不可
    跨进程复用，丢缓存只会多取一次数据）。
- 重启后 `SuspensionCodec` 还原 `Suspended`，`ChatRunState` 还原 bindings；用户提交
  剩余决策、本批齐备后直接续跑——不再返回「服务重启，请重新发起」。
- TUI `/approvals` 与 Web 刷新都会从 `/api/chat/hitl/pending` 恢复卡片；
  已提交的决策也随批次恢复（未决卡继续显示）。
- 两种降级态（仍返回明确提示，不 404/NPE）：
  - 单个挂起态超过 8,000,000 字符（例如超大图片 data URL）→ 只落元数据；
  - 旧版 `hitl-pending.json`（没有 `suspension` 字段）。
- 续跑沿用同一 run 的剩余预算：轮次从挂起点继续计，墙钟扣掉挂起前已消耗部分；
  链式挂起把各段 `turn`/`elapsedMs` 累加，不会每次审批重置 8 轮 / 15 分钟；
  旧挂起态缺字段时按 0 处理。`update_notes` 是否挂载按会话首跑决定，剩余轮次
  小于 8 也不中途摘掉，避免与挂起时的 system prompt 不一致。
  为防审批后无法收尾，超时续跑仍给至少 30s/1 轮；链式审批每段都有这个最小窗口，
  因此墙钟不是严格硬上界，但不会因审批重置整段预算。审批通过后的工具批次执行时间
  也计入同一 run 的墙钟（`AgentRunner.resume` 回拨 t0），不会重新获得完整 15 分钟；
  回拨最多到 deadline 前 30s（budget 本身不足 30s 时全额保留）。首轮 LLM 超时
  改走空工具面强制收尾，保证至少一次收尾调用；收尾轮优先用剩余墙钟，且至少保留
  150s（传输层单次 120s + 30s 余量），不会挂满整条 LLM 重试链。收尾超时返回
  `WRAPUP_TIMEOUT`，对话面显示专门文案；收尾失败/超时/异常期间用户停止，取消优先
  返回 `CANCELLED`；若收尾已产出非空正文，迟到的取消保留正文（reason 仍为
  `BUDGET_EXHAUSTED`）。墙钟仍非严格硬上界。
- 同一会话同时只允许一批在途审批；新挂起会作废旧批（一次对话只有一个活动循环）。
- 审批卡本身不写会话主消息流：刷新后由 `/api/chat/hitl/pending` 重建；
  续跑后的最终回答才作为 assistant 消息落盘。

## 7. TUI（JLine）

- 收到 `APPROVAL_REQUEST` 后立即进入阻塞式逐卡交互（`renderApproval`），不再把
  `y/n` 混在普通聊天输入里。
- 单卡：`y` 批准 / `a` 批准并记住 / `e` 改参数 / `s` 跳过 / `n` 拒绝 / `v` 看参数 / `q` 稍后。
- `e` 打开 JLine 行编辑并预填当前 JSON；空行取消，非法 JSON 不生效；保存后批准时提交
  `modifiedArgs`（按键覆盖，未给出的键保留原值，置 `null` 清空该键）。
- 多卡：`Y` 全部批准 / `A` 全部记住（高风险卡自动降级为不记住）/ `i` 逐项 /
  `S` 全部跳过 / `N` 全部拒绝 / `q` 稍后。
- 选择「稍后」后，主循环仍接受 `y/a/s/n` 快速处理第一张卡；
  `/approvals` 可重新打开挂起批次，`/mode` 查看/切换审批模式。
- 高风险卡不显示「批准并记住」按钮（Web 同款规则），TUI 选择 `a` 时会明确提示。

## 8. 审计账本

审批是安全相关事实，日志会轮转、会话会被删除，因此单独写一份 append-only JSONL：

```
<dataRoot>/audit/approvals.jsonl      # 用户级；与 logs/ 分开，不参与轮转
```

一行一个事件，`ts` 为 UTC ISO-8601：

| event | 时机 | 关键字段 |
|---|---|---|
| `batch_open` | 挂起批次登记时 | `batchId` / `session` / `user` / `account` / `calls[]`（`callId`、`tool`、`fingerprint`、`reason`、`alwaysAsk`、`readOnly`） |
| `decision` | 每张卡提交决策时（重复提交不再记） | `callId` / `tool` / `fingerprint` / `action` / `remember` / `comment?` / `modifiedKeys?` / `remaining` / `degraded` |
| `batch_complete` | 本批全部决策齐备时 | `calls` / `approved` / `skipped` / `rejected` / `degraded` |

安全边界：

- **参数不落原文**：`fingerprint` = 工具名 + 规范化参数的 SHA-256（与「总是允许」记忆同口径）；
  `modifiedArgs` 只记键名；备注截断 500 字符（审批理由本身是审计事实）。
- **写失败 fail-open**：只打 WARN，不阻断审批/续跑；审计是观测面，不是安全闸。
- 文件创建后尝试设 `rw-------`（非 POSIX 忽略）；数据根本身是用户私有。
- 不自动轮转/删除；需要归档时由用户自行搬走（审计不可变）。

## 9. 测试

- `ApprovalDecisionTest`：动作解析、参数防御拷贝、记忆逐字匹配/顺序无关/上限。
- `ToolRuntimeTest`：预检只读 vs 写、记忆精确参数、AUTO 不绕 `alwaysAsk`、
  READONLY 禁写、显式用户 ALLOW 开闸。
- `AgentRunnerTest`：批挂起零执行、整批卡片、续跑顺序、跳过/拒绝、记住生效、参数修正/清空。
- `ChatHitlStoreTest`：逐张决策、全批齐备、重复决策幂等、跨会话拒绝、
  同会话新批作废旧批、重启降级恢复、TTL。
- `SuspensionCodecTest`：完整挂起态 JSON 往返（messages/batch/toolTrace/pending）。
- `RestartResumeTest`：序列化 → 反序列化 → 批准 → 执行挂起批 → 出结论的引擎端到端路径。
- `ChatRunStateTest`：运行绑定只存简单值、重启按 code 重建快照、market 回落 CN。
- `ChatHitlStoreTest`：完整挂起态落盘后重启不再是降级态，决策后仍可续跑。
- `ApprovalAuditTest`：三段生命周期 JSONL、参数不落原文、指纹稳定、写失败 fail-open。
- `TuiApprovalTest`：动作映射、新/旧卡片协议解析。
- 前端 `NApprovalCard.spec.ts`：单卡批准/拒绝、批逐张切换、记住、高风险隐藏、参数编辑/非法 JSON。

## 10. 后续可做（不在本次范围）

- 会话级「撤销记忆」（目前只能等 TTL/重启或换会话）；
- 审批卡的参数编辑 UI（后端已支持 `modifiedArgs`，TUI/Web 尚未暴露编辑器）；
- 审计账本的查询/汇总接口（当前直接读 JSONL）。

## 工具治理接入（D2a-2）

审批预检在原有顺序中插入两类硬规则：

- `sideEffect=TRADE`：READONLY 先 DENY，其余模式一律 ASK；AUTO、用户显式 ALLOW、
  alwaysAsk 记忆都不能静默放行。
- `resourceClass=HEAVY`：在 owner autoAllow / AUTO / remembered 之前默认 ASK；
  用户显式 ALLOW 规则或 owner 显式 opt-in（`MCP_APPROVAL=allow`）可放行。

长尾 `tool_invoke` 不再只看 `owner.autoAllow`，而是调用同一 `preflight`：
ASK/DENY 返回“需要审批或被拒绝”，只有 ALLOW 才执行。
