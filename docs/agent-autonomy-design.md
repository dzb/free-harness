# Agent 自主能力设计：复核层 / 长自由循环 / 经验闭环

> 状态：**已实施**（批次 A/B1/B2/C1-C3/H 于本周期完成）。本文保留为设计基线，
> 偏离处以"落地注"回写各节。背景见 [AGENTS.md](../AGENTS.md) 概念模型节；参照系：cindy
> `maker-core`（loop-guard / cortex 复核）、solon-ai（Talent 池 / FunctionTool）。

## 0. 背景与定位

架构重构（批次 1-5，见 CHANGELOG）后，agent 概念模型四件套（Harness/Ability/Tool/Agent）
已有真实落点，结构面合格。能力面缺口收敛为三个，且是同一条主线的三段：

```text
长自由循环（跑起来） → 复核层（跑错能自纠） → 经验闭环（纠错能沉淀）
```

依赖关系决定实施顺序：复核层是长循环的安全网；经验闭环消费前两者的产物。
现状锚点：

- `ToolLoopGuard`（agent 模块）四层判定已接进 `ToolRuntime`，但 **SUSPECTED 无消费者**
  （静默放过），`evidence()` 是死代码等主儿
- 两个工具循环**手写**在 `ChatAgent.handleGeneralChat`（当时 maxTurns=3，现 `CHAT_MAX_TURNS=8`）与
  `ResearchManager.synthesizeAgent`（maxTurns=8），互不复用；DIAGNOSIS_MODE=agent 半接线
- 经验原料全有但**靠人驱动**：MemoryStore（5 类型 TTL）、DiagnosisMemory、
  InvalidationLedger、BacktestRunRepository + ParameterCalibrationService；reflect 是手动端点，
  实验闭环（Route B Phase 3）未建

## 1. 复核层 —— 给 SUSPECTED 一个消费者

### 1.1 原则

复核是**循环执行器**的职责，不是 ToolRuntime 的——ToolRuntime 保持纯判定器
（判定与消费分离）。HARD 不复核，保持 abort（实锤红线）。

### 1.2 类型设计（新包 `com.jujin.harness.agent.runner`，批次 1 预留位）

```java
public interface ReviewPolicy {
    /** verdict 非 OK 时调用。evidence = guard.evidence() 最近调用旧→新。 */
    Review review(ToolLoopGuard.Verdict verdict, List<ToolLoopGuard.Call> evidence, AgentSpec spec);
}

public record Review(
    boolean falsePositive,      // 误报 → 豁免继续
    String correctiveAction,    // 确认循环时给模型的纠正指令（注入上下文）
    boolean giveUpSubgoal       // 连续确认 → 放弃当前子目标
) {}

/** 默认实现：fast model 结构化裁定 */
public final class LlmReviewPolicy implements ReviewPolicy { ... }
```

> 落地注（批次 A 实施校准）：`LlmReviewPolicy` 驻 **diagnosis 模块**（`LlmClient` 所在地），
> agent 模块保持域无关只含 SPI；测试用的一律放行实现（原 `LenientReviewPolicy`）只存在于测试代码。
> `ToolRuntime` 已有 `resetRun()`（即本文 beginRun 语义），批次 A 直接复用不改名。

`LlmReviewPolicy` prompt 要素：evidence（工具名 + 入参指纹 + 输出摘要）+
`spec.successCriteria`；要求输出 JSON
`{judgment: false_positive|loop_confirmed, action: "...", give_up: bool}`。
全走 fast model，受 `LLM_MAX_CONCURRENCY` 全局闸门约束。

### 1.3 接线改动（最小化）

1. `ToolRuntime` 暴露判定：新增 `DispatchResult dispatchWithVerdict(face, name, args)`
   （record：`output + Verdict`），旧 `dispatch` 委托它取 output——不破坏既有两个循环
2. `ToolRuntime.beginRun()`：重置 guard ThreadLocal + aborted flag（对齐诊断
   `resetRunCaches` 惯例）
3. **裁定执行规则**（防复核自身死循环）：
   - `falsePositive` → 同一 guard 实例该层豁免一次，继续；同一工具累计 3 次误报 →
     不再复核，视为正常
   - `loopConfirmed` → `correctiveAction` 以 system 消息注入上下文，继续循环；
     **同一工具连续 2 次被确认** → giveUpSubgoal
   - HARD → 直接 abort，不经复核

### 1.4 验收

- 单测：构造必然 SUSPECTED 的序列 → 复核被调用、falsePositive 路径继续且二次豁免、
  giveUp 路径终止
- 集成：真实诊断注入重复 `web_search`，观察纠正指令注入后行为变化

## 2. 长自由循环 —— AgentRunner + 预算制 + 上下文工程

### 2.1 原则

循环执行器收敛为一处（`agent/runner/AgentRunner`），**不是第三个平行轮子**——
ChatAgent 与 ResearchManager 的手写循环全部迁移过来。固定 maxTurns 的本质是
"没有上下文管理，只能靠圈数兜底"，本设计用预算制 + 上下文工程替代。

### 2.2 类型设计

```java
public final class AgentRunner {
    public RunReport run(AgentSpec spec, Bindings bindings, String userMessage);
}
public record RunReport(String answer, String scratchpad, Stats stats, StopReason reason) {}
public enum StopReason { ANSWERED, CRITERIA_MET, BUDGET_EXHAUSTED, WRAPUP_TIMEOUT, GAVE_UP_SUBGOAL, HARD_ABORT, CANCELLED, ERROR }
public record RunBudget(int maxTurns, int maxTokens, long deadlineMs) {}
```

### 2.3 四个核心机制

0. **最后一轮提前收敛**（2026-11-21）：进入最后一轮（`turn == budget.maxTurns()`）时在
   调用 LLM **之前**追加一条「这是最后一轮…不要再调用任何工具；未完成的部分写明缺什么、
   怎么补」的 user 消息，并**本轮不提供工具面**（空 tools）。模型若仍返回 toolCalls，
   runner 不派发、不写进对话，直接交给循环外的空工具面强制收尾（不抛错、不死循环）。
   此前只在预算**耗尽之后**补一句"请直接给结论"，模型是"被掐断后补答"；现在提前一轮收敛。
   该机制对全部 runner 消费者生效（诊断 PM 10 轮 / ResearchManager 24 与 3 轮 / 心跳 6 轮）。
   循环外的强制收尾轮优先使用 run 剩余墙钟，且至少保留 150s（传输层单次 120s
   上限 + 30s 余量），避免收尾调用走完整重试链把会话单飞无限占住。
1. **预算制替代圈数制**：maxTurns 降为保险丝（长任务场景放宽到 24），主约束是
   token 预算（复用诊断 `creditRunTokens` 先例，抽到 agent 模块）+ **无进展判定**
   （连续 3 轮无 scratchpad 更新 → 触发复核）。
2. **上下文工程**（长循环不迷路的关键）：
   - **内置 `update_notes` 工具**：模型主动把中间结论写进 scratchpad；
     compaction 时 scratchpad **永不摘要**——丢上下文只能丢工具结果，不能丢结论
   - **compaction**：历史超阈值（60% token 预算）→ fast model 把旧工具结果摘要化，
     保留最近 N 轮全文 + scratchpad 全文 + TaskContract
   - **大结果降级**：工具输出超长 → 截断 + 提示"detail 方式取回"
     （MCP 四阶段网关已有先例，泛化成 runner 服务）
3. **TaskContract 驱动终止**：每 4 轮 fast model 对照 `successCriteria` 自检
   （YES/NO + 缺什么），YES → 产出收尾。"何时停"从圈数变成目标语义。
4. **plan-replan**：首轮要求产出计划（写 scratchpad 逐项打勾）；复核层
   giveUpSubgoal 时触发一次 replan（重写剩余计划）。

> 落地注（审计 2026-11-12）：
> ① 大结果降级未实现（第三道防线暂缺）——留后续批次；
> ② token 预算以 `maxChars` 字符估算替代（agent 模块不接 token 计量，全局闸门仍在
>    HttpLlmClient）；③ plan-replan 简化：giveUpSubgoal = 注入"就地收尾"而非重写
>    计划（换路重写留后续）；④ 无进展检测落地为笔记提醒（非触发复核）；
> ⑤ HITL 挂起类型为 `AgentRunner.Suspended`（非 SuspensionHandler）；
> ⑥ P0 修正：挂起时同 reply 兄弟 tool_call 补占位结果（防恢复请求悬空 tool_call 400）。

### 2.4 迁移与接线

| 消费者 | 预算 | 复核 | 说明 |
|---|---|---|---|
| `ChatAgent.handleGeneralChat` | `CHAT_MAX_TURNS=8` / 15 分钟墙钟（2026-11-22 由 3→6→8 上调：3 轮对多步研究太紧，实机撞到） | 关（对话快进快出） | HITL 挂起/恢复语义上收到 runner（`SuspensionHandler`，泛化 ChatHitlStore 模式） |

> 落地注（批次 B1）：ResearchManager 已迁移；ChatAgent 迁移含 HITL 挂起语义上收
> （SuspensionHandler 泛化），单列为 **批次 B2**——恢复流敏感，独立交付。
| `ResearchManager.synthesizeAgent` | 大（maxTurns=24 + token 预算） | `LlmReviewPolicy` | **同时完成 Route B Phase 4 遗留的 DIAGNOSIS_MODE=agent 完全接线** |

SSE 进度事件照旧（`ResearchOrchestrationAbility` 合成事件模式）。

### 2.5 验收

- `DIAGNOSIS_MODE=agent` 真实跑通一例，结论与 DAG 路对照合理性
- 长任务（如"研究某板块全部成分股资金面"）验证：compaction 触发后 scratchpad
  结论保留、token 不超预算、criteria 提前收尾生效

### 2.6 工具面一览（agent 可见的能力，2026-11-20 增补）

| 工具 | 所在能力组 | 用途 | 谁的工具面里有 |
|---|---|---|---|
| `get_latest_diagnosis` | diagnosis-history | 读**已缓存**的诊断（不发起新诊断）；该代码有诊断在跑时返回 `{state:"running", progress:[…], previous?}`（进度 + 上一次可用结论）；最近一次尝试 failed/cancelled（60 分钟内）时返回 `lastAttempt` + `previous` | chat / 诊断内部 |
| `get_diagnosis_progress` | diagnosis-history | 只读查诊断任务进度：`runs[].currentNode / completedNodes / nodeCount / nodes[].elapsedMs / percent / timeoutMs / remainingMs / cancelRequested / error`（进程内快照，只保留最近 3 个 run；当前节点来自 DAG 的 `DiagnosisInterceptor` 事件） | chat |
| `run_diagnosis` | diagnosis-run | **发起新诊断**（`{code?, name?, depth?: quick\|light\|full, waitSeconds?: 0–60}`）。**异步优先：发起后立即返回 `{state:"running", timeoutMs:…}`**（full 通常更慢；硬预算 `DIAGNOSIS_TIMEOUT_MINUTES` 默认 25 分钟）；`waitSeconds>0` 时最多等这么多秒，拿到就返回精简结果 + `report_url`；返回 running 后 DAG 成功/失败会自动在发起会话追加一条助手消息（`DiagnosisChatNotifier`，同步拿到结果不重复；会话正忙短暂等待后写入）；同 (code,style,mode) 在跑返回 `state:running` + `inFlight[]` 实际 mode/style（不同 depth 可并行）；进度用 `get_diagnosis_progress`，取消用 `cancel_diagnosis`；完成后经 `diagnosis.done` 事件通知（TUI 下一轮输入前打印一行，WebUI 走 SSE） | **仅 chat** |
| `cancel_diagnosis` | diagnosis-run | 取消该代码在途诊断（`{code, mode?}`）；置 cancel → 中断 run 线程 → DAG 节点边界 stop；异步生效，随后状态见 `get_diagnosis_progress.cancelRequested/state`。HTTP 对应 `POST /api/analysis/{code}/cancel?mode=` | chat |
| `ask_analyst` | orchestration | 诊断内部向 7 位分析师追问 | 诊断内部 |
| `screen_stocks` | screen | 全市场筛选（`{criteria?=maGoldenCross, market?=CN, limit?=10(≤20)}`）。**全市场快照，单次 2–5 秒**；结果进程内缓存 60s；只返回命中前 limit 只。**`source`**：`live`（实时快照）/ `local`（实时为空时回退本地 `kline_daily` 最近 30 个交易日自算 MA 金叉，缓存 30s，文本注明「基于本地最近收盘（YYYY-MM-DD）」） | chat |
| `get_sentiment` | portfolio-sentiment | 自选股情绪（`{market?=CN, account?=default}`）：偏多/偏空/中性 + `missingDiag`（未诊断只数）。**基于已有诊断，不触发新诊断** | chat |
| `compare_diagnoses` | compare-stocks | 多股只读对比（`{codes:[2–5], fresh?}`）：诊断结论取最近一次 + 现取行情/估值；缺诊断进 `missing`。**只读**——需要补诊断时返回指引，由模型逐只调 `run_diagnosis`（异步不等待） | chat |
| `search_news` | market-data | 新闻搜索：返回带 `source/asOf/degraded`（源 eastmoney；**>7 天**判落后；空结果同样标降级） | chat / 诊断内部 |
| `get_fund_flow` | market-data | 资金流：`source/asOf/degraded`（源 eastmoney；源端通常滞后 1 天，**>2 天**判落后） | chat / 诊断内部 |
| `lookup_stock` | quotes | 名称/代码检索：`source=local-index asOf=—`；无命中如实标 `degraded=true（本地股票索引无匹配）` | chat / 诊断内部 |
| `aigu_diagnose` | aigu-framework | 艾古框架诊断（`{code, asOf?, preset?=framework\|calibrated\|calibrated-pressure\|theory}`）：结论/基元（P、上方筹码、量比、RSI、52周位置、ATR）/最近 HVN/箱体/波浪/仓位系数/离场信号 + 触发·否决·黄牌·空头镜像·观察项；与策略、BiasHunter 共用同一 `AiguAssessment`。只读 | chat / 诊断 agent 模式 |
| `backfill_data` | data-router | 深度补数（`{code\|all, phases?, since?}`）：异步启动、single-flight、断点续补；`since` 早于地板明确拒绝；写操作，**必须经 HITL 审批**。触发后立即返回，可继续对话，用 `get_job_status(kind=backfill)` 查进度 | chat |
| `screen_strategy` | strategy-screen | 动量/AIGU 批量评分筛选（`{strategy, minScore?, minCoverage?, date?, limit?}`）：自动选择最近有评分文件的日期，返回 asOf/staleDays/coverage/missing；`staleDays>1` 明确告警，不静默冒充最新。AIGU 候选必须再调 `aigu_diagnose` 二次确认 | chat |
| `screen_fundamentals` | fundamental-screen | 本地财报+收盘价筛低估值/成长/ROE/市值；PE/PB 为绝对口径，分位用 `batch_valuations` 核实 | chat |
| `batch_valuations` | quotes | 2–20 只批量 PE/PB 分位、股息率；单只失败不中断 | chat |
| `aigu_diagnose` | aigu-framework | AIGU 触发/否决/黄牌/观察项二次确认；`aiguScore` 不能替代 | chat |
| `get_job_status(kind=backfill)` | data-router | 补数进度（`{phase?}`）：running/status/sinceDate/`requestedPhases`/各阶段 completed/total/errorCount + `pausedReason`/`pausedUntil`（暂停到期自动续跑）；未请求阶段显示 `not_requested`，不再伪装成 `pending`；**不含 doneCodes/errors 明细** | chat |
| `get_pulse` | pulse | 个股快照（`{code}`）：一次返回行情（price/changePct/quoteAsOf + `source/asOf/degraded`）与**最近一次**诊断（decision/confidence/position/at）；无诊断时 `lastDiagnosis:null` + hint。**只读，不触发新诊断**；停牌（无成交）时 asOf 回退本地最后交易日 | chat |
| `get_diagnosis_trend` | diagnosis-history | 历史诊断走势（`{code, limit?=10(≤50)}`）：按时间列出决策/置信度 + `trend`（首次/维持/转向，bullish/bearish/neutral 口径同 `get_sentiment`）+ `changes`（真正换向的点）+ `confidenceDelta`。**只读历史，不触发新诊断**；无历史返回 `{state:"none", hint}` | chat |
| `get_system_status` | ops-status | 系统状态 + 精简指标（只读）：health 给 overall/检查项（截断 20 + checksTotal，不做实时新闻请求）；metrics 给 uptime、诊断成功率/错误率、缓存命中率、最慢接口 top3、LLM token；scheduler 给定时任务状态/下次计划/心跳 | 长尾（tool_search） |
| `audit_price_factors` | market-data | 复权因子口径（只读）：`{factorVersion, factorFrom/To, priceFrom/To, factorGap, factorCount, events}`——解释"为什么价格口径不一致"；无覆盖记录时明确说明 | chat |
| `get_profile` | ops-status | 投资画像（只读）：风格/风险偏好（中文标签）/期限/资金；**无画像时提示去 `/profile` 设置，不发起 guidance 写流程** | chat |
| `batch_quotes` | ops-status | 多只报价（2–20 只，只读）：紧凑 `code/name/price/changePct` + 逐只 `source/asOf/degraded`；多于 get_quote 循环调用 | chat |
| `rebuild_periods`（+`get_job_status(kind=rebuild)`） | data-router | 深补/修复日线后重建周/月线（`{market?=CN}`）：**异步、纯本地派生，不消耗数据源配额**；single-flight 防重入（已跑返回 `state=running`）；进度 `get_job_status(kind=rebuild)` 返回 `{running,done,total,failed}`。免审批（本地幂等），触发写审计日志 | chat |
| `sync_events` | data-router | 公司事件同步（`{code}`，**底层按代码同步，无市场级批量**）：hithink 事件 → 事件表 → 一致性校验通过才按事件重建因子；未配置事件源时**明确报"未配置"**（不把 0 当成功），`synced=0` 时说明可能是无新事件/源端无数据/发散被门控。免审批（幂等），触发写审计日志 | chat |
| `audit_events` | data-router | 事件质量审计（`{code}`，只读）：事件法生成因子 vs 当前因子表（比值法）的 `comparedDates/maxDiffAbs/bigDiffDates/verdict`；长列表截断为最近 20 条 + `*Total`/`truncated`。用于解释"为什么复权口径不一致" | chat |
| `batch_analyze`（+`get_batch_status`） | batch-analyze | 自选批量诊断（`{market?=CN, mode?=quick|light|full(默认 light), force?=false}`；quick 走 PM loop≈light 的 1/5 token，full 最贵——**不静默归一，非法值明确报错**）：**异步**，发起即返回 `{state:"running", total, skippedToday, …}`；默认跳过**今日已有正式诊断（任意风格，quick/pm-loop 不算）**（`force=true` 才全量重跑）；`skipScope` 如实标注口径——light/full=`formal`，quick=`quick`（只认今日 pm-loop 条目）；同市场防重入；进度用 `get_batch_status` 查（running/done/total/errors/最近 10 条结果）。免审批理由同 `run_diagnosis`：目标限定用户自选、默认跳过已诊、防重入 | chat |

> 2026-11-30 增补：`compare_financials`/`dcf_valuation`/`event_study`（fundamentals）、
> `thesis_*`/`get_catalyst_calendar`/`research_note_save|list`（research）、
> `get_research_brief`/`export_research_report`（brief）、`watchlist_set_context`
> （portfolio）、`search_research_reports`（research-reports，东财研报元数据+PDF 链接，
> 不落全文）、`get_macro`（macro，CPI/PPI/PMI/GDP/M2 市场级序列）；`search_announcements(category=ir, days=…)` 覆盖巨潮投资者关系纪要/调研/
> 业绩说明会。工具面外的长尾能力经 runner 注入的 `tool_search`/`tool_invoke` 按需可达
> （只读自动放行，写操作仍走正常审批）。
>
> 异步语义（2026-11-20 改）：早期版本同步等 180/300s，真机 light 诊断 >180s 会把整轮对话卡死；
> 现在默认立即返回，`waitSeconds` 仅供需要短等的场景。
>
> `run_diagnosis` 刻意**只登记在 chat 的 AgentSpec**：PM 编排（pm-loop）与 analyst 的
> 工具面里没有它，否则诊断会自己诊断自己（防递归由 `ChatSpecTest` / `PmLoopSpecTest` 钉住）。

## 3. 经验闭环 —— 三个可独立交付的子闭环

### 3.1 闭环 A：诊断复盘自动化（最小，先做）

- **调度任务** `diagnosis-reflect`（进 `SchedulerModule`，复用 per-task 互斥 +
  状态文件原子写惯例）：每日扫描 DiagnosisMemory 中 decision 与后续行情矛盾的
  ticker → fast model 生成复盘条目 → 写回 MemoryStore（pattern 类型，30d TTL）
- reflect 进工具面：`reflect_diagnosis` 加进 diagnosis-history 能力组——
  调度批量 + agent 定向双通道

### 3.2 闭环 B：假设验证巡检

- **调度任务** `invalidation-check`：每日扫描到期 invalidation_tickets →
  取行情/基本面数据自动判定 validated/invalidated → 结果写 DiagnosisMemory +
  更新票据状态
- invalidated 且账户有该持仓 → WebhookClient 通知（既有管道）
- 本质：把 `/api/pulse/{code}` 单点查询变成 agent 主动巡检

### 3.3 闭环 C：参数实验（Route B Phase 3）

扩展 `BacktestAbility`（同组不新增能力组），四个工具：

```text
propose_experiment  从回测矩阵 + 复盘记忆提出标定假设（如 entryValueMin 45→50，预期 +5pp）
run_experiment      调 ParameterCalibrationService 跑网格子集，对照基线出 diff
read_experiment     读矩阵（收益/回撤/夏普/覆盖度）
save_calibration    提交参数变更建议 → experiments.db 新增 calibration_proposals 表
```

**安全栏（原则性）**：`-Dvalue.*` 产线参数**永远不自动改**——agent 只产出 proposal，
人审批（HITL 语义）或下次标定会话采纳。**agent 拥有实验权，没有产线权。**

### 3.4 验收

- A/B：一份到期票据自动闭环（状态 + memory 条目 + 通知可查）
- C：一次 propose→run→read 全链路出矩阵 diff，proposal 落库待审批

> 落地注（审计 2026-11-12）：① C1 挂靠既有 `auto_reflect` 调度（新增的是经验提炼层）；
> ② C2 巡检结果写 MemoryStore pattern（非 DiagnosisMemory——跨情景可复用，属改进）；
> ③ C3 `run_experiment` 并入 `propose_experiment`（后者=白名单校验+假设+对照网格提交）；
> ④ 标定运行期批量评分任务自动跳过（标定经 System.setProperty 全局改 value.* 旋钮）；
> ⑤ reflectContradictions 加当日新鲜度门（不重复烧 fast model）。

## 4. 实施批次

| 批次 | 内容 | 规模 | 依赖 |
|---|---|---|---|
| A | 复核层：ReviewPolicy + dispatchWithVerdict + beginRun + runner 包建立 | 小（~2 新文件 + 2 接线） | 无 |
| B | AgentRunner：预算 / scratchpad / compaction / criteria 自检 + 两循环迁移 + MODE=agent 接线 | 中（核心 1 类 + 迁移 2 处） | A |
| C1 | 闭环 A：diagnosis-reflect 调度任务 + reflect_diagnosis 工具 | 小 | 无（可与 A/B 并行） |
| C2 | 闭环 B：invalidation-check 调度任务 | 小 | 无 |
| C3 | 闭环 C：四实验工具 + calibration_proposals 表 | 中 | B（复用 runner 跑分析） |
| H1 | 心跳骨架：AgentHeartbeat + StateDigest + Phase 判定 + no-op 空转 | 小 | B |
| H2 | 行动菜单 + 心跳 AgentSpec + 票据验证/新鲜度补采两类行动 | 小 | H1 |
| H3 | 判断性推送（复合信号）+ pendingSubgoals 跨心跳续跑 | 小 | H2 |

## 5. 风险与对策

| 风险 | 对策 |
|---|---|
| 复核 + criteria 自检增加 LLM 调用成本 | 全走 fast model；复用 `LLM_MAX_CONCURRENCY` 全局闸门 |
| compaction 信息丢失导致长循环迷路 | scratchpad 不可摘要原则；摘要仅作用于工具结果 |
| 自动巡检误报骚扰 | 判定带置信度，低置信只记录不通知 |
| agent 自改参数破坏已标定策略 | 安全栏：proposal 制，产线参数人工审批 |

## 6. 明确不做（本轮范围外）

- `WebToolsService.LlmTool` 兼容桥拆除（已标注去向，等工具面稳定后单独做）
- web 前端 agent 化（TUI 已是参照规格，另立批次）
- 多 agent 协作 / 子 agent 委托（单循环跑稳后再议）
- 上下文工程的跨会话持久化（scratchpad 先做 run 内）

## 7. 心跳（B+C 交付后的收束形态）

> 落地注（批次 H + 审计 2026-11-12）：`HeartbeatClock`/`AgentHeartbeat` 驻
> **diagnosis/experience**（与 ExperienceLoop 同包）——StateDigest 需要市场/诊断类型，
> agent 模块保持域无关；配置注入用 `@Symbol("${HEARTBEAT_INTERVAL_MINUTES:30}")`
> （@Inject 是具名绑定不是配置——冒烟抓出的容器装配教训）。状态文件落
> `runtimeDir()/heartbeat.json`（易失域）。实测：空待办 no-op 仅 4ms 零 LLM。
> 折扣项：① 每日 token 总闸未接线（creditRunTokens 需 diagId，心跳暂无）；② 可观测
> 只有 lastReport（无最近 N 次历史/真实下一节拍计算）；③ StateDigest.contradictions
> 并入"未竟工作笔记"块；④ 心跳 tick 走独立单线程调度（主调度线程会被分钟级每日任务
> 占满，POST_MARKET 窗口会被吞——审计修正）；⑤ ensure_data 显式 autoAllow
> （否则心跳"补采"行动永远到不了执行层）；⑥ reflect_diagnosis 经 deniedTools 结构化
> 排除（正式复盘账本不归心跳）。
>
> 定位：**调度器保持笨（只当闹钟），agent 模块持有节拍与决策**。唤醒时机是运维问题
> （SchedulerModule 惯例），唤醒后做什么才是心跳本体。心跳 = Part 2 的 AgentRunner
> 自主决策 + Part 3 的行动菜单 + 交易历节拍——不单独立项，是 B+C 的自然合体。

### 7.1 类型设计（`agent/runner/`）

```java
public final class AgentHeartbeat {
    /** 每次唤醒 = 一次受限的 AgentRunner.run（心跳专用 spec + 小预算）。 */
    public HeartbeatReport tick(HeartbeatContext ctx);
}
public record HeartbeatContext(Phase phase, ZonedDateTime now, StateDigest digest) {}
public enum Phase { PRE_MARKET, INTRADAY, POST_MARKET, IDLE_DAY }   // 对齐 TradingCalendar（含补班日）
public record StateDigest(
    List<InvalidationLedger.Ticket> dueTickets,   // 到期/关键价逼近票据
    List<String> freshnessGaps,                    // DataReadinessService 缺口
    List<MemoryBrief> contradictions,              // DiagnosisMemory 决策-行情矛盾候选
    List<QueuedSubgoal> pendingSubgoals,           // 上次心跳未竟任务（跨心跳续跑）
    MarketPulse market                             // 指数/板块脉搏（QuotesAbility 现成）
) {}
public record HeartbeatReport(Phase phase, String action, String summary, boolean noop) {}
```

**StateDigest 拼装是确定性的、零 LLM**——票据/新鲜度/矛盾全部来自既有账本查询。
digest 为空且无 pendingSubgoals → **直接 no-op 返回，不调 LLM**（多数心跳应是空转，
这是成本大头）。

### 7.2 节拍

| Phase | 触发 | 说明 |
|---|---|---|
| PRE_MARKET | 交易日 08:30 | 隔夜消息 + 自选晨报热身 |
| INTRADAY | 盘中每 `HEARTBEAT_INTERVAL_MINUTES`（default 30，9:30-15:00） | 异动巡检 + 关键价验证 |
| POST_MARKET | 交易日 15:30 | 复盘 + 次日观察清单 |
| IDLE_DAY | 非交易日每日一次 | 数据自愈类轻巡检 |

**调度接线**：注册单个 `agent-heartbeat` 调度任务（5 分钟 fixed tick），tick 内由
`TradingCalendar` 判定 phase 与去抖——调度器不持有节拍表，agent 模块的
`HeartbeatClock` 持有（节拍逻辑与触发机制分离，换调度器不动决策）。

### 7.3 行动菜单分级（安全栏落点）

心跳**不是新权限系统**——是既有 AgentSpec 选择机制的一个实例：

```text
心跳专用 AgentSpec（heartbeat）：quotes + market-data + data-router + diagnosis-history
  + memory + invalidation 能力组子集；deniedTools 排除正式诊断/回测提交/组合执行。
行动三档：
  READ（查/算/写 memory）            → 自由
  WRITE_WHITELIST（更新票据状态/发通知/触发采集）→ 配置开启，默认开
  FORBIDDEN（改产线参数/删数据/正式诊断账本）     → 心跳永不触及
```

心跳产出仍是"非正式记录"——落 memory 不落诊断账本（PM 编排先例延续）。

### 7.4 预算与延续

- 单次心跳 `RunBudget(maxTurns=6, 小 token 预算, deadline)`——**一个心跳一个主行动**，
  做不完写 pendingSubgoals 落盘（`<dataRoot>/state/heartbeat.json`，AtomicWrite 惯例）
  下次心跳续跑（Part 2 的 checkpoint/resume 语义）
- 每日心跳 LLM token 总闸（复用 creditRunTokens）
- 每次 tick 幂等：票据验证、补采触发等动作幂等设计，心跳崩溃安全

### 7.5 可观测

心跳结果原子写状态文件；`GET /api/heartbeat/status`（最近 N 次报告 + 下一节拍）；
MetricsCollector 发 MetricEvent；`/api/events/stream` 可选推送心跳摘要事件。

### 7.6 实施与验收

- **H1**：AgentHeartbeat 骨架 + StateDigest 拼装 + HeartbeatClock + no-op 空转
- **H2**：心跳 AgentSpec + 行动白名单 + 两类行动（票据验证、新鲜度补采）
- **H3**：复合信号判断性推送（WebhookClient）+ pendingSubgoals 续跑
- 验收：单测钉死 phase 判定（含补班日）、空 digest 零 LLM 调用、预算截断写 pending；
  集成沙箱模拟盘中 tick → 到期票据被验证 → memory 写入 → /api/heartbeat/status 可查

### 7.7 风险与对策

| 风险 | 对策 |
|---|---|
| 心跳风暴（每次唤醒大兴土木） | 单次一个主行动 + 5min tick 去抖 + 每日 token 总闸 |
| 判断性推送误报骚扰 | 复合信号置信度门槛，低置信只记 memory 不通知 |
| 无人监督错误行动 | 行动三档 + deniedTools + 产出不落正式账本 |

### screen_strategy 调用示例

```text
用户：帮我找动量强势股
→ screen_strategy(strategy=momentum, minScore=65, limit=10)

用户：找 AIGU 候选并确认
→ screen_strategy(strategy=aigu, minScore=70, limit=10)
→ 对前 N 只调用 aigu_diagnose

评分文件滞后时：
→ screen_strategy 自动回退到最近有评分的日期，输出 staleDays；
   staleDays>1 只告警并保留候选，不假装是最新评分。
```
