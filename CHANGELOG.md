# 变更日志

## Unreleased — 2026-12-25 诊断本地模型适配

- 新增 `LLM_REQUEST_TIMEOUT_SECONDS`（默认 120s，1–3600s）：慢速本地模型可通过 `LLM_MAX_CONCURRENCY=1` + 更大单请求超时避免 7 分析师并发排队被 120s 截断。
- 回收旧 worktree 中可复用的修复：5 个 store 用 `PRAGMA table_info` 探测/补列，避免每次启动吃异常并打印 WARN 堆栈；`dist/bin/free.sh` 缺 jar 时不再被 `set -e` 提前退出，保留可读报错。`docs/known-debt.md` 按 2026-12-25 复核重新登记仍在发生的 market.db 事务排他竞争。
- TUI 输出布局：用户输入后加一条同宽强线，与整轮输出结束后的强线对称（输出正文两侧各一条）；工具摘要只用弱点线，报告内部不画贯穿线。异步诊断通知、`/diag` 与挂起审批续跑后同样收口。补回归测试。
- TUI 诊断完成/失败通知改为显示“股票名称（代码）”（如 `贵州茅台（600519） 诊断完成`）；诊断事件 feed 增加 `name` 字段，缺失时回退旧版仅代码显示。
- TUI 输出收尾：去掉最终 divider 前的多余空行，让工具调用摘要与下方分割线贴合，减少版面空隙。
- TUI 报告渲染 v2：新增 `TuiDiagnosisReportRenderer`，按结构化字段着色（诊断结论、决策语义色、证据、数据缺口、失效条件）；纯文本【…】分节也能变成层级标题，`NO_COLOR` 可读。诊断 chat 响应的 TEXT 增加可选 `report` 字段（Web 兼容），不依赖模型写 Markdown。
- TUI 分隔线分层：恢复工具摘要上方的弱点线（`┄┄ 本轮工具调用 N 次 … /trace 查看详情` + 工具名第二行）；完整报告详情由「<code>诊断结果」在 TUI 本地读账本展开，包含多空辩论、艾古观察员、关键假设和 7 份分析师；诊断过程进度改为单条 live 行，不再把每个完成节点刷进历史。
- 合并后审计修复：TUI 实时完整诊断重新保留「投资计划」区块（仅该字段在折叠态可见）；两处新增 TUI 断言统一归一化 Windows CRLF；修正单请求超时方法注释；`docs/known-debt.md` 改按 v0.1.17 已缓解范围 + 剩余读取面描述；补 `ChatDiagnosisCommands.reportMap` 字段回归。

## 0.1.17 — 2026-12-25

### 审批最小化（2026-12-24）

- 读操作和低风险本地写不再逐次审批：只读 HEAVY（`batch_valuations`/`screen_fundamentals`/`screen_strategy`/`aigu_diagnose`/`factor_validate`/`screen_factor`/`refresh_data`）、用户发起可重入分析（`run_diagnosis`/`batch_analyze`/`ensure_data`/`submit_backtest`）、本地账本写（`thesis_*`/`research_note_save`/`reflect_diagnosis`/`factor_create`/`factor_run_cancel`/`run_research_task`/`propose_experiment`/`save_calibration`）由 owner `autoAllowHeavy`/`autoAllow` 放行；HEAVY 的并发限流保留。
- 仍逐次确认：`backfill_data`、`submit_calibration`、`factor_run`、`goal_auto`、`goal_validate`、`loop_create/update/delete`、`delete_research_task`（`alwaysAsk`），以及 `memory_write`、`create_research_task`。`permissions.json`、AUTO/READONLY、TRADE 边界不变。
- 不可挂起循环继续剔除 preflight=ASK 工具；可挂起 chat 路径的 HITL 流程不变。默认 chat 工具面的 ASK 集合由完整容器测试钉住。
- 修复 `get_macro` 在启动全市场采集期间偶发「数据库事务冲突」：`MacroStore` 只读查询改走 `BatchReadPool` 的同文件私有连接池，写路径先过 `DbWriteGate`；`stale()`/本地查询也改为按序列降级，单次读取被拒不再让整个工具失败。补采集线程持共享池事务时 `get_macro` 仍成功的回归。
- 读路径事务竞争治理（P0/P1）：`KLineStore`、`FundamentalsStore` 的只读入口在容器中统一注入 `BatchReadPool`（读池跟随 config 的 `freeway.db.url`；事务内读仍走主池）；`coverageRows/queryHistory` 等不再把竞争吞成空数据，命中事务竞争时抛 `DbRejectedException`；HTTP 全局映射为可重试 503 `db_busy`，`ToolErrorClassifier` 把 DB 事务竞争归为 `RATE_LIMIT`，只读工具自动重试一次。


## 0.1.16 — 2026-12-24

### 主动打磨

- CI 从仅 `v*` tag 触发改为 PR / main push / tag / 手动触发自动门禁；live-release 仍 tag-only report-only。修两处测试隔离抖动：`CompletenessGateDegradedTest` 不再依赖不可变 Set 的迭代顺序（显式选 `DiagnosisKeys.CODE`）；`DiagnosisProgressRegistryTest` 补 `@BeforeEach` reset，避免前序测试残留 run。顺手重建 stale 的前端打包资源（源码哈希与 build-info 对齐）。
- MCP 端到端验收：101 个 MCP 工具经真实 `McpExternalAbility` + `AgentRunner` 走两段审批（外层 `mcp_call_tool` → 内层显式 ASK → 批准后执行一次）；新增真实 stdio 子进程 `McpNestedHitlLiveTest`（含真实 mcp.json 加载、外层 modifiedArgs、拒绝不调用），CI 单独 step 以 `HARNESS_LIVE=1` 只跑该 live 类。
- PM-loop quick：宿主 `AnalysisEvidencePack` 现注入首条 user message（4000 字符上限、动态证据不进 system prefix），工具循环在生成结论前可见；无证据时 prompt 与原样一致，完整 pack 仍附着结果。补齐 promptText 截断与 PmLoopDiagnosis 捕获测试。
- 文档纠正：factor-panel-design 中旧的“下一步跨日期批量复用”已标注由 Phase 3 滚动 KLineWindow 落地，避免重复排期。
- KD-06 继续：新增 `ChatDiagnosisCommands`，从 ChatAgent 抽出 quick/深度诊断路由、同日报告复用、诊断结果格式化、`recordDeepDiagnosis`/`appendAsyncDiagnosisMessage` 与相关 helpers（ChatAgent 2203→1932 行）；会话写入/日志仍由 ChatAgent 回调，外部 API 不变。


### P1–P3 审计打磨

- 嵌套 HITL 续跑：同批其他待批卡在二次挂起后重新确认（不再丢失决定/成为永久待审批）；外层 modifiedArgs/备注/remember 随 continuation 持久化；嵌套 callId 唯一；非可挂起调用保留文本 fallback；默认 ASK 才可由外层批准覆盖，alwaysAsk/TRADE 不绕过。
- 诊断进度：`requestCancel` / `finish` 原子化，修掉取消与完成竞态留下永久 active run 的 single-flight 泄漏；补竞态回归。
- 策略 panel 快路径改走 `TradingStrategy.panelGate()` capability；不支持 panel gate 的策略自动回退冷路径；补 policy 测试。
- 后续审计观察：momentum 质量门用 capability 恢复 2 季度查询窗口；评分排名统一到 ScoringProfile 权威分（fresh/cache-head/BatchScoreEngine 一致，policy.score 不再采信策略自定义 discrepant score）；value-class 拒绝归因改由策略可选 capability 提供，不再按 profile id 推断。
- 鉴权/巨型类收口：删除已空转的 `ChatAuthFilter`、83 个 handler 的无用 `AdminAuth` 注入和过期 `tokenRequirementApplies`；structure gate 改为拒绝 handler 残留 AdminAuth；清理调度器抽取后的死 imports/局部量及旧注释；修 doc gate 角色计数/自测、toolchain 文档单源。

### P3 架构债（收尾）

- KD-10：MCP >100 代理内层显式 ASK 支持可恢复嵌套审批（AgentRunner 二次 Suspended + 内层审批卡 + 继续外层 call）。
- KD-09：`scripts/check_doc_gates.py` 文档/版本门禁（API route 对拍、DAG/角色/dataset 计数、全部版本 marker），纳入 check-structure 第 11 组。

### P2 架构债

- KD-05：`StockScoreCodec` 统一 StockScore JSON 字段表与 strict 解码（JSONL / analytics `ScoreCacheEntry` 共用）；`StockScore.toJson/fromJson` 委托 codec；`ScoringProfile.require()`，`StockScore.compositeFor` 与评分入口对未知 profile fail-fast，不再静默回落 VALUE。
- KD-07：删除 84 处 handler 内 `AdminAuth.require*` 与旧 require/requireStrict 语义；`ApiAuthFilter` 成为唯一 `/api/**` 鉴权入口，结构门禁禁止 handler 再调用；直接 handler 的鉴权测试迁到 filter。
- KD-06（触发式收口）：抽出 `ScoreCacheStore`（评分缓存 I/O 从 ScoringSignalProvider 移出）、`SchedulerTasks`（调度任务体从 SchedulerModule 移出）、`ChatPrompts`（ChatAgent system prompt 独立 + 测试）；无行为变化。
- KD-08：`CollectSettings` 迁到 `market.collect`；applier 的 @Symbol 默认值引用常量；DeepSeek base/model 默认只在 `LlmProviders`；新增 `scripts/tool-versions.env` 供 build.sh/CI 使用并加单源门禁。
- KD-04：新增 `StrategyScoringPolicy`（从 `TradingStrategy` 能力位构造，保留 profile 兼容工厂）；`BatchFactorPipeline` / `BatchScoreEngine` / `ScoringSignalProvider` 共用 policy，删除 profile-specific gate/BSE/标准化分支；新增 `StrategyPlanFactory` 统一策略构造/评分源/组合/override/custom scoring/warmPanels，`BacktestRunService` / `ParameterCalibrationService` / `SchedulerModule` / `StrategyProvider.create` 改走单一装配入口。
### P1 架构债收尾

- KD-02：ToolRuntime guard/aborted/abandoned workers 收进显式 `RunScope`；删除 static ABANDONED 与所有手动 resetRun；AgentRunner.run/resume 自动拥有 scope；独立 dispatch 入口显式起 scope。
- KD-01 B1：batch / compare / report refresh 直调改为 `DiagnosisRunService.runFresh`（统一 evidence、InFlight、Progress、指纹、落账）；batch 今日跳过抽为 `DiagnosisTodayPolicy` 并以 canonical mode 判断 quick；HTTP batch 的 quick 不再被归一成 full。三个 fresh 入口均落账本（compare/report refresh 行为变化）。
- KD-01 B2：`DiagnosisProgressRegistry` 成为唯一诊断 run 状态（新增原子 `tryBegin` / active lookup）；`DiagnosisInFlight` 退化为兼容读取 facade。service 单次取得 lease 并对 DAG/quick 成功统一发一次 result 事件。
- KD-03：AgentRunner 业务错误文案分支移除，legacy 分类收口 `ToolErrorClassifier.legacyOutcomeFailed`，非 legacy 仅看显式 status/errorKind；`ask_analyst`/`get_indicator` 返回 ToolReply.error；通用 runner prompt 去掉领域例子；新增 AgentRunner 域无关结构门禁。
### 架构审计收尾（MCP 审批 / Executor 生命周期 / 知识层清理）

- MCP：新增 `Ability.autoAllowHeavy` 给 `MCP_APPROVAL=allow` 的显式 opt-in；HEAVY 默认仍 ASK。>100 工具时 `mcp_call_tool` 标 HEAVY，内层真实工具经 `ToolRuntime.dispatchNested` 走同一 preflight/守卫/审计（共享会话/guard 上下文），AUTO 不能绕过代理，per-tool DENY 仍阻断；补 4 条回归。
- Executor：新增容器拥有的 `BackgroundExecutor`，AppModule stop hook 关闭；`RunDiagnosisAbility` 和 `SubagentTaskManager` 注入共享执行器，不再每次 newVirtualThreadPerTaskExecutor/无托管。
- 清理：删 `DocumentKnowledgeIndex.search`、`documents_fts` 维护（检索唯一真源=knowledge_chunks_fts）；WebToolsService 直接返回 ToolDef，删 LlmTool DTO/fromLegacy 桥；补文档（rag/STORAGE/approval-v2/tool-governance/configuration）。
### 全仓架构审计与收敛（2026-12-23）

- 新增全仓模块审计报告 `docs/architecture-audit-2026-12-23.md`；按模块记录已修/健康面/按触发条件的剩余项，并回填 `docs/known-debt.md`。
- 修复前端 `/api/screen` 仍按旧数组契约消费 envelope 的真实断裂（`stocks[]` + `signal` 列），新增 store 回归。
- 诊断 `quick|pm|pm-loop` 在 `DiagnosisRunService.Request` 边界统一归一到 `pm-loop`（缓存指纹/InFlight/Progress 一致）；`run_diagnosis.report_url` 改为真实 `/api/analysis/{code}`。
- 消除 `weeklyTrendConfirm` 按策略 id 猜默认值的入口漂移（以 TradingStrategy 能力位为准，显式 knob 才覆盖）；score cache 统一 `score desc, code asc` 排序；`ScoringProfile.find` 接管 quant alias。
- 补齐 ToolRuntime 长轮询名单（get_diagnosis_progress/factor_run_status/task_wait）；清理 market 未用 flow/MCP 依赖；analytics env 与 Java/Python 数据集注册表口径同步（导出 19 = 读取 18 + diagnosis_outcomes 账本）并加漂移测试。
- 修正长期记忆真源（SQLite memories；md 为导出）、ops curl 404、KlineStore 拼写、设置页 Tab、工具计数与 mcp_tool_detail 说明；新增 KlineStore 结构门禁。
### factor_validate 前瞻收益研究证据

- `factor_validate` 新可选参数 `horizons`（1..120 交易日）：用 provider 后复权 close 计算未来收益；返回 `research.byHorizon`（截面 RankIC mean/std/ICIR/正占比、5 分层未来收益、top-minus-bottom、单调性、top 桶换手、年度 IC 稳定性、flags），并记录 tests（horizons×7）与样本内/多重检验/成本 caveats。
- 默认不传 horizons 不改变原描述性 evidence 报告；日期不足的 horizon/日跳过并计数；补合成单调因子（正 IC/正向分层/零换手）测试。

### 直调诊断入口证据补齐与自定义因子证据收敛

- 批量诊断、`/api/compare`、报告 `?refresh=1` 的直调 DiagnosisGraph 路径统一经 `AnalysisEvidenceService.buildSafe` 生成并传入 evidencePack，保存记录也带 pack；buildSafe 异常返回 null、不阻断诊断。
- 自定义因子证据逐项读取异常写 `custom-factor-error:<ref>`；证据上限 30 条（published 优先），溢出写 `custom-factors-truncated:<total>`；补上限/错误 flag 测试与文档。

### Factor 版本迭代与校验报告账本

- 新增 `POST /api/factors/{id}/versions` → `FactorDslRegistry.createVersion`：从现有因子创建下一版本 DRAFT（同 id 单活跃 draft；旧版本保持不变；`factor_create` 仍 initial-only）。
- `validateAndMark` 的 validationId 改为内容寻址（sourceHash/版本/params/日期/报告），校验通过且覆盖率≥60%时先写 `validations/<validationId>.json`（0600）再标记 validated；新增 `GET /api/factors/{id}/validation` 读取报告。
- 补版本迭代/单 draft/旧版本保持与报告落盘测试；文档同步。

### registry 读路径 fail-closed 与成交量字段口径

- `FactorDslRegistry.get/list/gcPreview` 在 registry.json 损坏且 artifact 无法重建时不再静默返回 null/空列表：抛出 `RegistryCorrupt`，HTTP 全局映射 500 `store_error`（artifact 完好时的只读重建保持原行为）。
- DSL `volume` 统一换算为股（`Canonical.toShares`，688 与非 688 一致）；`fieldRegistry` 升至 2，custom factor panel key 用 `max(artifact.fieldRegistry,2)` 自动淘汰旧口径缓存并同步文档。

### DuckDB 后端一致性、预热自愈与原子发布

- `analytics.duckdb.dir` 成为 reader/exporter/status/venv 共用的目录解析入口（生产构造函数不再硬编码默认目录）。
- 预热将可修复的 `unknown` dataset manifest 纳入重导目标；预检异常纳入 failure backoff。
- Parquet/SQLite 语义对齐：queryRaw 过滤 `isValidBar` 无效 bar；SQLite factor reads/coverage/anchor 统一 `factor > 0`；latestFetchedAt 先取每个 report_date 的最新修订；custom_factor_panel 指纹忽略非法日期文件名。
- 导出原子发布：第二次 rename 失败会回滚 `.old-*`，下次导出开始恢复中断留下的旧目录；补故障注入与孤儿恢复测试。

### Factor DSL 期全面审计收敛

- 修复 Factor DSL 生命周期断链：新增 AdminAuth 保护的 `POST /api/factors/{id}/validate`，draft 样本校验通过且覆盖率≥60% 才晋升 validated，并记录 validationId；`factor_validate` 保持只读。补测试与文档。
- 修复 DSL 基本面 PIT：读取全部财报修订，按 observed_date→publish_date→report+90d 选当时可见版本（与 BatchFactorPipeline 同口径）；补修订可见性回归。
- 修复分析证据正确性：条件基准分位改用扩张窗口（去前视）；`evidence-unavailable` 不挂 claim refs；snapshotId 弃用 manifest 导出时间戳、纳入 flags；横截面剔除停牌/旧 bar 并用数据日行业快照；JSONL parseEntry 恢复 assumptions/orchestration/failedNodes。
- 修复组合归因：无评分时 composite/coverage 为 null、按绝对贡献排序、成本价回退写 flag；自定义评分缓存 key 隔离 strategyId；factor_run 完成后释放内存 values；`ts_rank`/value 类型/if 分支/参数默认值范围校验修复；清理 35 个未用 import 与重复定义。
- 文档计数/状态收敛（18 读取型 + diagnosis_outcomes = 19；P0–P2 状态与已知边界），新增 `docs/factor-dsl-era-audit.md` 记录审计范围、已修复项与未修复债务。

### 分析内容增强（P0–P2）

- 新增 `AnalysisEvidencePack`（`analysis-evidence-v1`）：诊断前由宿主固定本轮评分、维度分、因子贡献、覆盖率、缺失项、快照 ID、DuckDB manifest 生成时间与质量 flags。
- `DiagnosisRunService` 生成证据并注入 DAG 的 PM 最终输入；`DiagnosisResult` 新增可选 `evidencePack`（旧构造兼容），JSON/SSE、JSONL 历史与 HTML 报告都保留/展示。
- 无评分器/无分析层/低覆盖时降级为带 flag 的空包，不阻断诊断；新增证据包纯函数、序列化与报告回归测试。详见 `docs/analysis-evidence.md`。
- 新增 `DiagnosisReportV2`（`diagnosis-report-v2`）：把 key_factor/invalidation/confidence_basis/assumptions 作为 `claims[]` 绑定 `evidence:<snapshotId>`，附 dataQuality 计数；`GET /api/analysis/{code}/report?format=json|v2` 可返回结构化档案。当前为快照级引用。
- P1 横截面（首项）：`AnalysisEvidencePack.crossSection` 用 DuckDB 的最近 30 交易日收盘价 + PIT 行业快照，计算个股 5/20 日收益、全市场/同行业 20 日收益分位、市态中位数/上涨占比/P90-P10；样本不足显式 flag，不伪造分位。
- P1 因子校验证据：`factor_validate` 报告新增 `evidence`（descriptive）：按年稳定性、相邻日 rank persistence（Spearman）、research 充分性经验判断与「尚无 forward-return IC/分层收益/样本外验证」caveats，避免把 `valid=true` 当成预测有效。
- P1 自定义因子进入证据包：`AnalysisEvidencePack.customFactors` 枚举 published/validated Factor DSL 因子，读取默认参数 PIT 自定义面板的当日值与截面分位；缺失/非默认参数面板不入、不虚构；纳入 snapshotId 与 prompt/JSON。
- P1 诊断 outcome/校准账本：`DiagnosisMemory.calibrationLedger` 全局汇总已复盘条目的方向命中率、平均置信度、calibrationError、Brier score、置信度分档、byStyle 与 caveats；`GET /api/memory/calibration` 可读。DuckDB `diagnosis_outcomes` 输出数据集从 memory JSON/JSONL 导出（排除 pending、去重、按年分区）。
- P2 历史条件基准率：`AnalysisEvidencePack.conditionalBaseline` 用 HS300 近 5 年日线的 20 日收益分位匹配历史同日，给出未来 20 日上涨概率/中位/P25/P75 与无条件基准；带 small-sample、overlapping-windows、multiple-conditions-tested 警示。
- P2 组合因子暴露/归因：新增 `GET /api/portfolio/factor-exposure` 与 `PortfolioFactorAttributionService`，按当前持仓市值权重汇总评分维度/因子贡献/覆盖率，显式标记未评分权重与 `no-scored-holdings`；`Holding` 增补 marketValue。明确是当前评分敞口，不是已实现收益/PnL 归因。

### 腾讯行情 live 测试与分钟入口修复

- `TencentKLineClient` 返回结果按请求的 `[from, to]` 过滤（首屏不带日期，盘中/历史 `to` 曾把窗口后的最新数据交给调用方）；新增范围边界回归。
- `TencentMinuteClient` 分钟线入口顺序改为 `ifzq.gtimg.cn` → `proxy.finance.qq.com/ifzqgtimg` → `web.ifzq.gtimg.cn`：`web.ifzq` 的 `mkline` 当前 301 到 NXDOMAIN 的 `web3.ifzq.gtimg.cn`，先走可用镜像、保留末位兜底并共享冷却台账。
- `TencentKLineClient` 日/周/月 K 线路径从旧 `fqkline/get` 迁到 `newfqkline/get`：三入口结构/数值实测一致，避开旧接口间歇 501 与「缓存历史 + 当天实时价」拼接问题；`start` 被新接口忽略，分页改由 `end` 回退并保留 `[from,to]` 过滤。
- `TencentKLineClientTest` 的 raw/qfq 锚点断言改用上一完整交易日，避免盘中两次请求间价格跳动造成 live flake。

## 0.1.15 — 2026-12-23

- 修复分析层按需导出状态竞态：`lastSuccessAt` / `lastFailureAt` 在 job 进入终态前发布，避免 `status()` 看到 `state=succeeded` 但 `lastSuccessAt=null` 的撕裂快照；补充 40 轮时序回归。

> 本文件只记录版本变更。工程现状见 [AGENTS.md](AGENTS.md)，数据布局见 [STORAGE.md](STORAGE.md)，专题设计见 `docs/`。
> 约定：现状文档不写变更史；历史只留在本文件与 git 记录里。

## 0.1.14 — 2026-12-23

### 目录布局收敛：HOME 固定 / APP_DIR 探测 / DATA_DIR 可配

- **DataLayout 重写（去掉 XDG 双轨）**：`HOME` 固定 `~/.free-harness`（用户级全部目录 + config/logs/runtime，不可配置）；`APP_DIR` 探测（部署态=jar 安装根；开发态=仓库主根，git worktree 解析 `.git` 文件 `gitdir:` 指回主仓库根，共用主仓 `data/`）；`DATA_DIR` = `-Dharness.data.dir` > `HARNESS_DATA_DIR` > `<APP_DIR>/data`，就是市场类数据目录本体（market.db 直接在里面）。删除 `LayoutMode`（legacy/xdg）、`XDG_*` 变量读取、`HARNESS_APP_DIR`/`HARNESS_CONFIG_DIR`/`HARNESS_LOG_DIR`/`HARNESS_RUNTIME_DIR` 及 `ephemeralDir`（`http.port`/`app.pid` 归 `HOME/runtime`）；不可写报错按平台给出路（Windows 不再提示 `chown`，改提示 `HARNESS_DATA_DIR`）。
- **一次性收编 `LayoutMigration`**（AgentApp 启动最早执行、幂等、不覆盖）：① 旧 `HARNESS_DATA_DIR` 语义（旧用户根：`data/market.db` + `accounts/` 等）拆成 HOME + DATA_DIR；② 旧 XDG 布局（`~/.local/share/free-harness` + `~/.config/free-harness` + `~/.local/state/free-harness/logs`）→ HOME（仅 HOME 不存在/为空）；③ 旧 `<HOME>/data` 数据池 → DATA_DIR。跨盘自动复制临时目录改名。
- **可观测**：`/api/boot/status` 的 `layout` 改为 `{homeDir, appDir, appDirSource, dataDir, dataSource, configDir, logsDir, runtimeDir}`；`boot.json` 记 `dataDir`（兼容读旧 `appDataDir`）；启动 banner 打印 `HOME=… | APP_DIR=… (install|dev) | DATA_DIR=… (override|app-dir)`。
- **脚本/文档同步**：`dist/bin/{free,start,stop}.sh`、`dist/setup.sh`、`scripts/harness_layout.py`（新三段模型 + worktree 解析）、`scripts/smoke-boot.sh`、`scripts/ablation_runner.py`、`post-backfill.sh`、`sync-adjustment-factors.sh`、`validate_distribution_proxy.py`；STORAGE/AGENTS/configuration/README/SECURITY/dist README/naming-conventions 等。
- **审计收尾**：`-Dharness.home` 沙箱不再触发真实 `user.home` 的旧 XDG 自动收编（避免测试把本机 `~/.local/share/free-harness` 搬进 `@TempDir`）；旧用户根拆分 / 旧 HOME 数据池迁移即使 `market.db` 已搬走后仍继续收编残余，部分失败可幂等续跑；移除 app 测试中已删除的 `harness.{config,runtime,log,app}.dir` 沙箱残留。
- **测试**：测试沙箱 sysprop 统一为 `harness.home`（HOME）+ `harness.data.dir`（DATA_DIR）；重写 `DataLayoutTest`，新增 `LayoutMigrationTest`。修两处 Windows 兼容：`ProcessBuilder.environment()` 的 PATH key 大小写（继承 `"Path"` 时 `put("PATH")` 无效）与 `System.getenv().getOrDefault("PATH")` 返回 null；`ProcessCommandRunnerTest` 在 Windows 改用 `cmd.exe /c ping` 代替 Unix `sleep`。

## 0.1.13 — 2026-12-22

- 分析层自动化与 stale 指纹补强：按需预热 + Python 运行时自举；`analytics_source_revision` 触发器把源表修订号纳入 sourceFingerprint，补同日覆盖等 in-place 写入盲区。
- 诊断进度与单飞：新增 `DiagnosisProgressRegistry`、`get_diagnosis_progress` / `cancel_diagnosis` 工具与 `/api/analysis/{code}/progress|cancel`，同码不同 mode 可并行，`get_latest_diagnosis` 合并在途进度与最近失败尝试。
- DAG 完整性修复：`DiagnosisRunGuard` 让超时/取消真正收敛到 LLM 请求，质量门硬失败达到 `DIAGNOSIS_QUALITY_ABORT_FAILURES`（默认 4）即中止；统一 `DegradedSignals` 与 risk-debate 失败降级；chat「完整诊断」续句按上下文 code 直达；chat DAG 使用账户 investStyle；审批摘要显示 depth/waitSeconds；异步完成自动回写发起会话。
- 回归：新增诊断进度/超时/质量门/降级/上下文/回写等测试；app 测试默认关闭分析层真实导出预热，消除 `MaintenanceGuard` 排空 flake。

## Unreleased — DAG 诊股完整性审计修复

- 超时真正止损：新增 `DiagnosisRunGuard`（按 diagId 的整跑墙钟闸门），`evalWithBudget` 超时/中断时置 cancelled；`HttpLlmClient` 的 request timeout 取 `min(120s, 剩余预算)`，重试循环与退避 sleep 在超时后立即退出（修复真实事故：25 分钟超时后旧线程又跑了 5 分钟）。`DiagnosisRunGuard` 由 eval 线程结束时清理，非诊断 LLM 调用不受影响。
- 质量门不再是摆设：`QualityGateService.ABORT_THRESHOLD=4`（可用 `DIAGNOSIS_QUALITY_ABORT_FAILURES` 配 1–7），`quality_gate` 硬失败达到阈值或自身异常时 `ctx.stop()` 并写 `error_quality_gate`，`fatalError` 将其判为致命（不再从 0/7 继续 manager→…→25 分钟超时）。
- 降级判定统一：新增 `DegradedSignals`（`CompletenessGate` 与 `DiagnosisGraph.checkDegraded` 共用）；补 `无分析`、`风险辩论 R1 失败` 判据；`DebateRisk` 失败写 `error_risk_round_N`，full 两轮 risk 全挂也会进 `failedNodes/degraded`。`CompletenessGate` 把空白值当缺失、summary 写明具体缺失键与质量门失败数。
- Chat「完整诊断」续句：分类器因没有 code 落 clarification 时，若上一条 assistant 消息恰有唯一 6 位代码，就复用该 code 走正式 DAG 直达路径（不再只能走 LLM `run_diagnosis` 默认 light）；`run_diagnosis` 与 chat 直达路径改用账户 `investStyle`（缺省回落 graph default），并传 `account`；`approvalSummary` 新增展示 `depth`/`waitSeconds`。
- 后台诊断完成自动回到会话：`run_diagnosis` 返回 running 时挂完成回调（`DiagnosisChatNotifier` → `ChatAgent.appendAsyncDiagnosisMessage`），DAG 成功/失败后把一条助手消息写进发起会话（成功含结果摘要与报告入口，失败含原因）；不经过 LLM。同会话 chat run 正忙时短暂等待空闲（最多约 5s）再写，会话已删除则放弃；同步 `waitSeconds` 已拿到结果的分支不挂回调，避免重复消息。诊断完成事件照旧广播。
- 新增回归：`DiagnosisRunGuardTest`、`QualityGateAbortTest`、`DegradedRiskFailureTest`、`ChatDeepDiagnosisContextTest`、`ChatApprovalViewTest` depth 断言、`DiagnosisPipelineContractTest` exclusive 网关 first-match/light 不入辩论测试。
- app 测试默认通过 JUnit 自动扩展关闭 `analytics.automation.enabled`：容器测试里的 backtest 会启动真实 Python 导出/尝试 pip install duckdb，在失败前占用 `MaintenanceGuard` lease 数分钟，导致相邻 ops 测试出现排空超时 flake；预热测试自身显式开启并恢复。

## Unreleased — 诊断任务进度、取消与单飞一致性

- 新增 `DiagnosisProgressRegistry`（进程内，按 runId/code）：把 `DiagnosisInterceptor` 的节点 start/done/error/skipped 事件聚合为快照（当前节点、已完成节点、各节点耗时、percent、timeoutMs/remainingMs、cancelRequested/error）；`DiagnosisRunService` 统一把进度 listener 接入所有诊断入口（chat run_diagnosis 此前 listener=null 丢失进度）。
- chat 工具新增 `get_diagnosis_progress`（只读）与 `cancel_diagnosis`（按 code + 可选 mode）；HTTP 新增 `POST /api/analysis/{code}/cancel`（`?mode=`）。`get_latest_diagnosis` 在途时返回进度 + 上一次可用结论，最近一次失败/取消（60 分钟内）返回 `lastAttempt` + `previous`。
- 单飞统一为 `DiagnosisInFlight` 的 (market,code,style,mode) key：移除 `RunDiagnosisAbility` 中不分 mode 的 `inFlightFor` 预检与重复的 "trend" 守卫；修复 `inFlightPayload` 把请求 depth 当实际 mode 的问题，返回 `requestedMode` + `inFlight[]` 真实 mode/style；`STARTED` 改按完整 key 记录，同码多 mode 并行不再互相覆盖 elapsed。
- 预算文案动态化：`run_diagnosis`/`get_latest_diagnosis`/`get_diagnosis_progress` 返回 `timeoutMs` 并在 running payload 给出；去除“2–5 分钟”硬编码 SLA（`DIAGNOSIS_TIMEOUT_MINUTES` 默认 25 分钟）；对应工具提示同步改为 `get_diagnosis_progress`。
- 修复 HITL 审批续流重复渲染：TUI 的 `alreadyStreamed` 现在识别 approval 状态前缀（`📝 已按你的批准执行。` / `⏭ 已按你的决定跳过本次工具调用。`），不再把同一回答渲染两遍。
- chat 核心工具面 89 → 91；结构门禁与相关测试计数同步。
- 补 stale 指纹盲区：`analytics_source_revision`（源表 INSERT/UPDATE/DELETE 触发器）+
  sourceFingerprint.extra 追加 `|rev=<n>`（Java 读取 / Python 导出+读取 / 测试同约定）；
  `universe_history` 同日覆盖等“行数/最大日期/MAX(updated_at) 不变”的 in-place 写入也能判定 stale。

## Unreleased — DuckDB 分析层与 Parquet 读取切换

- 新增只读 DuckDB 分析层：`scripts/analytics_export.py` 将 SQLite/outputs/store 文件导出为 Parquet 分区 + JSON manifest（18 个数据集：K线/指数/因子/周月线/财务版本/事件/主数据/富化/行业历史/宇宙/交易日历/因子面板/评分缓存/自定义面板/分钟线/宏观/研报），原子替换、sha256/manifest 校验、源指纹/输出清单新鲜度、默认增量导出（数据集跳过 + 未变化分区/组合复用，`--full` 强制全量）与运维接口（`GET /api/analytics/status`、`POST /api/admin/analytics/export`）。
- Java `DuckDbAnalyticsReader` 共享 reader + 有界连接池、按 range hive `year` 文件裁剪、因子运行批量预取（K线/因子/基本面）、运行指标（reads/fallbacks/pool/manifest 接入 `/api/metrics` 与 `/api/data/stats`）；Python `scripts/analytics_read.py` 同步只读访问与回退。
- Store 读取切换：`KLineStore`、`AdjustmentFactorStore`、`FundamentalsStore`、`IndexKLineStore`、`UniverseHistoryStore`、`CorporateEventStore`、`StockEnrichmentStore`、`IndustryHistoryStore`、`StockInfoIndex`、`FactorPanelStore`、`ScoringSignalProvider`、`CustomFactorPanelStore`、`MinuteStore`、`MacroStore`、`ResearchReportStore` 均优先读 Parquet，auto 模式下源指纹/输出清单 stale、缺失或损坏自动回退 SQLite/JSON/JSONL/gz；写路径与账本保持 SQLite/原文件。
- 研究脚本：因子 IC/中性化/组合/暴露研究及 `validate_distribution_proxy.py` 优先走 Parquet，保留 SQLite 回退；`audit_data_consistency.py` 等真源审计/补数写脚本保留 SQLite。
- 修复全量回归暴露的稳定性问题：`BacktestRunService` 先落库终态再发布内存状态；`AtomicWrite` 对 Windows 瞬时 `AccessDeniedException` 做有限退避重试；测试夹具跨平台化。
- 回归：`DuckDbAnalyticsReaderTest`、`DuckDbFactorReadPathTest`、`AnalyticsOutputReadTest`、`MinuteStoreAnalyticsReadTest`、`AnalyticsExportServiceTest`、`test_analytics_export.py`、`test_research_parquet_read.py` 等；全 Java 模块与 Python `scripts/tests` 全绿（仅 live 测试按 `HARNESS_LIVE=1` 门控跳过）。详见 `docs/analytics-export.md`、`docs/analytics-coverage.md`、`docs/analytics-benchmark.md`。

## Unreleased — B6 回测 PIT/成交假设/缓存可复现性审计

- PIT QFQ：`KLineStore.query/batchQuery` 新增 asOf 锚定重载，QFQ 按 `raw(t)×f(t)/f(asOf)` 重锚（t > asOf 不返回；HFQ/NONE 与 asOf=null 旧语义不变）；存量 QFQ/HFQ 数据对 `adjustAsOf` 显式抛 `AdjustmentMismatchException`（custom 路径不再静默回退 legacy）。`FactorEngine`/`BatchFactorPipeline`/`BatchScoreEngine`/custom 评分全部走 asOf 锚定；滚动面板增量窗口按因子比值对全部旧 code 重锚（停牌/无重叠/gap 无该股不混锚）；`PANEL_VERSION` v9、`SCORE_CACHE_VERSION` v19。
- 参数标定动态化：`ValueStrategy` 旋钮改实例字段、`GateRules` 每次求值读 `CalibrationSettings`、AIGU 权重动态计算；新增 `CalibrationSettings.fingerprint`；score cache 文件名纳入 calibration、universe（含名称/ST）、taxonomy（sectors/news/fundflow/industryHistory）与 publishLag；`FactorPanel` marker 记录并校验 calibration/universe/size/sha，保存校验 revision 且只捕获一次修订号。
- 历史宇宙/分类：`StockInfoIndex.allCnCodes(asOf)`/`universeFingerprint(asOf)` 按 `universe_history` 最近快照成员+名称+ST（无快照回退当前并 WARN 非 PIT）；serial/custom/batch/panel 使用同一 asOf 宇宙；`SectorHeatService` 历史 asOf 无 conceptTagHistory 不回退当前；serial 行业走 `IndustryHistoryStore`；5 个内置策略插件注入行业历史源。
- 回测复现与成交：`SignalProvider.resetRunCaches` 清 FactorCache/FactorEngine 分红缓存/SectorHeat 缓存/score cache，`FactorCache` key 加 dataRevision+calibration；停牌按当日 exact bar 判定（未预加载 code 走 fallback）；`loadScoreCache` 逐行容错跳过坏行/缺字段行；公司行动零股后 Exit 卖出全部持仓（不再丢零股）。
- 新增回归：`AdjustmentFactorAsOfTest`、`ZeroShareExitRegressionTest`、`B6PitBacktestContractTest`、`B6ReviewRegressionTest`、`B6P1CFinalRegressionTest`、`B6CustomStoredAdjustRegressionTest`；reviewer 复审无 P1，剩余 P2 见 `docs/known-debt.md`。

## Unreleased — B6 P2 收口（成交模型与 runStore 恢复）

- `DefaultBroker` 补齐 A 股基础费用：默认最低佣金 5 元（佣金 0.025% 双边）、过户费 0.001% 双向、印花税 0.05% 仅卖、滑点保持比例；保留 3 参构造零费兼容与显式 4/5 参构造；极小持仓卖出净额<0 拒绝成交（不再让现金变负）。
- `BacktestPortfolio.applyEnter` 支持 `Order.Enter.intendedCash`（含费用余量的整手预算，受 `singleMaxPct` 与可用现金约束；`targetLots` 仍优先，非正预算回退 baseLots）。
- `BacktestRunRepository` 新增 `strategy_spec_id` 列（旧库 ALTER 兼容）；`BacktestRunService` 所有状态写入（queued/running/completed/stopped/failed/cancelled/超时拒绝）均落 `strategySpecId`；`get(id)` 懒加载 `result_file` 并校验 sha256 恢复 result/metrics，`list()` 不读大文件；缺失/篡改/坏 JSON/空 hash/非法路径安全降级 null；`cancel` 与 queued→running 落库同锁避免取消单被 running 覆盖。
- 新增回归：`DefaultBrokerFeeTest`/`DefaultBrokerFeeContractTest`、`IntendedCashEnterTest`/`EnterIntendedCashContractTest`、`TinyExitFeeRegressionTest`、`BacktestRunRecoveryTest`/`BacktestRunStoreRecoveryRegressionTest`；reviewer 复审无 P1。A/B 组（剩余 QFQ 调用点/分类/宇宙/缓存指纹）留待下一轮。

## Unreleased — B6 P2 A/B 组收口（PIT/分类/宇宙/覆盖率/缓存）

- 剩余 QFQ 调用点全部传 asOf（ScoringSignalProvider 逆击/周K/持仓刷新、ValueStrategy counterStrike、KLineMarketDataAccess.barsThrough、AiguEngine、BatchScoreEngine），PIT 数据错误（AdjustmentMismatchException/FactorCoverageException）在批量评分 scoreAll/scoreAllCustom 与信号路径不再被 catch 吞掉；AiguEngine 与 KLineCacheManager 缓存按 `(code, asOf)` 分键，避免跨锚复用。
- 停牌：`KLineMarketDataAccess.hasBarOn/openPrice` 要求当日 volume>0，零成交量 bar 视为不可交易；SectorHeat `effectiveFrom` 按 Asia/Shanghai 解析 ISO Instant，历史加载失败可重试；snapshot tagResolver 绑定 asOf；Batch/Serial 行业均按 asOf（serial 批量 snapshotAt）；StockInfoIndex live 仅 today，today-1 走历史快照。
- 覆盖率/预热：ParameterCalibrationService 与 SchedulerModule 回测附 `UniverseCoverage`；Scheduler 改走插件 `createScoringProvider`（batch/industryHistory 生效）；MultiBacktestService 面板预热按策略 `publishLagDays()` 分组；KLineStore.carryFactors 查询失败上抛，PIT `batchQuery(adjustAsOf)` 错误传播。
- Score cache：`loadScoreCache` 要求全部 9 个核心分字段且有限，使用 `StockScore.fromJson` 恢复 scoreCoverage/missingFactors/factorContributions/valuationFactors；FactorPanelStore.load 单次捕获 revision，legacy 2 参 API 标 @Deprecated；taxonomy 指纹统一由 FactorEngine.transientInputFingerprint 提供（sectors/news/fundflow + taxonomy），provider 仅追加 industryHistory 快照。
- 新增 A/B 回归（B6FinalABStrategy/Market/App、B6SchedulerCoverage、BatchScorePitError 等）并保持既有 B6 测试全绿；reviewer 最终确认无 P1。

## Unreleased — B6 P2 清零（成交模型/宇宙 coverage/缓存指纹/PIT 边界）

- 成交模型：`DefaultBroker` 标准参与率上限 10%（`MarketDataAccess.volume` 合约=股，`KLineMarketDataAccess` 经 `Canonical.toShares` 换算），买卖/加仓/减仓按成交量参与率部分成交并保留剩余持仓；主板 ST ±5%，创业板/科创板 ST 仍 ±20%，北交所 ±30%；标准模式历史印花税（卖出 2023-08-28 前 0.1%/后 0.05%，买入 2008-09-19 前 0.1%/后 0）；新股无涨跌幅豁免因缺少可靠上市日数据源保守关闭，老股截断历史不误判；`realizedPnlByCode` 跨周期累计，另设持仓周期盈亏供 `winningTrades`/REDUCE 清仓计数；REDUCE 负净额拒绝、部分成交不提前消费 `reducedHalf`。
- 宇宙/coverage：`CalibrationReport.Cell`、`MultiBacktestService.StrategyResult` 输出 `universeCoverage`；MultiBacktest progress 拆分 `scoringDates`（distinct union）与 `panelTasks`（跨 lag 预热总任务，panel 关闭为 0）。
- 缓存/PIT：news/fundflow/sector 目录指纹改为内容 SHA-256（按 path+size+mtime+unix:ctime 缓存摘要，同 size/mtime 覆盖可通过 ctime 重算）；taxonomy 由 provider 自身区分类 + FactorEngine 数据指纹统一；`loadScoreCache` 任一坏行/缺字段整文件重算覆盖，完整行经 `StockScore.fromJson` 保留诊断字段；删除不校验 universe 的 `FactorPanelStore` 2 参 API；PIT `BatchResult` 遇存量非 NONE/缺锚/缺前置因子抛 `AdjustmentMismatchException`/`FactorCoverageException`，先过滤未来行；`AiguSignalStudy` 查询锚定查询末端保留 forward 尾部；`IndustryHistoryStore.importJsonl` 用 Asia/Shanghai。
- 新增/更新 P2 回归（B6DebtP2/B6P2TradeModel/B6P1VolumeListing/B6P2Market/B6P2PitCache/TransientContentDigest/B6P2Coverage 及最终 P1 回归），reviewer 确认 P1 全清；`docs/known-debt.md` B6 剩余 P2 清零。

## Unreleased — 债务收口（D1/D2/D13/附件 TOCTOU）

- D1：9 个模块 `src/test/resources/junit-platform.properties` 明确 `junit.jupiter.execution.parallel.enabled=false` / `same_thread`；删除全仓 52 处 `@ResourceLock` 注解与相关 import，测试并行保持关闭且有显式配置。
- D2：新增 `scripts/test-clean-env.sh`（临时 HOME/XDG/TMPDIR、`env -i` 清 HARNESS_*/FREEWAY_*/JENO_*、保留 PATH/JAVA_HOME/LANG/CI 与全部 GITHUB_*、EXIT trap 清理、正确透传退出码）；CI backend 改用该脚本；新增 Python 脚本测试。
- D13：新增全局 `ApiAuthFilter` 覆盖全部 `/api/**`（编码/穿越/反斜杠/query 规范化）；loopback 信任本机 OS 用户边界，非 loopback 必须携带 `HARNESS_ADMIN_TOKEN` Bearer（env/-D/config.json）；非 loopback 无 token 启动 fail-fast 并关闭容器；`api-auth` 在 api-not-found/csrf 之前生效。
- TOCTOU：`ChatAttachments.load` 记录 `fileKey/size`，`extractText/imageDataUrl` 用 NOFOLLOW 单次原子打开 channel + 打开前后 fileKey 校验 + 20MB 流式上限，拒绝 symlink/路径替换/超限；Javadoc 明确缩小窗口而非抵抗同用户原地改写。
- 新增回归：`B6D1D2RegressionTest`、`B6D13ApiAuthRegressionTest`、`B6ToctouAttachmentsRegressionTest`、`test_clean_env_independent.py` 等；reviewer 确认 P1 全清。

## Unreleased — jeno 0.3.22 构建链

- CI（`ci.yml`/`live-release.yml`）、`build.sh` 最低版本、README/AGENTS 升至 jeno 0.3.22（最新发布版；本地已用 0.3.22 全量回归通过）。CI 仍显式钉版本并随 PR 更新，不自动追踪 latest。

## Unreleased — jeno 0.3.19 构建链

- 构建链升级到 jeno 0.3.19（lockfile v4）；8 个测试模块显式声明
  `org.junit.platform:junit-platform-launcher:6.1.3`（0.3.17  fork 不再隐式注入）。
- `build.sh` 最低版本、CI 安装版本、AGENTS/README 同步到 0.3.19；全 9 模块
  `jeno build`/`jeno test` 通过（app 1170/1170，modules 9 failed 0）。

## Unreleased — E5b 自定义画像接入回测评分

- 新增 `CustomBacktestScoreService`：按 asOf 切片读取 `CustomFactorPanelStore`（严格 PIT，
  未来/空日期拒绝；params/universe 与面板写入同 key），partial（custom 缺值或 coverage<1）
  不参与排名，按 score 降序并支持 limit；内置 Factor 仍可评分。
- `cacheKey` 全维度隔离 profile 权重、custom ref 指纹（完整性校验非空）、params、universe、
  codes/limit、asOf、dataRevision；稳定 canonical + SHA-256。
- `ScoringSignalProvider` 增加 custom 画像构造：评分走自定义面板并写入独立 `score-cache/custom`
  缓存（文件名带版本），关闭持仓每日内置重算；`warmPanels` 在 custom 模式跳过。
- 新增 `CustomBacktestScoreServiceContractTest`（PIT/partial/排序 limit/参数/universe/
  cacheKey 完整性/去重）；strategy 196 绿。

## Unreleased — 仓库 public + CI 恢复

- 仓库 `dzb/free-harness` 由 private 转为 public，GitHub Actions 恢复可用。
- 手工触发 `main` CI 全绿（structure / research / backend / frontend 4/4，run 49715597759）。

## Unreleased — A10 交易账本与组合执行审计

- A10 交易/账本一致性修复：execute/state/delete/update 共用账户级跨实例+跨进程文件锁（AccountDbManager `withAccountLock`），execute 读改写与账本保全；SELL 强制目标 0（不再反向买入）；科创板 200 股下限在现金约束后复验；卖出净额<0 拒绝；股数溢出拒绝；初始资金 >0/≤1e12/最多 2 位小数校验；账号 id 规范化/删除不存在 404/文件删除失败上抛；state 锁内快照；未知账号读路径不再建库；migrate 事务化；ensureColumn 建表顺序修正。
- 账户/组合 HTTP：`/api/accounts*` 与 `/api/portfolio*`（含 sentiment/pulse/watchlist overview）接入 `AdminAuth.requireStrict`；账户创建移除无关 LLM 门槛；非法 JSON/initialCash/未知 investStyle/非法股票代码 400；execute 对 null/failed 决策拒绝成交；响应区分 HOLD 与 SELL 被拒。
- 新增 A10 服务/并发/HTTP 契约测试（跨实例并发只成交一次、现金/持仓守恒、科创板边界、编码空格路径、非法输入）。

## 0.1.12 — 2026-12-16

- Research Factor Lab E1–E9 收口：因子 DSL/全市场 PIT 面板/自定义画像筛选与回测、DSL 生命周期 usage/GC、多策略 strategySpecIds、StrategySpec 版本化 publish/retire/GC；剩余债务 D3–D12 收口。
- 全面审计修复：部署脚本 XDG/legacy 路径对齐、前端 truncate 失败回滚一致、MCP 审批默认 ask、Nightly/MCP 测试卫生、弱断言与临时文件清理；未使用 imports/死私有成员/旧默认日期清理。
- 构建与 CI：升级 jeno 0.3.19；仓库转 public；CI 与 Live Release 均仅在 push `v*` tag 时触发。

## Unreleased — CI 触发收敛

- `.github/workflows/ci.yml` 与 `.github/workflows/nightly-live.yml` 均仅 `push` `v*` tag 触发；移除 main push / pull_request / schedule / workflow_dispatch 自动触发，避免频繁跑 Actions。

## Unreleased — 全面审计修复（clean/consistency/solid）

- 部署脚本 `dist/bin/start.sh`/`stop.sh` 与 DataLayout/XDG 路径对齐（runtime/logs/last-launch），移除废弃 store 目录；`setup.sh` 新装配置落 XDG 配置目录；`smoke-boot.sh` 固定 runtime/log 沙箱。
- `MCP_APPROVAL` 文档/注释统一为缺省 `ask`；`docs/configuration.md` 修正裸 env 示例仅 API key 生效；`dist/config.example.json` deep 模型改回 `deepseek-v4-pro`。
- D11 前端：truncate/regenerate `persisted=false` 时保留原消息并中止发送（与服务端内存回滚一致），更新 ChatPanel 单测。
- D10 补全：ChatAgent HITL 挂起显式标记 `end:suspended`（此前仅 resume 路径标记）。
- Docs 收口：factor-dsl/factor-screen/strategy-spec/known-debt/README 等更新至 E9；修 `.gitignore` 行内注释失效；多处脚本端口路径改读 `harness_layout.port_file_candidates()`；AcpServer 版本改读 BuildInfo；README 策略/模块清单校正；修正 factor 运行状态测试竞态。
- 前端资源重建（sourceHash 更新），ChatPanel 单测 127 全绿。
- 复核补修：Live Release workflow 升级 jeno 0.3.19；MCP 配置解析/规范化 15 个纯内存测试移出 live 门禁（infra CI 覆盖 146 通过/4 skip）；清理弱断言测试（BacktestMetrics/LiveBacktestMetrics、DiagnosticContext、ToolLoopGuard）与 HiThink 无 key 假绿（改 assume skip）；修复 DiagnosisMemory 测试 sysprop 泄漏；`audit_data_consistency.py` 默认输出走 outputs_dir；pm_eval 旧路径注释修正。

## Unreleased — E9 剩余债务收口（D3/D6/D7/D9/D10/D12）

- D3：`AgentAppSmokeTest` 截断/regenerate 契约与完整 composition 共用同一次启动，不再同 JVM 二次 boot。
- D6：`writeMeta` 返回结果并暴露 `metaPersisted(sessionId)` / `metaWriteFailedSessions()`；失败可观测。
- D7：`ChatSessionRuns.ifIdle` 与 `tryAcquire` 同临界区，`recoverIncompleteRuns` 不再 check-then-act。
- D9：run 收尾与读路径在会话空闲时对账 sidecar，孤儿文件不长期积累。
- D10：HITL 挂起写 `end:suspended`（不再混为 closed），恢复扫描跳过。
- D12：recover 标记写失败改为归档 `.marker-failed`，不删除 journal 审计。
- 测试：meta 写失败独立状态、ifIdle 互斥、end:suspended 不可恢复；`docs/known-debt.md` 仅余 D1/D2/D13 与 TOCTOU 边界。

## Unreleased — 债务收口（D4/D5/D8/D11）

- D4：`AgentAppSmokeTest` 对全部非受管 `freeway.*`/`harness.*` sysprop 做键值集合比对。
- D5：仓库 public、CI 恢复全绿；README 补 clean-env 测试命令。
- D8：`ChatRunJournal.append` 改为显式 `isEnd` 标记，不再用 `"end"` 子串嗅探。
- D11：`truncateFromWithResult` 落盘失败时回滚内存消息，内存/磁盘保持一致。
- `docs/known-debt.md` 移除已关闭条目并更新剩余债务。

## Unreleased — E8 StrategySpec 版本化与生命周期

- `StrategySpec` 末尾新增 `version`/`status`；保留 11 参构造默认 v1/DRAFT；旧文件 fromMap 缺字段
  默认 v1/PUBLISHED；toJson 含两字段；`withVersion/withStatus`；fromMap 严格字段类型校验。
- `StrategyRegistry` 存储改 `strategies/{id}/v{version}.json`（0600 原子写），兼容旧
  `strategies/{id}.json`（视为 v1/PUBLISHED，新写走新目录）；create v1 DRAFT 不登记 active；
  update 最新 DRAFT 原地改/否则新版本 DRAFT；createVersion；get(id)/get(id,version)/versions/list；
  publish 仅 DRAFT→PUBLISHED 并自动 DEPRECATED 其它 published、同步 active usage（失败回滚）；
  retire PUBLISHED/DEPRECATED→RETIRED 清 active；delete 仅最新 DRAFT（及 delete(id,version) 限
  DRAFT）；resolveBacktestParams 支持 id（最新 PUBLISHED）/id@N（必须 PUBLISHED）；
  gcPreview/gc（strategy.gc.draftDays=30/retiredDays=365、tombstones.jsonl、audit/strategies.jsonl、
  warnings/errors）；auditFile 0600 JSONL（created/updated/version_created/published/retired/
  deleted/purged，无源码）。
- `StrategyHandlers`：POST /api/strategies v1 DRAFT、GET list 全版本、GET {id}[?version]、PUT、
  DELETE 仅最新 DRAFT、POST /{id}/versions、POST /{id}/publish[?version]、POST /{id}/retire[?version]、
  GET /gc/preview、POST /gc（显式 boolean dryRun）；gc 静态路由先于 /{id}。
- 回测：BacktestRunService Job 保留请求 strategySpecId ref；Multi 以请求 specRef 作为 plan
  label/usage ref/result strategySpecId；单策略与多策略均要求 PUBLISHED。
- 文档：docs/strategy-spec.md E8 段、dsl-lifecycle、STORAGE、ops-api、AGENTS、CHANGELOG、
  roadmap E8 ✅；工具面保持 89。

## Unreleased — E7 多策略回测 strategySpecIds

- `BacktestRunService`：`applyStrategySpec` 改包可见，新增包可见 `resolveSpecParams/
  resolveStrategySpec(specId, overrides)` 与 `resolveProfile/executePinned` 供多策略复用。
- `MultiBacktestService`：支持 `strategySpecIds`（逗号 1–8，原始条数/空校验；与显式 strategies、
  单数 strategySpecId 互斥 → 400）；submit 时逐 spec `resolveSpecParams` + `resolveProfile` 固定
  每 plan 的 specId/baseStrategy/params/pinned 快照（未知/受控覆盖 400 不建 job/不登记 usage）；
  Job 增 `strategySpecIds`/`plans`，顶层 profile 字段仅全 plan 共享同一 pin 时填；Phase1 按
  baseStrategy interval 预热，Phase2 逐 plan `executePinned(plan.params, plan.pinned)`（不登记
  sync），结果落盘成功后登记 `backtest:<jobId>:<specId>`；StrategyResult 增 strategySpecId/
  baseStrategy/profilePin；普通 strategies 模式行为不变且保留单数 strategySpecId 400。
- `MultiBacktestHandlers.Submit` 转发 `strategySpecIds`/`strategy`/重复 query 取最后一个，
  body 补齐；错误映射 400/409/500。
- 文档：docs/strategy-spec.md E7 段、docs/ops-api.md multi 行、AGENTS、CHANGELOG、roadmap E7 ✅；
  工具面保持 89 不变。

## Unreleased — E6 StrategySpec 策略规格

- 新增 strategy `spec.StrategySpec`（不可变深拷贝 record、toJson 新副本、fromMap/validateShape）
  与 `StrategyRegistry`（`strategies/{id}.json` 0600 原子写；校验 baseStrategy 插件 id/画像存在/
  CustomProfilePin refs+params/指纹/profileId 与 params/fingerprint 互斥/strategyParams 白名单
  标量；create/update/delete + usage active 登记（fail-closed 回滚）；resolveBacktestParams 合并
  strategyParams+overrides，禁止覆盖 strategy/profileId/profileFingerprint/params）。
- 新增 `StrategyHandlers` 与路由：POST/GET `/api/strategies`、GET/PUT/DELETE
  `/api/strategies/{id}`（AdminAuth.requireStrict、malformed body 400、重复 409、不存在 404）。
- 回测接入：BacktestModule 绑定 StrategyRegistry；BacktestRunService 14 参 @Inject 构造（保留
  9/13 参兼容），execute/submit 入口解析 `strategySpecId`（未知/冲突 400 不建 job/usage），
  submit 固定解析结果给 job（不二次解析）；BacktestHandlers/BacktestAbility 透传
  `strategySpecId`；工具面保持 89；Multi 暂不支持（显式 400）。
- 文档：新增 docs/strategy-spec.md；dsl-lifecycle/strategy-plugin/ops-api/STORAGE/AGENTS/
  CHANGELOG/roadmap E6 ✅。

## Unreleased — E5c-4 多策略回测画像贯通

- `BacktestRunService.executePinned(Map, PinnedProfile[, usageRef])` 改包可见：单策略同步
  `execute` 仍只登记一次 `backtest:sync-<uuid>`；job submit 仍只登记 `backtest:<jobId>`；
  Multi 传已 pin 快照并按 `backtest:<jobId>:<strategy>` 每策略登记一条 historical。
- `MultiBacktestService`：submit 先同步 `resolveProfile`（非法 IAE→400，不建 job/不登记 usage）；
  Job 固定保存 `PinnedProfile` 快照（画像 PUT 不影响运行中 job）；逐策略用同一 pin 执行，结果
  JSON 含 profilePin；Job/toJson 增加 `profileId/profileFingerprint/profilePin`（无画像 null）。
- `MultiBacktestHandlers.Submit` 转发 profileId/profileFingerprint/params（query 或 JSON body），
  错误映射 400/409/500；Status 返回新字段。
- 工具/文档描述收口：`submit_backtest`/`BacktestAbility.whenToUse` 画像参数说明，factor-lab/
  factor-run 说明 PIT 面板供筛选与单/多策略回测；docs/ops-api.md 多策略行、docs/factor-screen.md
  E5c-4 段、AGENTS/roadmap E5c/E5c-4 ✅、CHANGELOG；不新增 chat 工具（工具面 89）。

## Unreleased — E5c-3 DSL 生命周期管理面

- `FactorDslRegistry` 落地 usage 引用索引（`factors/usage/{id}.json`；recordUsage/usage/
  usageReport/hasActiveUsage；active=true 替换集合、active=false 仅 upsert historical；
  无效 ref 抛 IAE）、审计 `audit/factors.jsonl`（0600 JSONL，仅 sourceHash 不写 source，
  全状态事件覆盖）、`gcPreview`/`gc`/`purge`（保留期属性 factor.gc.*Days；active 引用阻止
  retire/delete/purge；purge 写 tombstones.jsonl、删 artifact 文件、保留 PURGED tombstone；
  dry-run 与实际清单一致；失败按版本隔离）。
- `CustomScoringProfileStore(root, registry)` create/update/delete 同步 scoring-profile
  active 引用（fail-open WARN；1 参构造 registry=null）；`BacktestRunService`
  submit/同步 execute 登记 historical backtest-run 引用；`DefaultFactorRunService` 全市场
  写面板后登记 historical factor-panel 引用。
- 新增 `FactorLifecycleHandlers` + 路由：GET/POST `/api/factors`、GET `/api/factors/{id}`、
  GET `/{id}/usage`、POST `/{id}/{publish,deprecate,restore,disable,retire}`、DELETE
  `/{id}/draft`、GET `/purge/preview`、POST `/purge`、POST `/gc`（AdminAuth.requireStrict；
  dryRun 必须显式 boolean；错误映射 NOT_FOUND 404/IN_USE 409/INVALID_ARGUMENT 400/
  CONFLICT 409/STORE_ERROR 500）；工具面保持 89 不变。
- 文档：docs/dsl-lifecycle.md 状态更新为 E5c-3 已实现 + 第十三节当前实现；factor-screen/
  STORAGE/AGENTS/roadmap E5c-3 ✅。
- E5c-3 复审修复：PURGED 清空 source/description、toMap/registry/get 不含 source、resolve 返回
  null、列表摘要不含 source；purge 改为先删 artifact（失败不改状态/不写 tombstone）→ 写无源码
  PURGED registry（失败恢复 artifact）→ tombstone/audit（失败记 warnings/errors，不静默）；
  retire/delete active 检查移入 transition 锁内原子（消除 TOCTOU）；recordUsage fail-closed
  快照恢复+抛 IllegalStateException，新增 validateUsageRefs；profile store 2 参构造写前校验
  refs、usage 失败回滚画像文件；HTTP body 区分空/malformed(400)、version 严格正整数、usage
  版本 404、列表未知 status/非法 limit 400、create name/description/tags 校验；审计增加
  actor/sourceLength 且首次创建原子 0600；回测同步/任务 usage 登记去重并在 submit upsert 后；
  STORAGE 树缩进修正、dsl-lifecycle 标注未实现备份/archive/versions/validate 与 usage 语义。

## Unreleased — E5c-2 自定义面板治理

- `CustomFactorPanelStore` 新增 `stats()`（root/files/keys/bytes/firstDate/lastDate，仅合法日期
  `.json`）与 `cleanup(long maxBytes)`（运行/采集态返回 skipped 不删；清理 1 小时前陈旧 tmp；
  maxBytes>0 按最旧日期整日裁剪至 keptBytes<=maxBytes；删除空 key 目录；返回 maxBytes/
  freedBytes/removedFiles/removedDirs/prunedDates/keptBytes/staleTempsRemoved；best-effort）。
- `FactorPanelBuildService` 注入 `CustomFactorPanelStore`（保留 1 参兼容构造），status 增加
  `customPanels` 统计；`BacktestModule` 注册 `POST /api/admin/factor-panel/cleanup`
  （缺省 factor.customPanel.maxBytes=512MB，非法 maxBytes→400，skipped→409，AdminAuth.require）；
  启动 hook 在 `cleanupPanels` 后调用自定义面板 cleanup 并记录 freed/kept，失败 WARN。
- 新增 `CustomFactorPanelStoreCleanupTest` / `FactorPanelCleanupApiContractTest`；文档同步
  AGENTS API 索引、docs/factor-screen.md E5c-2 段、STORAGE、roadmap E5c-2 ✅。
- E5c-2 复审：`CustomFactorPanelStore` 加进程级 ReentrantReadWriteLock（write/read/has/delete/
  stats 读锁，`acquireSharedLease()` 供 factor_run 全市场 run 与 BatchScoreEngine 面板预取持共享
  租约）；cleanup 改为 `writeLock.tryLock()`（拿不到 skipped 不阻塞）→ `DbActivityGuard.begin()`
  真实互斥 → finally 释放；统计/清理遍历用 NOFOLLOW_LINKS 跳过 symlink，并清理全部空 key 目录
  （含原本为空）；`configuredMaxBytes()` 对负数/非数字回落 512MB；启动 hook 内置与自定义清理
  独立 try/catch。
- E5c-2 再复审：`ACCESS` 改为单次操作锁（read/has/stats 读锁，write/delete 写锁独占）；
  `acquireSharedLease()` 改为独立 `ACTIVE_LEASES` 计数（幂等 close，不占 ACCESS 读锁，消除
  read→write 升级死锁）；cleanup 先查活跃租约再 tryLock 写锁，改用 `DbActivityGuard.beginCleanup()/
  endCleanup()/isCleaning()` 独立清理租约（不伪装 running、不抢 backtestPending）；空目录只删
  64 位小写 hex key 目录；root symlink 跳过；cleanup 端点在维护窗口 409，启动 hook 维护窗口跳过
  custom 清理。
- E5c-2 最终复审：stats/cleanup 统一经 `isKeyDirName` 只扫描 64 位小写 hex key 目录（非 hex
  无关目录不统计/不删）；read/write/has/delete 增加 root NOFOLLOW 边界（symlink/非目录：read 空、
  has/delete false、write IAE）；Cleanup 端点维护窗口检查移到 cleanup 调用前并文档说明 TOCTOU
  与 beginCleanup 互斥边界；文档 beginCleanup 语义修正。

## Unreleased — E5c-1 筛选/批量评分接入 PIT 面板 + params

- `CustomScreenService` 新增 5 参 `screen(profileId, date, minScore, limit, params)`，4 参
  default 委托空 params；`DefaultCustomScreenService` 注入 `CustomFactorPanelStore`（去掉
  FactorRunService），先 `CustomRefParams.normalize` 校验 params 再调 `BatchScoreEngine`。
- `BatchScoreEngine.scoreAllCustom` 新签名接 `CustomFactorPanelStore` + params：按 per-ref
  params 定位面板 key，只读 asOf 当日 PIT 截面（不再读 latest 指针/其它日期），缺失仍计
  partial；profile/scorer null、custom profile 缺 panels、无 custom + 非空 params 均 IAE。
- `/api/screen/factor` 支持 `params` 查询串（JSON 对象；非法 400 `{ok:false,error}`）；
  `screen_factor` 工具新增 optional `params`（object schema，透传 5 参，非法 INVALID_ARGUMENT），
  工具面仍 89。
- 新增共享 `FactorParams.parse`（回测/筛选/工具统一 params 解析口径）。
- `BacktestModule` 绑定 `DefaultCustomScreenService` 改为注入 `CustomFactorPanelStore`。
- 文档：docs/factor-screen.md E3 评分段改 PIT 面板说明 + E5c-1 段；FactorLabAbility.whenToUse
  与 screen_factor 描述更新；roadmap E5c-1 ✅。
- 复审：`screen_factor` params 改走共享 `FactorParams.parse`，date 解析失败等非法输入统一
  `INVALID_ARGUMENT`；`BatchScoreEngine.scoreAllCustom` 入口拒绝 null/未来 asOf；
  `DefaultCustomScreenService` 对含 custom refs 且 panels=null 给出「自定义因子面板服务未配置」。

## Unreleased — E5b-2 画像指纹/pin 与回测入口

- `CustomScoringProfileStore.fingerprint`：id+weights 稳定 SHA-256（64 hex）；profile GET
  响应返回同级 `fingerprint`。
- 新增 `CustomProfilePin`：校验 custom ref 精确解析且 VALIDATED/PUBLISHED，输出不可变
  pin JSON（refs 排序含 version/sourceHash/status）。
- `ScoringSignalProvider.withCustomScoring(profile, scorer, panels[, params])` 返回 custom
  provider 并保留开关，custom 模式 `warmPanels=0`；评分缓存目录改为按当前
  `DataLayout.outputsDir()` 每次解析。
- `BacktestResult.withProfilePin` 顶层序列化 `profilePin`（空/null 不输出）。
- `BacktestRunService` 接 `profileId/profileFingerprint`：run/jobs/submit_backtest 同步校验
  → 400/ToolReply.error，早于复权因子覆盖校验；自定义评分替换 provider；submit 固定画像
  快照供 job 使用。
- `BacktestModule` 绑定 `CustomFactorPanelStore`（factors/values/panels + registry +
  runtimeDir revision）与 `CustomFactorScorer`。
- 新增测试：Fingerprint/Pin/ScoringSignalProviderCustomPath/BacktestResultProfilePin/
  CustomBacktestProfileEntry；工具面仍 89。
- 复审修复：`BacktestResult` 补回旧 11 参兼容构造；`profilePin` 深拷贝/不可变且 toJson
  返回副本；`CustomFactorPanelStore.paramsHash` 公开复用；`CustomProfilePin.of(profile,
  registry, params)` 校验 profile/params 并记录 `params` 与 refs 的 dslVersion/fieldRegistry/
  paramsHash；回测 run/jobs/submit_backtest 支持可选 `params`（Map/JsonObject/JSON 字符串）
  透传到面板查询/pin/provider/cacheKey；submit 同步校验 scorer/panels 已配置；custom 缓存
  文件名改为 `{version}_{sha256}.jsonl` 且 cleanup 清理旧版本 custom 缓存，移除静态
  `SCORE_CACHE_DIR` 字段；Create/Update 画像响应返回 `fingerprint`。
- 二次复审：抽出 `FactorDslParams.convert/validate` 作为 factor_run 与回测共用的 DSL 参数
  校验单一真源；`CustomProfilePin.of(profile, registry, params)` 支持 per-ref（custom:* 键，
  值为覆盖对象）与扁平（同一 map 作用于全部 custom ref）两种形态并逐 ref 做 DSL 校验，
  规范化 `paramsByRef()`、每 ref 独立 `paramsHash`、拒绝非有限 Number/非标量/混用形态；
  `CustomBacktestScoreService.paramsByRef` 统一形态解析，scoreAsOf/provider 按 ref 用
  effective params 查面板与缓存；无 profileId 但给非空 params 走 400；docs 更新混合画像
  per-ref 示例与 pin params 形状。
- 三次复审：新增共享 `CustomRefParams.normalize/normalizeShape` 作为 params 规范化单一真源
  （形态判定、无 custom refs+非空 params 拒绝、未知/非精确 ref 拒绝、标量有限值校验、
  registry 存在时逐 ref DSL 校验）；`CustomProfilePin`、`CustomBacktestScoreService.scoreAsOf/
  cacheKey`、`ScoringSignalProvider` 全部改走它（移除绕过校验的 2 参 `paramsByRef`；provider
  要求 panels 非空且含 custom refs 时 registry 非空）；cacheKey 用 normalizeShape 使扁平
  `{w:10}` 与 per-ref `{custom:fa@1:{w:10}}` 得到相同 key；`FactorDslParams.convert` bool
  分支先拒绝非有限 Number；`CustomFactorPanelStore.registry()` 访问器；工具 params 描述
  改为纯对象语义（运行时仍兼容字符串）。

## Unreleased — D2d-3 文件与密钥边界

- 附件目录/文件经 realpath + NOFOLLOW 校验，拒绝 symlink 读/写逃逸；`extractText`/`imageDataUrl`
  同样拒绝 symlink。
- MCP add server 响应只回白名单（name/type/url/enabled），不再回传 headers/env；`mcp.json`
  落盘后收紧 0600。
- 新增 kernel `SecretRedactor`（Bearer/token/api_key/password/sk-、日志 URL 去 query/userinfo）；
  `ToolAudit` reason 写入与查询两侧脱敏，旧行也不吐 secret。
- `WebFetchService` / `DocumentKnowledgeIndex` 日志不再打印完整带 query 的 URL。
- 新增 `FileSecretBoundaryPhaseD2d3Test`/`SecretRedactorTest`/`AtomicWriteTest`；
  文档 `docs/file-secret-boundary.md`。

## Unreleased — D2d-2 账户/会话边界 characterization

- 新增 `AccountBoundaryPhaseD2d2Test`：会话按 userId+account 隔离、跨账户 HTTP 404、
  AccountStore watchlist/holdings/trades/cash 隔离、portfolio_risk account 绑定；
  未发现产品串账户，不修改产品代码。
- 明确 user 级共享：profile、documents/attachments、公共行情/诊断历史。
- 文档 `docs/account-boundary.md`；后续 D2d-3 处理文件与密钥边界。

## Unreleased — E5a 全市场自定义因子面板

- `DefaultFactorRunService`：`MAX_CODES=6000`，日期不再硬拒绝，按 50 个交易日一批求值并更新
  持久化 progress；仅全市场 run 写自定义面板（显式 codes 子集只写 values），key 在求值前锁定
  `version/sourceHash/dslVersion/fieldRegistry/params/universe/dataRevision`；取消/失败清理已写
  panel；面板写失败 run FAILED 但 values 文件保留。
- `CustomFactorPanelStore`：按 key 全维度 hash 隔离、按日 JSON 0600 原子写/读/删；日期严格解析。
- `FactorDslEvaluator` 截面 rank/normalize/group_rank 改为单次排序 O(n log n)；
  `CustomFactorScreenRanker` 过滤 coverage<minCoverage 的 partial 行并按 score 降序；
  `DefaultCustomScreenService` 自定义画像要求 coverage=1.0。
- `MarketFactorDataProvider` bars/factorMaps/fins 有界 LRU（6000 条目 + 字节上限 1024/256/64MB，可配 `factor.run.*CacheBytes`）；按 DSL maxWindow+5 裁剪回看窗口。
- 测试：501×300 全量、rank 6000 性能、panel key/读写、ranker partial、LRU；strategy 185 / app 1170。

## Unreleased — E4 因子运行状态持久化

- 新增 `FileFactorRunStore`：`factors/values/status/{runId}.json`（0600 原子写，全字段）。
- `DefaultFactorRunService` 在 QUEUED/RUNNING/COMPLETED/FAILED/CANCELLED 持久化状态；
  `status(runId)` 跨重启恢复；重启时仍 QUEUED/RUNNING 标记 FAILED（interrupted）并清 values/latest，
  不恢复执行；`valuesOf/values` 对持久 FAILED/CANCELLED 返回空；状态写失败不伪装成功。
- cancel 先写 CANCELLED status，失败返回 false 不改 run/values；FileFactorRunStore 有 per-run 锁 +
  唯一 tmp + runId/串文件校验。
- 新增状态/重启/取消/失败/latest 回归及 FileFactorRunStore 契约测试；strategy 185 / app 1170。

## Unreleased — E3 自定义画像与因子筛选

- `CustomScoringProfileStore`（factors/profiles/{id}.json 0600）：create/get/list；id/name/weights
  校验；重复 id 冲突。
- HTTP：POST/GET `/api/factors/profiles`、GET `/api/factors/profiles/{id}`、
  GET `/api/screen/factor`（profileId/date/minScore/limit，404/400/200 matched=0 语义）。
- `BatchScoreEngine.scoreAllCustom` + `CustomStockScore`：内置 Factor + custom refs 聚合，
  复用 K 线/基本面/流动性/ST 过滤（不改 scoreAll）。
- `CustomScreenService`/`DefaultCustomScreenService`；`screen_factor` 接实现并新增 minScore；
  工具面保持 89；profile CRUD + 并发 CREATE_NEW/temp+ATOMIC_MOVE；筛选返回
  scanned/scored/skipped/errors/dbRejected，未来日期/minScore/limit 严格拒绝。
- 复审修复：profiles PUT/DELETE；create 用 CREATE_NEW 原子占位（并发冲突）；非数字权重 400；
  `CustomScoreBatch`（scanned/scored/skipped/errors/dbRejected）经 API/工具暴露；screen 拒绝未来
  date、minScore 有限 0–100、limit 1–100；profiles/screen 端点统一 AdminAuth。

## Unreleased — E2 因子运行与自定义评分

- `DefaultCustomFactorScorer`：内置 Factor 名 + custom:<id>@vN 权重，50 基线/|w| 归一，
  缺失中性 50 计入 coverage/missing；非有限/0 权重、未知键、非 0–100 自定义值抛 IllegalArgumentException。
- `DefaultFactorRunService`：VALIDATED/PUBLISHED 因子单线程队列运行（QUEUED→RUNNING→COMPLETED/
  FAILED/CANCELLED）；submit 前校验日期/参数/窗口/universe/codes（≤500，超 250 交易日拒绝）；
  cancel 同步 CAS；values 只读最近 COMPLETED run，`valuesOf(runId,date)` 按运行隔离；
  值文件 `values/{runId}/{date}.json` 0600，先写全部再发布内存/latest，失败 FAILED 不部分发布。
- `FactorRunAbility` 接真实 service（factor_run/status/cancel；screen_factor 由 E3 接实现），
  BacktestModule 绑定并注册 `factor-run`；chat 工具面 85→89（能力池 32/chat 30）。

## Unreleased — E1 因子 DSL（注册表 + create/validate）

- 修复复审 P1：parser 括号/参数深度上限；checker 固定 arity 早退；bool 参数保留 Bool 语义；
  运行期窗口 1..250；ts_* 仅接受字段、ts_corr 长度校验；registry restore 支持 disabled/deprecated
  且需 validationId、publish 允许 deprecated 重发；registry.json 损坏从 artifact 重建或 fail-closed；
  provider QFQ 改为 raw + 截至 rangeEnd 的因子（PIT）、vwap 按 Canonical.toShares、bars 按 code
  有界缓存；字段明确 v1 子集并返回 UNSUPPORTED_FIELD；factor_list 仅摘要、factor_get 支持 @version；
  create 错误带 line/column、非法 status 拒绝；窗口参数实际值 1..250 由 validation 返回
  PARAM_OUT_OF_RANGE；QFQ 改为按 asOf 逐日 floor 因子；文档示例/支持子集同步；maxRows 语义与
  LOW_COVERAGE 说明补齐。

- `free-harness-strategy` 新增 `factor.dsl`：`FactorDslParser`（文档文法，含 not/链式比较拒绝/
  256 节点/32 深度/64KiB）、`FactorDslChecker`（字段/函数/参数/类型/窗口）、`FactorDslEvaluator`
  （时间序列/截面/三值逻辑/rank·zscore 归一化）、`FactorDslRegistry`（factors/custom/{id}/vN.json +
  registry.json，0600、版本 CAS、draft→validated→published→deprecated→disabled/retired/deleted 状态机；
  usage/GC 预留）、`FactorDslValidationService` + `MarketFactorDataProvider`（K 线 QFQ + ROE 等基础
  基本面；未实现字段由 `UNSUPPORTED_FIELD` 拒绝）。
- 新增 `FactorLabAbility`（经 BacktestModule 贡献）：factor_create（WRITE、alwaysAsk、不读行情）、
  factor_validate（READ、HEAVY）、factor_get（maxOutputChars=80000）、factor_list；chat 工具面 81→85。
- `DataLayout.factorsDir()`；文档/计数同步（AGENTS/CHANGELOG/STORAGE）。

## Unreleased — D2d-1 EgressPolicy 出口 allowlist

- 新增 `infra.web.EgressPolicy`（Purpose WEB_FETCH/MCP_REMOTE；mode public|allowlist；host 精确/`*.domain`，
  大小写不敏感）与 `EgressException`（not_allowlisted/invalid_url）；默认 public 保持现状，
  不替代 SsrfGuard。
- `WebFetchService` 可选注入策略，先检查（白名单拒绝不触发 DNS），再走 SSRF/DeepSeek/本地直连；
  `WebToolsService` 返回 `URL 被拒绝: ...`。`McpClientProvider` 远程连接先检查 MCP_REMOTE、
  再做 SSRF，拒绝抛 `IllegalArgumentException`；`McpToolsService` 注入。旧构造保留 public 语义。
- 配置 `network.egress.mode`/`network.egress.allow`；可信行情数据源不受影响；工具面仍 81。

## Unreleased — D2c-3 审计观测指标

- `ToolAudit` 增加线程安全计数器 recorded/writeFailures/byStatus/byTool/lastTimestamp；
  `snapshot()` 返回计数 + fileBytes/rotatedFiles（不含参数/结果正文）。
- `MetricsCollector` 增加三参 `(EventBus, ToolRuntime, ToolAudit)` @Inject 构造（旧单参/双参保留）；
  `/api/metrics` 新增 `toolAudit` 节点，未装配时零值；旧键不变。
- 工具面仍 81。

## Unreleased — D2c-2 工具审计落盘 + 查询 API

- 新增 `app.audit.ToolAudit`（实现 ToolAuditSink）：`audit/tools.jsonl` 白名单 JSONL、
  synchronized 追加、0600、写失败 fail-open；`audit.tool.maxBytes`(20MB)/`audit.tool.keepFiles`(2)
  轮转，查询合并 active+轮转、新→旧、坏行跳过。
- `ToolAuditFilter`（sessionId/tool/status/since/until/limit，limit 50/200）。
- `GET /api/audit/tools`（AdminAuth.requireStrict）返回 {count,items}，不暴露路径/原文。
- OpsModule 绑定 ToolAudit + RuntimeHook 接线 ToolRuntime.setAuditSink（不可用时 WARN 不崩）；
  工具面仍 81。

## Unreleased — D2c-1 工具审计 seam

- agent 新增 `ToolAuditEvent`（状态 DENIED/APPROVAL_REQUIRED/RESOURCE_BUSY/OK/FAILED/TIMEOUT/CANCELLED）
  与 `ToolAuditSink`（默认 NOOP）；`ToolRuntime.setAuditSink` 注入，每次调用恰好一条：
  未知工具、preDecision/preflight DENY、ASK、执行结果、取消均覆盖；重试只记最终一条。
- 事件只带 `ApprovalScope.fingerprint` 与 outputChars/degraded/legacy/reason，不含参数/结果原文；
  sink 异常被吞掉，不改变审批/资源/返回值。仅内存 seam，不落盘、无 API。

## Unreleased — D2b-2 后台任务配额与资源指标

- kernel 新增 `BackgroundTaskMetrics`（进程级 submitted/started/completed/failed/rejected/active）
  与 `BackgroundTaskQuota`（按 kind 单飞 + 最小提交间隔，默认各 1 并发/5s；Lease 幂等释放）。
- `BacktestRunService.submit` 接入配额：拒绝抛明确错误；runJob 计 started，finally 按终态计
  completed/failed 并释放；保留旧反射 runJob 签名。
- `DataBackfillService.backfill/resume/resumeDeep` 接入配额：拒绝返回现有 progress 并计 rejected；
  finally 按 progress.status 计 completed/failed。
- `ToolRuntime.snapshot()` 增加 acquired/busy/active/abandoned；`MetricsCollector` 可选注入
  ToolRuntime，`/api/metrics` 追加 `backgroundTasks` 与 `toolResource`（旧键不变）。
- 工具面仍 81；审批/工具治理语义不变。

## Unreleased — D2b-1 工具资源预算

- `ToolDef` 构建时 HEAVY 未声明并发上限默认 1；其余不限。
- `ToolRuntime` 增加按工具全局 Semaphore + 按会话+工具 Semaphore（公平，会话内同工具串行）；
  等待上限 `tool.resource.waitMs`（默认 30000）；超时返回 `RESOURCE_BUSY`（不重试），
  中断抛 CancelledException；许可由 worker finally 释放（超时弃置 worker 不提前释放，
  启动失败立即释放）。
- `ChatAgent` 在 chatInternal/子代理运行设置/清理 ToolRuntime 会话；clearSession 清理许可表。
- 输出上限：`maxOutputChars>0` 截断并标记 degraded（原因写上上限），否则沿用 20000。
- 审批/工具面不变（81）。

## Unreleased — D2a-2 治理元数据落地审批

- `ToolRuntime.preflight` 顺序扩展：TRADE 强制 ASK（AUTO/显式 ALLOW/记忆不可绕过，READONLY 先 DENY）；
  HEAVY 默认 ASK（owner autoAllow/AUTO/记忆不可绕过，仅用户显式 ALLOW 可放行）；
  原有用户 DENY/ASK、readOnly、alwaysAsk、AUTO、remembered 语义保留。
- 长尾 `tool_invoke` 改为走同一 preflight（ApprovalScope.ask），heavy/trade/需审批工具
  不再能经目录执行。
- 保留低风险写的 owner autoAllow 例外；工具面仍 81；元数据字段未改动。

## Unreleased — D2a 工具治理元数据 + /api/tools

- `ToolDef` 新增 `resourceClass(LIGHT/NETWORK/HEAVY/FINANCIAL)`、`sideEffect(READ/WRITE/TRADE)`、
  `maxConcurrent`、`maxOutputChars`；Builder 提供 `.resource/.sideEffect/.heavy/.network/.financial/.trade`
  与上限 setter；构建期校验（只读↔READ、非只读≠READ、TRADE 必须 alwaysAsk、上限非负）。
- `fromRawSchema` 只读→LIGHT/READ、非只读→HEAVY/WRITE；`degraded()` 保留治理字段；
  原 `readOnly/alwaysAsk/timeoutMs` 语义不变，不接审批/运行时。
- 第一批分类：11 个 HEAVY、4 个 NETWORK（见 `docs/tool-governance.md`）；其余非只读默认 WRITE/LIGHT。
- `/api/tools` 每工具追加 `resourceClass/sideEffect/maxConcurrent/maxOutputChars`，旧字段/顺序/值不变；
  工具面仍 81。

## Unreleased — D1a/D1b ACP v1 只读 stdio 宿主

- `AgentApp.main` 首参 `acp` → `AcpMain`：保存协议 stdout、`System.setOut(System.err)`，
  以 `AgentApp.start(args, http=false)` 启动容器（不装 HttpModule、不写端口文件）；EOF 后关闭容器。
- 新增 `AcpServer/AcpJsonRpc/AcpProtocol/AcpSessionRegistry/AcpEventWriter`：
  initialize（protocolVersion=1，image/audio/embedded/mcp 均不广告，session close）、
  session/new（绝对 cwd）、session/prompt（仅 text block、同会话并发 -32000、流式 session/update）、
  session/cancel、session/close；错误码 -32700/-32600/-32602/-32601/-32003/-32002/-32001/-32000。
- 新增 `AcpAgentPort` + `ChatAgentAcpBridge`：会话以 READONLY 创建（写工具直接拒绝、不接 HITL），
  cancel/close 调 ChatAgent.stop，close 不删历史；delta/tool/final 去重。
- 文档 `docs/acp.md`、`dist/bin/free-acp.sh`；工具面不变（81）。

## Unreleased — C7c Loop / Goal 终态接入通知收件箱

- `LoopService` 注入可选 `ProgramNoticeSink`：一次性任务 success/failed/cancelled 与 WAITING 发通知；
  周期任务普通成功/失败、用户停用/删除、会话删除不通知；sink 异常只告警。
- `GoalAutoService` 注入可选 Sink：自动推进停止/终态发通知（ACHIEVED/BLOCKED/WAITING/CANCELLED），
  继续下一轮与手动 goal_update 不通知；startedAt+status 去重，sink 异常隔离。
- `ProgramInboxStore` 增加 `closeSession/openSession`：clearSession 先关闭（迟到 emit 丢弃）
  再清文件；createSession/首次活跃会话重新打开。
- 通知 id：`pn-loop-{id}` / `pn-goal-{id}`；任务/工具面/API/TUI 行为不变。

## Unreleased — C7b 子代理终态通知 + TUI 未读/`/notices`

- `SubagentTaskManager` 在任务终态（锁外、每任务一次）经 `ProgramNoticeSink` 发布通知：
  success/失败/超时/取消按约定映射；source=subagent、id=pn-{taskId}；sink 异常不影响任务与 `task_wait`。
- `ProgramInboxStore` 实现 `ProgramNoticeSink`；ChatModule 的 manager 注入收件箱。
- TUI 状态行新增未读通知数（>0 显示 `· 通知 N`；离线/无会话不显示；接口失败保留上一值）。
- 新增 `/notices`：列表（不自动已读）、`read [id]`、`clear`；状态图标/颜色、相对时间、摘要首行；
  HTTP 错误不打断 REPL。工具面仍 81。

## Unreleased — C7a ProgramInbox 核心与通知 API

- 新增 `ProgramNotice`（source=loop/goal/subagent，status=success/failed/cancelled/waiting/blocked，
  title≤200/summary≤2000 去控制字符，readAt=0 未读）与 `ProgramNoticeSink` 出口接口（只定义）。
- 同一 `(source,taskId)` 合并：保留首次 id/createdAt；内容/状态变化重置未读，完全相同保留已读。
- `ProgramInboxStore`：`sessions/inbox/{sessionId}.json`，AtomicWrite、每会话 50 条、7 天 TTL、
  list 倒序、损坏文件回落空、写失败回滚；受 `chat.session.persist` 控制，可纯内存。
- HTTP：`GET /api/program/notices`（unreadOnly）、`POST /api/program/notices/read`
  （noticeId 空=全部）、`DELETE /api/program/notices`；归属复用 ChatAgent owner/account，
  非法 400、不归属 404；`/api/program` 纳入 ChatAuthFilter 严格鉴权（不误伤 /api/programmatic）。
- `ChatAgent` 可空 `ProgramInboxStore` 构造参数，`clearSession` 级联清空；工具面保持 81。

## Unreleased — C6 目标达成验证器

- `goal_update(status=achieved)` 增加验证闸门：先跑 test/build 预设命令，通过才落 achieved；
  失败/超时/未知项目 fail-closed，目标 status/version 不变。验证期间目标被并发修改或
  clear+recreate 时，按 goal id+version 的 CAS 拒绝写入（旧验证结果也不会落到新目标）。
- 新增 `goal_validate`（写 + alwaysAsk）：enabled/kind/cwd/timeout_seconds；全局
  `goal.validator.enabled=false` + 每目标 `validation.enabled=false` 双层默认关闭；
  `goal.validator.root`、`goal.validator.concurrency` 可配。chat 核心工具面 80→81。
- `GoalValidation` 与 `auto` 并列存 `sessions/goals/{sid}.json`；GoalStore 增加
  get/set/updateValidation 与 updateValidationIfCurrent（原子写、clear 级联、坏数据回落）。
- `CommandGoalValidator`：jeno/maven/gradle/npm/python 预设；`ProcessCommandRunner`
  无 shell、cwd realpath 约束、超时销毁进程树、输出尾 500 字符、环境变量严格白名单
  （PATH/HOME/JAVA_HOME/LANG/TMPDIR 等，挡掉 JAVA_TOOL_OPTIONS/NODE_OPTIONS/LD_PRELOAD）。
- `GoalValidationService`：全局开关 + 单飞 + cwd 校验 + last* CAS 回写（写失败只告警）。
- 文档：新增 `docs/goal-validator.md`，更新 configuration/AGENTS/roadmap。

## Unreleased — C5 异步只读子代理

- 新增 `SubagentTaskManager`：每会话最多 8 个未终态任务、2 并发、结果保留 30 分钟；
  `task_start` 立即返回，`task_wait` 等待（超时不取消），`task_stop` 幂等取消；
  `task_start` 走 detached 执行，父 run 结束/取消不影响后台任务。
- `SubagentAbility` 增加 `task_start/task_wait/task_stop` 三个 readOnly 工具；
  工具面 77→80；同步 `task` 不变。
- `ChatAgent.clearSession` 级联 `cancelSession`；异步任务不写父历史、仍禁止递归/写操作。
- 修正 prompt 以 `!` 开头被误判为错误的 sentinel 问题。

## Unreleased — B5e TuiMain 收口

- 新增 `TuiStartup`：终端构建、致命错误诊断、端口发现、等待后端、banner、dumb 判定。
- 新增 `TuiStatusController`：工具面统计、状态/队列快照、1.5s poller、离线缓存、
  `markChatFinished`、诊断完成事件游标。
- 普通消息发送移到 `TuiChatCommands.chat`；`TuiMain` 只保留启动/组装/REPL/quit，
  从 814 行收敛到 **258 行**，清理未用 import 与旧注释。
- 状态读取/诊断通知输出补 flush；行为与输出语义不变。

## Unreleased — B5d TuiCommandRouter

- 新增 `TuiJson` / `TuiCommandGroup` / `TuiCommandRouter`，把 `TuiMain.command()`
  的 30+ 分支拆到 Chat/Research/Account/System/Settings/Data 六个命令组。
- `TuiMain` 只保留 REPL、JLine、启动/状态行、普通消息和 `/quit`；补全列表来自
  router；未知命令提示、tokenization、参数与输出语义不变。
- `TuiCommandRouter` 对重复命令 fail-fast；`/approvals`、`/mode` 纳入补全。
- 相关 TUI 测试迁移/补充；TuiMain 收敛到 846 行。

## Unreleased — B5c TuiChatView / TuiApprovalView

- 新增 `TuiTerminal`：终端输出锁与 header/divider/row/metric/dim 等原语。
- 新增 `TuiChatView`：SSE 读取/SAEP 分发、delta/table/代码块状态、工具摘要、
  诊断 SSE 进度与结果渲染；`TuiMain` 仅保留命令入口与委托。
- 新增 `TuiApprovalView`：审批卡渲染、逐张/批量决策、参数编辑、快速回复、
  续跑 SSE 与 `decisionStreamRendered`；通过 setter 与 ChatView 接线。
- `renderChat` 补 ERROR 分支，审批恢复的 HTTP/解析错误不再静默。
- `TuiApprovalTest`/`TuiStreamEventTest` 改为直接测 view；输出/交互语义不变。

## Unreleased — B5b TuiMarkdownRenderer

- 新增 `TuiMarkdownRenderer`：把 Markdown 行内样式、CJK/ANSI 宽度、软换行、
  收尾标点修正、表格解析/对齐/自适应换行从 `TuiMain` 外移为纯静态函数。
- `TuiMain` 保留 delta/table 缓冲、代码块状态与 `emitMarkdownLine`/`flushTableBlock`
  流式编排；输出、ANSI、换行和表格对齐逐字节不变。
- `TuiMarkdownTest`/`TuiTableTest` 改为直接测 renderer；新增 B5b 独立契约测试。

## Unreleased — B5a TuiApiClient + TuiSessionState

- 新增 `TuiApiClient`：TUI 的 baseUrl/admin token/HttpClient、GET/POST、healthz、
  SSE 流请求从 `TuiMain` 外移；非法 JSON 200 仍按原 `Json.parse` 语义回落空对象。
- 新增 `TuiSessionState`：活动会话/账户、附件、审批挂起、工具计数、状态栏快照、
  诊断游标等非渲染状态外移；线程可见性与集合活引用语义保持。
- `TuiMain` 仅保留命令编排与渲染，HTTP/状态字段不再内联；TUI 输出/命令/SSE 行为不变。

## Unreleased — B4 ChatHandlers 路由组拆分

- 删除 1219 行的 `ChatHandlers`，按路由组拆成 `ChatSendHandlers` /
  `ChatHistoryHandlers` / `ChatSessionHandlers` / `ChatDiagnosisHandlers` /
  `ChatRunHandlers` / `ChatApprovalHandlers` / `ChatAttachmentHandlers`；
  公共逻辑拆到 `ChatHandlerSupport` / `ChatResponseJson` / `ChatSse`。
- 路由 path/method/注册顺序、HTTP 状态码、错误文案、JSON 字段与 SSE 事件顺序不变；
  旧 `ChatHandlers` 兼容壳已删除。
- 新增 `ChatRouteContractTest` 与 `ChatResponseJsonContractTest` 钉住路由/响应契约。

## Unreleased — B3c ChatResumeCoordinator

- 新增 `ChatResumeCoordinator`：审批续跑的会话占位、journal 开启/收尾、决策消费与
  审计、duplicate/complete/degraded/审批卡分支、队列唤醒从 `ChatAgent` 抽出；
  `AgentRunner.resume`、工具/预算/链式挂起/错误映射仍由 `ChatAgent` 经
  `ResumeEngine` 回调。
- `ChatAgent` 公开 `resume` 重载委托 coordinator；响应文案、journal、审计、
  degraded、链式挂起与队列行为不变。
- B3 三个切片（ApprovalService / JournalService / ResumeCoordinator）完成。

## Unreleased — B3b ChatJournalService

- 新增 `ChatJournalService`：从 `ChatAgent` 抽出 journal 的开启/包装 listener/
  收尾/abandon/恢复/封存/清理；`sessionsDir=null` 时全部 no-op。
- `ChatAgent` 删除 `abandonedJournals` 字段，chat/resume 的 journal 生命周期、
  `recoverIncompleteRuns` 的 skipped 过滤、truncate 后 seal、clearSession 的
  journal 清理全部委托 service；`ChatRunJournal` 文件格式与恢复语义不变。
- `finish(persisted)` 保持“成功写 end:closed / 未落盘登记 abandon”分支；
  `ChatTruncateSealTest` 改走 service accessor。
- `ChatJournalService` 对 null/blank session 做显式 no-op，避免 `clear("")`
  误删 runs 根目录。

## Unreleased — B3a ChatApprovalService

- 新增 `ChatApprovalService`：从 `ChatAgent` 抽出 HITL 挂起单、会话审批模式/记忆
  与 `ApprovalAudit` 决策审计；`register/decide/removeSession` 保持批次覆盖、逐卡
  决策、complete 后原子移除、degraded/重复/跨会话语义。
- `ChatAgent` 删除 `hitlStore` / `approvalScopes` / `approvalAudit` 字段，公开
  `approvalScope/approvalMode/setApprovalMode/pendingApprovals` 委托 service；
  resume 引擎编排与 journal 仍在 ChatAgent（B3b/B3c）。
- 审计行为不变：batch_open / decision / batch_complete；重复决策不重复写审计。

## Unreleased — 只读子代理（Phase 6）

- 新增 `SubagentAbility.task`：把一段独立只读研究委托给子代理；子代理有独立
  system/历史/工具循环，不写父会话历史，不支持递归委派。
- `SubagentProfile.SPEC` 只选只读能力组并再剔除写工具；子代理运行使用
  `ApprovalScope(READONLY)` 第二道闸，4 轮 / 12 万字符 / 180 秒预算。
- 父 run 取消按 session 查 `ChatRunCoordinator.active` 透传；子代理在独立虚拟线程
  跑，父线程 `ToolRuntime` 守卫 ThreadLocal 不被污染。
- chat 核心工具面 76 → 77；同步 `task_start/task_wait/task_stop` 留 Phase 6b。

## Unreleased — 目标自动推进（Phase 5）

- 新增 `GoalAutoState`（随目标 JSON 的 `auto` 字段持久化，默认 disabled）与
  `GoalAutoService`：独立 `SessionProgramScheduler`（不与 LoopService 共用）、15s tick、
  虚拟线程执行；预算（轮次/时长）与熔断（连续失败/`goal.version` 无进展）在 store 锁内判定。
- 新工具 `goal_auto`（写，`alwaysAsk`；不进免审白名单）；`goal_get`/`GET /api/goals`
  返回 `auto` 策略。chat 核心工具面 75→76。
- `goal.auto.enabled`（默认 true）：总开关；关闭后仍可写策略但不执行。

## Unreleased — 审批端点鉴权

- 整组 `/api/chat/**`（对话/审批/会话写入）接入 `ChatAuthFilter` +
  `AdminAuth.requireStrict`：仅 loopback 或已配置 `HARNESS_ADMIN_TOKEN` 的非本机来源；
  `userId/accountId` 只做会话归属，不再被当作身份凭证。审批端点逐端点保留同一检查。
- 文档注明单用户本地模型：如需真正的多用户登录，另做认证层；反代信任 loopback 的部署仍需反代鉴权。
- AGENTS / docs/approval-v2 同步。

## Unreleased — truncate 落盘失败边界

- `docs/history-persistence` 收窄口径：截断/重发失败时内存已截断、磁盘仍是旧快照，
  journal 清理不能阻止重启复活旧内容；后续已改为只有落盘成功才清理
  （见「truncate 落盘结果驱动 journal 清理」）。

## Unreleased — ChatRunCoordinator（Phase 4）

- 新增 `ChatRunCoordinator`：会话单飞、停止、运行中插话、运行中排队的独立对象；
  `ChatAgent` 不再直接持有 `ChatSessionRuns` / `ChatQueue` / 当前 run ThreadLocal。
- 公开 `stop/steer/enqueue/queueStatus/clearQueue/status` 语义不变；排队/插话 record
  迁到 coordinator，handlers 只依赖 accessor。
- coordinator 对 null/blank session 做容错（false/null/空操作）；HITL、journal、
  SSE 投递仍留在 `ChatAgent`，作为 Phase 4 下一刀。

## Unreleased — 会话 Loop（Phase 3）

- 新增 `app/chat/loop`：`LoopTask` / `LoopTaskStore` / `LoopService` /
  `LoopProgramExecutor` / `LoopAbility`，基于 `ProgramScheduler.claimDue`。
- 支持间隔（1–10080 分钟）与一次性 `run_at`；每会话 10 条、全局 100 条；
  落 `sessions/loops/{sessionId}.json`，`chat.session.persist=false` 时纯内存。
- chat 工具面新增 `loop_create/list/update/delete`（75 个核心工具）；写工具默认审批 + `alwaysAsk` 硬闸。
- ChatModule 增加 15s daemon tick（`chat.loop.enabled`，默认 true）；后台轮次走
  正常 `ChatAgent.chat`，Busy/审批挂起按 SKIPPED 60s 重试，一次性任务完成后关闭。
- `ProgramScheduler` 增加 `claimDue`（原子取出到期任务，不执行），供 Loop 异步派发；
  本阶段不做 cron、HTTP CRUD、会话删除级联。

## Unreleased — ProgramScheduler 接缝

- 新增 `app/chat/program`：`ProgramTask` / `ProgramResult` / `ProgramExecutor` /
  `ProgramScheduler` + 内存实现 `SessionProgramScheduler`。
- 任务键为 `(sessionId, taskId)`；一次性到期、tick 串行执行、执行前移除；
  `CANCELLED`/`InterruptedException` 停止本批，单任务异常不影响后续。
- 本阶段只定接缝，不接 ChatModule、不接 tick driver；Loop/Goal/Subagent 的
  重排、预算、持久化和忙态判断留在上层，见 `docs/program-scheduler.md`。

## Unreleased — SAEP Phase 1 / Infra 接缝

- SAEP-only：移除 SSE 旧 `status/index/text` 字段；TUI 直接按 `event/payload` 分发。
- 初始流与续流共用 `ChatBlockEmitter`；WebUI 本阶段不维护。
- 新增 `ChatSessionRepository` 端口，`ChatAgent` 只依赖接口，`ChatSessionStore` 为当前实现；
  `ChatModule` 将接口绑定到同一个 store 实例。
- 新增 `docs/chat-infra.md`；后续按 coordinator → program scheduler → transport 抽。

## Unreleased — SAEP Phase 0

- 新增聊天事件信封 `ChatEvent` / `ChatEvents` / `ChatEventSink` / `SseChatEventSink`；
  SSE 只输出 `event/payload/runId/reasonId`，旧 `status/index/text` 已移除。
- 初始流与 HITL 续流共用 `ChatBlockEmitter`；TUI 改为 SAEP-only，WebUI 暂不维护。
- 工具事件 `isError/toolStatus` 反映真实状态；初始流补 `system.done`；`taskId` 不再占用
  工具 callId；已有会话自动补 `sessionId`。
- 初始流与续流抽 `ChatBlockEmitter`；docs 补 payload schema。
- 新增 `docs/chat-events.md`；TUI/ACP 适配器留 Phase 1。

## Unreleased — 历史裁剪

- 从全部 Git 历史移除审计/个人数据/证据文档：`AUDIT-*`、`EXCEPTION_AUDIT*`、
  `docs/agent-harness-prompt-audit-*`、`docs/personal-*-audit-*`、
  `docs/storage-backtest-factor-audit-*`、`docs/audit-replay-*`、`docs/audit-evidence/`。
- 测试假密钥替换为 `dummy-key-9876`；裁剪前 mirror 备份见仓库外
  `/Users/dzb/Projects/free-harness-pre-trim-20261210.git`。
- 说明：历史重写只影响 Git 对象；已公开期间的克隆/缓存/派生仓库无法由本操作撤回。

## Unreleased — 已知债务归档

- 新增 `docs/known-debt.md`，归档测试环境/CI、journal 恢复、truncate/HTTP 与本地认证的
  已知债务、影响和退出条件；本条线不再继续叠测试基建 PR。

## Unreleased — appDataDir 覆盖优先级修正

- `DataLayout.resolveAppDataDir` 改为 `harness.app.dir` sysprop 优先于
  `HARNESS_APP_DIR` env，与其他路径（dataRoot/configDir/ConfigBootstrap）一致；
  env 仅在 sysprop 未设置时生效。新增 both-set 回归，避免测试沙箱被 env 击穿。

## Unreleased — smoke 环境隔离加固

- smoke 测试拒绝 `HARNESS_APP_DIR` / `HARNESS_RUNTIME_DIR` / `HITHINK_FINANCE_API_KEY`
  非空 env；设置 `harness.config.dir` / `harness.runtime.dir` / `harness.log.dir`
  到 `@TempDir`。
- sysprop 保存改用 `containsKey`，零泄漏检查移到 `@AfterEach` 并保证失败也恢复原值；
  默认键断言覆盖 `freeway.db.url/username/password` 与 `freeway.http.server.port`。
- 预置股票缓存改用 `DataLayout.cacheDir()`，精确断言 `<app>/cache`。

## Unreleased — smoke 拆分与回滚身份

- `AgentAppSmokeTest` 把 truncate/regenerate HTTP 契约拆成独立
  `truncatePersistenceContract`，两个容器测试各自启动/关闭，局部失败不再跳过后续断言。
- `ChatSessionStore.addMessageWithResult` 落盘失败回滚按本次追加索引/对象身份删除；
  被淘汰消息回插内存时不再作为 `evicted` 返回，避免调用方清理仍在内存的 sidecar。
- 新增回滚身份/淘汰恢复回归；普通追加落盘失败时不再清理仍在磁盘上的淘汰消息 sidecar。
- `ChatSessionStore.addMessage` 收为包内；smoke 改用 `addMessageWithResult`。
- 两个受影响测试类用 `@ResourceLock(SYSTEM_PROPERTIES)` 串行化，并完整恢复原 sysprop。
- 普通追加失败的 sidecar 由懒对账回收的代价已写入 docs。

## Unreleased — truncate/regenerate 暴露落盘结果

- `POST /api/chat/session/truncate` 与 `/regenerate` 响应新增 `persisted`；
  `false` 表示内存已截断、主消息文件未落盘，重启后旧消息可能恢复。
- `ChatAgent` 新增 `truncateMessagesWithResult` / `truncateForEditWithResult`，
  `Regenerated` 带 `persisted`；旧布尔/计数方法保持兼容。
- Web 编辑/重新生成消费 `persisted=false` 并提示；regenerate 测试覆盖 true/false/缺字段，
  truncate 覆盖 true/false；负向用例断言 API 真被调用；容器 smoke 覆盖 200
  `persisted:true`/`truncatedFrom:"content"`、`persisted:false`、`index` 旧路径与
  regenerate 成功态；失败注入改用同名 `.tmp` 目录，不依赖 POSIX/root。
- 新增 truncate 失败/成功结果断言；docs/chat-session-runs 同步。

## Unreleased — truncate 落盘结果驱动 journal 清理

- `ChatSessionStore.truncateFromWithResult` 返回主消息文件是否真正落盘；
  `truncateFrom` 保持原返回类型。
- 截断/重发只有落盘成功才清理 abandon journal；失败时保留 journal，不再把
  “内存已截断”误当成“磁盘已同断”。新增落盘失败回归。

## Unreleased — abandon journal 后续封存

- 后续同会话追加落盘成功（失败回答已随整份快照写入）或截断/重发丢弃那段回答时，
  删除该会话遗留的 abandon journal，避免重启后重复恢复或复活已删除内容。
- 抽 `AbandonedJournalSeal` 登记（按会话隔离、删除失败保留重试）；新增单测。
- docs/history-persistence 同步。

## Unreleased — journal 收尾跟随历史落盘

- `ChatAgent` 的 `finally` 不再无条件 `journal.finish("closed")`：`ActiveRun` 记录
  最近一次历史追加是否落盘；失败则 `journal.abandon()`（不写 end），保留 journal
  供下次恢复，避免「回答没进 sess_*.json，journal 却已封口」。
- 本进程内 abandon 的 journal 记录在内存集合中，恢复扫描先跳过；进程重启后再恢复，
  避免同一回答在内存里重复叠加。
- 新增 abandon 后仍可恢复回归；docs/history-persistence 同步。

## Unreleased — 恢复先落消息再写标记

- `ChatRunJournal.recover` 支持恢复 sink：先让调用方把恢复消息写入会话历史，
  sink 确认落盘后才截断半行并补 `end:recovered`；sink 失败则不改 journal，
  下次继续尝试，避免「标记已写、消息没落盘」丢部分回答。
- `ChatSessionStore.addMessageWithResult` 暴露落盘结果；`ChatAgent.appendMessage`
  把结果传给恢复 sink，普通追加路径行为不变；落盘失败回滚内存，避免重试叠加。
- 标记写失败时删除 journal 文件，避免已落盘的恢复消息在下次加载重复追加。
- 新增「sink 先于 journal 标记」「sink 成功写标记」回归；docs/history-persistence 同步。

## Unreleased — 恢复日志尾部半行

- `ChatRunJournal.recoverOne` 改为按字节跟踪最后一条完整行；遇到半行/坏 UTF-8
  先截断到完整边界，再补写 `end:recovered`，避免下次加载重复追加「上次运行中断」。
- 恢复标记写失败不再把已生成的部分回答返回给调用方，避免每次加载重复落一条。
- 新增「尾部半行只恢复一次」「无换行完整行保留」「标记写失败不重复恢复」回归；
  docs/history-persistence 同步。

## Unreleased — journal end 写失败可重试

- `ChatRunJournal.finish` 不再提前置 `finished`：只有 `end` 真正写成功才标记完成；
  首次写失败会重开并自动重试一次。仍失败则关闭 channel；生产每 run 只调用一次
  `finish`，此时日志仍无 `end`，会落入与崩溃相同的恢复窗口（不再提前锁死）。
- `append` 记录最后一条完整行的 `goodLength`，重试前截断半行，避免 end 拼在残行后。
- 新增「end 写失败后再次 finish 能补写」回归；docs/history-persistence 同步。

## Unreleased — journal 中断后重开

- `ChatRunJournal.append` 遇到 `ClosedChannelException`（中断落在 write 中途，
  InterruptibleChannel 已永久关闭）时重开文件、截断本次可能写入的字节再重试；
  重试幂等，不会整行重复。`finish` 与 append 共用写锁，避免收尾后 channel 复活。
- 新增「channel 被关闭后仍能写 journal end」回归；docs/history-persistence 同步。

## Unreleased — 中断位不阻断历史落盘

- 停止请求与收尾回答可能同时发生：`ChatSessionStore.persistSession` 在落盘前清掉
  线程中断位，避免 `FileChannel` 立即失败导致已返回的回答刷新后消失。
- `ChatRunJournal.append` 同样临时清中断位；即使收尾时中断位置位，也能写
  `end:closed`，避免下次加载重复追加「上次运行中断」恢复块。
- 新增「中断位下已完成回答仍可重启恢复」「中断位不影响 journal 收尾」回归；
  docs/history-persistence、docs/chat-session-runs 同步。

## Unreleased — 收尾超时取消竞态

- `AgentRunner` 强制收尾轮在超时/异常返回时复查取消信号：用户停止优先返回
  `CANCELLED`，不再把「刚好点停止」误报为 `WRAPUP_TIMEOUT`/通用失败。
- 收尾已产出非空正文时不因迟到的取消而丢弃；只拿到空白正文且已取消时按
  `CANCELLED` 处理，避免落空回答。
- 新增收尾超时与取消撞车、迟到取消保留正文、空白正文取消回归；
  docs/approval-v2、docs/chat-session-runs、AGENTS 同步。

## Unreleased — 收尾超时单独文案

- `AgentRunner` 新增 `StopReason.WRAPUP_TIMEOUT`，与普通预算耗尽区分；预算耗尽
  统计仍把两者计入。
- `ChatAgent` 对收尾超时返回专门文案（超出时长上限），不再复用「抱歉，这次没能
  好好回答您」；PM 编排、ResearchManager、AgentHeartbeat 同步避免把收尾超时说成
  「守卫中止」或把英文枚举推给用户。

## Unreleased — 强制收尾轮独立超时

- 循环外强制收尾（预算耗尽/超时兜底/最后一轮空工具面）此前直接调用 LLM，无墙钟；
  deadline 已耗尽后仍可能走完整重试链（最多 3 次 × 120s），会话单飞被长期占住。
- `AgentRunner` 的收尾轮优先使用 run 剩余墙钟，且至少保留 `WRAPUP_TIMEOUT_MS`
  （150s = 传输层 120s 上限 + 30s 余量）；超时取消 worker（后续细分
  `WRAPUP_TIMEOUT`，见上一条），取消场景返回 `CANCELLED`。
- 新增收尾轮超时回归；docs/agent-autonomy-design、docs/approval-v2、AGENTS 同步。

## Unreleased — 批准工具执行时间计入墙钟

- `AgentRunner.resume` 测量批准批次执行耗时，并把 `driveOnce` 的墙钟起点回拨，
  使审批通过后的慢工具（回填/回测等）计入同一 run 的 15 分钟 deadline；
  不会在批次结束后重新获得完整预算。回拨上限保留 30s 最终收尾窗口
  （budget 本身不足 30s 时全额保留），避免长工具执行完第一轮就因超时拿不到回答。
  首轮 LLM 超时也改走空工具面强制收尾，而不是直接返回 null。
- 新增慢工具续跑预算回归；docs/approval-v2 同步。

## Unreleased — 旧 sidecar 对账

- `ChatBlockStore.reconcile` 按当前会话消息的 `ToolResult.detailRef` 对账，删除历史遗留/
  截断后未回收的孤儿全文与 AtomicWrite 的 `.txt.tmp` 残留；空消息快照不当作权威，
  避免文件解析失败时误删全部 sidecar。
- `ChatAgent.messages` 用独立对账标记懒执行（不占 chat run 槽位），有活跃 run/待审批时
  跳过；请求历史/切换会话即可回收。新增 sidecar 对账单测；docs/history-persistence 同步。

## Unreleased — 编辑重发索引一致

- `POST /api/chat/session/truncate` 新增 `content` 定位：服务端按最后一条匹配的
  user 消息截断，不再依赖前端渲染索引（问候/空消息/排队占位会让 index 偏移）；
  旧 `index` 参数保留兼容。
- Web 编辑重发同时发送 content + index；新后端 content 为主、index 作为重复内容的
  定位 hint（指向同内容 USER 才采用），旧后端仍可用 index。
- 编辑重发现在有 busy 态；重发失败把编辑文本放回输入框；截断失败显示 JSON error。
- 回归：按内容定位、重复内容 hint、前端先截断后发送；docs/chat-session-runs 同步。

## Unreleased — 重新生成截断

- 新增 `POST /api/chat/session/regenerate`：服务端从最后一条 user 起截断
  （含旧 assistant），不再依赖前端渲染索引；响应回传被移除的 user 文本与
  attachmentIds，前端原样重发（附件内容不丢）。
- 端点先做 LLM 就绪预检；无 user/未知会话 404；run/待审批 409。
- Web 先调用成功后再本地重发；重发失败把问题放回输入框。
- 回归：服务端最后 user/assistant 被截断、前端调用顺序与重发内容；
  docs/chat-session-runs 同步。

## Unreleased — 深度诊断结果写入会话

- 新增 `POST /api/chat/diagnosis`：深度诊断 SSE 出最终报告后，Web 回调服务端把
  结构化摘要补写进发起会话（`ChatAgent.recordDeepDiagnosis` 从诊断账本读取，
  按 code/date 幂等）；刷新会话不再只剩“正在诊断…”。
- `DiagnosisGraph` 的 result 事件移到 `DiagnosisRunService.store.save` 之后，
  避免浏览器回调早于账本落盘；只读当日账本，不用旧日期 fallback 冒充新诊断。
- 回调捕获发起时的 sessionId，切会话后仍写回原会话；补写先占会话运行，避免
  与流式 chat 的整文件历史写并发覆盖。
- 边界：页面在最终 result 前关闭则不会触发回调；诊断账本仍有记录，可重新查看/诊断。

## Unreleased — 对话续跑预算与历史恢复

- `Suspended` 记录挂起轮次 `turn` 与已消耗墙钟 `elapsedMs`，随 `SuspensionCodec`
  落盘；`ChatAgent` 续跑时用剩余轮次/剩余 deadline 构造 `RunBudget`，链式审批
  累加各段消耗，不再重置 8 轮 / 15 分钟。旧快照缺字段按 0 处理（向后兼容）。
- 新增 `Suspended`/codec 回归断言；docs/approval-v2 同步。
- `/api/chat/history` 返回 assistant `blocks`，Web 刷新后恢复工具轨迹卡；
  消息截断与 100 条滚动窗口淘汰都会清理对应 `ChatBlockStore` sidecar，避免孤儿全文文件。
- 超时后续跑给 30s 最小收尾窗口（不再用 1ms 假窗口）；`CHAT_MAX_CHARS` 单源。
- `update_notes` 的挂载改为会话级标志：续跑剩余轮次 <8 也不中途摘工具，
  避免 system prompt 已承诺却不在工具面（前缀/提示一致性）。
- 新增 `POST /api/chat/stream`：message/附件走 JSON body，避免长文本撞 URL 上限；
  Web 改用 POST 流，TUI/旧客户端继续走 GET query；POST 兼容 GET 的逗号串 attachmentIds。
- Web 刷新/切会话时读取 `/api/chat/status`：后台 run 未结束时恢复“停止”入口，
  不再只能等 15 分钟；POST stream 增加 smoke 路由断言。
- 空 `userId` 统一按非法 400（不再静默落到 local）；docs/chat-session-runs 同步。

## Unreleased — 对话管线审计

- 历史回放不再假设 user 与 assistant 紧邻：同一 user 后有多条 assistant（审批卡 +
  续跑最终回答）时取最后一条有效回答，避免审批卡冒充回答、丢掉最终结论。
- 审批卡不写会话主消息流；刷新后由 `/api/chat/hitl/pending` 重建，避免历史文本与
  交互卡重复。
- HITL 续跑也开 `ChatRunJournal`；续跑后的回答按块序列落历史，保留工具轨迹。
- 审批完成后触发排队执行；有未决审批时不提前 claim 队列，避免后台线程空等。
- 消息截断（编辑重发）先占会话运行；run 中/待审批时 409，避免截断正在写入的历史。
- 会话读取返回稳定快照；清空会话同步删除 `.meta.json`；修复 no-persist 模式写 meta
  的 NPE 警告；`allSessionIds` 排除 meta sidecar。
- 记忆快照读取失败时本轮降级且不缓存，避免数据采集事务竞争让整条对话失败。
- `GET /api/chat/history?sessionId=`、审批卡/模式端点补会话归属校验（userId/accountId）；
  对话 SSE/POST/Clear 补 sessionId 白名单。
- docs/chat-history、history-persistence、chat-session-runs、chat-queue、approval-v2 同步。

## Unreleased — 画像路由与审批摘要修复

- 意图分类不再用裸「建议」触发荐股路径：补仓/投资观点类问题交给 chat 工具循环，
  修复用户回答画像问题后被回「您还没有设置投资画像」、被迫重复设置画像。
- `ProfileAbility` 接入能力池并新增 `update_profile`：对话中把风险承受、期限、风格、
  总资金、单票上限写入 `UserProfileStore`（与诊断/推荐同一份画像）；用户明确要求时免逐次审批。
- TUI 审批续跑不再重复打印工具摘要：挂起前计数延续到续跑流，最终只打印一次合并摘要；
  `APPROVAL_REQUEST` 本身不打摘要。
- `MemoryStore` 建表改为先查列再迁移，移除每次检索的重复 `ALTER TABLE` 堆栈；
  `DocumentChunkStore` 只在构造器建表，避免请求路径 DDL 撞上数据采集事务守卫。
- 新增回归：意图分类、画像保存/校验、TUI 审批摘要合并。

## Unreleased — TUI 状态行

- TUI 每条命令/每轮对话后打印一行状态：在线/账号/会话/运行中/待审批/排队/插话/`/help`。
- 状态来自 `/api/chat/status` + `/api/chat/queue`，2s 超时；启动同步一次，之后后台虚拟线程
  每 1.5s 刷新，命令/对话路径只读快照，不增加每轮对话延迟；离线 5s 内复用失败快照。
- 新增 `TuiStatusLine` 纯函数与单测；不做固定底栏，保留原生 scrollback。

## Unreleased — HITL 流式恢复兼容与清理

- `NApprovalCard` 读取 SSE 到 result 后主动 `reader.cancel()`，避免遗留未读完响应体。
- Web/TUI 审批恢复增加跨版本 fallback：响应不是 `text/event-stream` 时按旧 JSON 处理；
  旧后端忽略 `?stream=1` 时不再卡在「流未返回结果」。
- TUI 非 200 响应读取错误体并返回 ERROR；JSON fallback 关闭 InputStream。

## Unreleased — 股息率口径修正

- `ValuationService` 股息率由「只查东财分红接口」改为**本地 `corporate_events`
  + 东财明细按 ex_date 合并**：同日去重、本地字段优先、缺失字段补全；
  12 个月窗口只计已到除权日的现金分红，未来除权日不计入。
- 修复中期分红（如 2026-09-24）在远端接口缺失导致股息率偏低；新增合并/窗口单测。
- 文档：`docs/data-layer-v2.md` §4.6 明确口径与边界。

## Unreleased — 消息搜索

- 新增 `GET /api/chat/search`：当前账户跨会话消息搜索（正文 + 工具摘要/附件名），
  大小写不敏感、时间倒序、最多 50 条；线性扫描不建 FTS。
- 对话页 🔍 / `⌘/Ctrl Shift F` 打开搜索弹窗，点击结果切换会话并按时间戳高亮定位。
- `ChatSessionStore.search` 覆盖用户/账户隔离；思考块不参与搜索。
- docs/message-search.md、快捷键文档/AGENTS/CHANGELOG。

## Unreleased — 键盘快捷键

- 全局快捷键：`?` 帮助、`g h/c/a/b/x/e/s` 导航、`t` 切明暗、`⌘/Ctrl K`
  聚焦诊股输入；`Esc` 关闭帮助；输入框/文本域内不触发单键。
- `ShortcutHost` 挂在 App，chord 1 秒超时；帮助弹窗与设置页共用
  `constants/shortcuts.ts` 唯一键位表；AppHeader 响应 `fh-focus-stock`。
- 设置页「对话与界面」新增只读快捷键卡片；新增 `ShortcutHost.spec.ts`。

## Unreleased — 数据导出

- 新增 `/api/export/{chat,diagnosis,portfolio,backtest}`：对话 Markdown/JSON
  （含工具 blocks）、诊断历史 CSV/JSON、组合持仓/成交 CSV/JSON、最近回测 JSON/CSV；
  全部走 AdminAuth，附件下载，UTF-8 BOM + CSV 公式注入转义。
- 设置页新增「数据导出」Tab；对话页会话菜单改为服务端导出 Markdown/JSON，
  不再只导前端可见文本。
- 对话导出校验会话归属/账户；组合导出校验账户；CSV 文件名固定 ASCII。

## Unreleased — 主题切换

- Web 新增暗色/亮色/跟随系统三种模式与蓝/青/紫/琥珀四套强调色；
  存入 `localStorage.fh-theme` / `fh-accent`，system 监听 `prefers-color-scheme`。
- 设置页「对话与界面」新增外观卡片（模式/色点/实时预览）；头部快捷明暗切换保留。
- Naive UI overrides 与 CSS 变量同步强调色；`--accent`/`--accent-soft` 即时生效。
- `KLineChart` / `BacktestNavChart` 跟随明暗（背景/网格/文字/基准线），
  `BacktestView` 指标卡改用语义变量；涨跌红绿固定不变。

## Unreleased — 设置页

- `/settings` 重做为四 Tab：模型与联网（LLM 供应商/Key/模型、搜索开关/后端/权威站点）、
  对话与界面（默认诊股模式/风格、TUI 工具轨迹）、账户管理、系统信息（构建/healthz/MCP/调试链接）。
- LLM 保存后立即做连通性校验；模型支持 `/models` 探测或手填；Key 只回显脱敏值、
  留空保留。搜索保存支持后端链与权威站点白名单。
- 设置写端点复用 `/api/setup/llm`、`/api/settings/web`、`/api/settings/tui` 的
  AdminAuth/热生效/落盘语义；`/setup` 仍只负责首启准备，不与本页重复。

## Unreleased — 会话历史持久化

- 会话主文件与 meta 落盘改用 `AtomicWrite.writeForce`（fsync），已返回的最终回答
  不再只停在页缓存。
- 新增 `ChatRunJournal`：每 run 追加 NDJSON（start/delta/tool/usage/end），
  `sessions/runs/{sid}/{runId}.jsonl`；保留 50 个/7 天，清空会话删除。
- 崩溃恢复：会话加载时扫描无 `end` 的运行，追加「⚠️ 上次运行在生成中中断」+
  已生成部分/工具摘要，并补写 `end:recovered`，避免重复；运行中不扫描。
- 不自动重跑、不重放 SSE；assistant 已落盘但 journal 未写 end 的极小窗口可能重复。

## Unreleased — 多模态输入

- 新增 `ImageInput`：上传图片解码前做 4000 万像素保护，最长边缩放到 1600，
  不透明图转 JPEG、透明图保留 PNG，GIF/可解码 WebP/超大 PNG 统一转兼容格式；
  解码失败保留原样，由模型/去图降级处理。
- `ChatAttachments.save` 在落盘前规范化，返回/加载的 name/mime 与实际文件一致。
- Web：📷 拍照/相册入口（`capture=environment`）、图片缩略图、待发图最多 3 张；
  🎤 使用浏览器 SpeechRecognition（zh-CN）做语音转文字，结果写入输入框。
- 图片仍走 chat/PM-loop 的 `image_url` content parts；DAG 深度诊断不消费图片；
  音频文件 ASR、视频、OCR、EXIF 方向校正不在本版。

## Unreleased — 文档 RAG 管线

- 新增 `DocumentChunkStore` + `TextChunker`：网页/上传文档按段落分块（900 字符、
  120 重叠、单文档 200 块），落主库 `knowledge_documents/knowledge_chunks` + FTS5；
  CJK LIKE 兜底；同 doc 同内容跳过，变化重建。
- owner 隔离：网页片段全局共享；附件/API 笔记只对本人可见；删除校验 owner。
- `web_fetch` 落全文时同步产出片段；chat 文档附件在 general chat 抽取时入索引。
- `search_documents` 改为片段级检索：返回来源/标题/URL/片段号/snippet/时效；
  `/api/documents` 提供列表、搜索、文本入库、删除。
- 词法 RAG（不依赖 embedding）；向量检索留后续。

## Unreleased — 会话目标（Goal）

- 新增 `GoalStore` + `Goal` + `GoalStatus`：每会话单槽，目标/成功标准/状态/进度/
  下一步/最近结果持久化到 `sessions/goals/{sid}.json`（原子写，随会话删除）。
- `GoalAbility`（chat 能力池 `goal`）：`goal_get/create/update/clear`；目标元数据
  owner 自动放行，但用户 DENY、只读模式与参数级规则仍优先。
- `ChatAgent` 在 system 尾部注入当前目标（order=85）；会话规则提示长期/多步目标
  用 goal 工具建档与更新。
- `/api/goals`（GET/POST/update/DELETE）；前端目标条（🎯 + 暂停/继续/清除）。
- v1 是用户驱动的目标状态机：不自动调度、不跑 Token/轮次预算、不做完成验证器。

## Unreleased — 会话排队（Queue）

- 新增 `ChatQueue`：每会话保存一条「当前 run 结束后执行」的消息；当前 run 的
  `finally` claim 后在虚拟线程走正常 `ChatAgent.chat`，单飞语义不变。
- `POST /api/chat/queue`（202）+ `GET /api/chat/queue`（状态）+ `DELETE /api/chat/queue`
  （取消/清理）；`POST /api/chat/stop` 同时取消当前 run 与队列。
- Web 运行中显示 `⏳ 排队`；排队 run 无 SSE，客户端轮询状态后刷新历史；
  失败/取消把原文放回输入框。队列仅内存、单会话一条、不跨重启。

## Unreleased — 运行中插话（Steer）

- `ChatSessionRuns.ActiveRun` 新增插话邮箱（单 run 5 条 / 单条 2000 字符）；
  `AgentRunner.Options.withSteerSource` 在每轮开始 drain，第 2 轮起以
  `[用户实时补充] ...` user 消息注入，不新起 run、不落会话历史。
- `POST /api/chat/steer` + `GET /api/chat/status.queuedSteers`；Web 运行中输入框保持可用，
  回车/`💬 插话` 触发；停止时清空邮箱。
- 零持久化 + 收尾竞态（最后一轮后到达的插话可能不生效）明确写入 `docs/chat-steer.md`；
  Queue（busy 时排到下一轮）仍属后续层，默认行为不变。

## Unreleased — 多轮历史分层回放

- `ChatHistoryPolicy`：最近 2 轮 FULL（工具结果优先取 `ChatBlockStore` sidecar 全文）、
  之后 2 轮 DIGEST（摘要）、更早 FINAL（仅正文/附件）；总预算仍 8K 字符，近期优先。
- `ChatReplayPolicy.Detail` 三档；FULL 缺失 sidecar 自动回落摘要；严格预算裁剪；
  仍以 assistant content 文本回放，不重建真实 tool_calls（避免悬空 call id）。
- `ChatHistoryBuilder` 独立组装并覆盖空回答/无块 v1 消息/预算边界测试。

## Unreleased — 参数级权限规则（permissions.json）

- `permissions.json` 支持顶层参数 glob 规则：`field` + `pattern`（`*`/`?`，区分大小写），
  可对 `web_fetch` 的 url、`backfill_data` 的 all 等做 DENY/ASK。
- **只收紧**：参数级 `ALLOW` 被拒绝并告警；priority<100；`field` 不存在不命中；
  显式 DENY/ASK 优先于 AUTO 与「总是允许」记忆。
- 新增 `PermissionGlob`（无正则注入面）；规则热重载/计数/非法字段校验补齐测试。

## Unreleased — 工具边界（错误分类 / 只读重试 / canonical 指纹）

- `ToolErrorKind` + `ToolErrorClassifier` + `ToolReply.errorKind()`：失败按
  MISSING_ARGUMENT/INVALID_ARGUMENT/PARSE/TIMEOUT/NETWORK/HTTP_*/RATE_LIMIT/AUTH/NO_DATA/UPSTREAM 分类；
  legacy 只识别明确错误前缀，避免成功载荷误判。
- 只读工具对 NETWORK/HTTP_5XX/RATE_LIMIT/UPSTREAM 自动重试一次（250ms，`[tool-retry]`）；
  写工具、参数错误、鉴权、404、超时不重试。`ToolLoopGuard` 第 4 层由此真正生效。
- `CanonicalJson` 统一审批记忆与循环守卫指纹（对象键序无关）；`ToolLoopGuard.excludeTools`
  排除 `get_job_status`/`get_batch_status`/`get_backtest_job`/`get_latest_diagnosis` 长轮询。

## Unreleased — 会话运行准入（P0）

- **每会话单飞**：`ChatSessionRuns` 原子占位，同会话并发 chat 返回 `BUSY`（POST 409 / SSE error）；
  有未决审批时拒绝新输入，避免两个 run 共享 history/工具状态。
- **运行态**：`GET /api/chat/status` 返回 `busy / admitting / pendingHitl / activeRunId / cancelRequested / occupied / removable`。
- **停止**：`POST /api/chat/stop` 置取消位并 interrupt 执行线程；`AgentRunner` 新增 `CANCELLED` 出口，
  在轮次/工具边界检查，工具预算等待被中断时抛 `CancelledException`。Web 停止按钮改为真正停止服务端运行，TUI 新增 `/stop`。
- **删除保护**：`clearSession` 先占会话再删；运行中或有未决审批返回 409，不再可能与在途 run 竞态。

## Unreleased — 工具审批 v2（HITL）

- **批级挂起**：同一 assistant 回复里存在待批工具时整批零执行，逐张决策齐备后按原顺序
  续跑；每个 call id 都补 tool 消息，消除半批副作用与悬空 tool_call。
- **三态决策**：`approve / reject / skip`（兼容旧 `allow / deny`），支持备注、
  `remember`（会话级逐字参数记忆）与 `modifiedArgs`（批准时修正参数）。
- **会话审批模式**：`ask / auto / readonly`（`/api/chat/approval/mode`、TUI `/mode`）；
  `auto` 不绕过用户 DENY/ASK 规则，也不绕过 `ToolDef.alwaysAsk` 硬闸。
- **硬审批闸**：`delete_research_task`、`backfill_data`、`submit_calibration` 标记
  `alwaysAsk`（不可恢复/重资源，AUTO 与「总是允许」都不能绕过）。
- **TUI（JLine）**：审批改为阻塞式逐卡交互（y/a/s/n/v/q，多卡 Y/A/i/S/N/q），
  新增 `/approvals` 与 `/mode`；Web 审批卡支持批逐张、跳过、记住与原始参数折叠。
- **重启续跑**：完整挂起态（messages/batch/toolTrace/scratchpad 等 + 可持久化运行绑定）
  原子落盘 `sessions/hitl-pending.json`（0600）；重启后按 code 重建数据快照，用户提交
  剩余决策即可直接续跑。超过 8M 字符或旧格式快照降级为元数据恢复。
  TUI `/approvals` 与 Web 刷新会自动恢复未决卡片。
- **审批卡参数编辑**：Web「修改参数」与 TUI 单卡 `e` 可编辑 JSON，批准时提交
  `modifiedArgs`（按键覆盖；置 `null` 清空键）；后端 `mergeArgs` 与审计 `modifiedKeys` 已有链路。
- 执行账本新增 `SKIPPED` 状态，模型不得把用户跳过/拒绝说成工具故障。
- **审计账本**：审批生命周期 append-only JSONL 落 `<dataRoot>/audit/approvals.jsonl`
  （`batch_open` / `decision` / `batch_complete`）；工具参数只存指纹、修正参数只存键名，
  写失败 fail-open。
- 设计说明见 `docs/approval-v2.md`（含 solon-ai / soloncode 对标与取舍）。

## 0.1.11 — 2026-12-07

### 版本升级

- 全模块与前端版本升级到 **0.1.11**（`jeno.toml` / `package.json` / lock / vendor 坐标）。
- 无破坏性 API/配置格式变更。

### 对话内深度回填

- chat 工具面恢复 `backfill_data`（HITL 审批、异步、single-flight、断点续补）与只读
  `get_job_status`；数据维护提示同步更新，触发后可继续对话。

### 0.1.10 变动面审计打磨

- 行业历史评分预加载 asOf 快照，研究/评分统一历史行业；成交时间增加 code@date 缓存；
  空版本库 `completeHistory`、全非法 runId、F6 脚本重复查询等边界修复。
- 工具面计数、提示词轮数、行业库存储说明与估算市值口径同步。
- 后续补丁：回填阶段 `requestedPhases/not_requested`、最新报告覆盖、缺口分类、
  基本面备用域名/最新报告期检查/串行写入（防 SQLite 跨线程事务）、财报按上市日
  计算缺口与分页排序重取、LICO 为空时回退 F10 主指标表；新增批量估值与
  基本面筛选工具；batch_quotes/batch_valuations 参数容错与筛选工具发现关键词；screen_strategy
  动量/AIGU 评分筛选与 AIGU 二次确认；评分日期自动回退/滞后标记；TUI 颜色
  收敛到 TuiTheme（OpenCode 语义色、truecolor/256/NO_COLOR）；回复/工具区
  改用长分割线，移除 agent 字样；工具摘要移到正文后并收紧起始间距；
  TUI 新增多账号列表/切换，pf/chat 自动带当前账号；启动 K 线门槛改为老股票
  1 年、次新股按自身历史 120 根，启动页逐只显示未就绪原因（notReadyReason）；
  对话新增 `tui_command` 只读视图工具；TUI 新增 `/theme opencode|classic`
  主题切换与 `TUI_THEME` 持久化；自选预警增加方向/现价校验、异常目标价/孤儿预警/快照注记提示；旧 alerts.json
  同 code 多目标不再 last-win；账号级独立会话（session 绑定 accountId，
  索引/历史/切换按账号隔离）。

## 0.1.10 — 2026-12-07

### 版本升级

- 全模块与前端版本升级到 **0.1.10**（`jeno.toml` / `package.json` / lock / vendor 坐标）。
- 本版本汇总 0.1.9 之后的审计修复，无破坏性 API/配置格式变更。

### 审计修复（2026-12-05）

- CSRF：路径先按段解码并参考路由模板，堵住 `/%61pi/...` 绕过；GET 也纳入同源校验，
  增加 `Sec-Fetch-Site` 跨站拒绝与 IPv6 Host 解析；补真实 HttpServer 集成测试。
- 附件：`DataUtils.isSafeId` 拒绝 `.` / `..`，附件目录规范化后必须仍在 `attachments/` 内，
  防止 `userId=..` 越界滚动删除 sessions 文件。
- 回填：覆盖守卫查询失败改为 fail-closed；腾讯/hithink/QFQ 全史路径统一守卫；
  QFQ→raw 切换强制先生成全史因子、成功后立即派生周/月线，因子失败不删旧数据。
- 回测：启动校验因子覆盖起点，覆盖不足直接 400；批量复权拒绝 QFQ/HFQ 存量行，
  避免二次复权；`warmPanels` 步进对齐评分日并在失败时回退实时路径。
- 策略默认：`heldDailyScoring` 由插件声明，显式参数才覆盖；标定入口同步。
- 宇宙覆盖度：COVERED 需首末快照覆盖区间且每个交易日有快照；`/api/admin/factor-panel/*`
  接入 AdminAuth。构建链升级 jeno 0.3.7 并重建前端资源/归一化 jar。
- SSRF：web_fetch 本地直连固定 DNS 解析结果（自建固定 IP HTTP 客户端），
  不再把 URL 交给 HttpClient 二次解析；PDF 抽取在写入阶段设 100 万字符上限。
- HITL：`/api/chat/hitl/respond` 强制 `sessionId` 归属校验，TUI 同步回传。
- 批量诊断：失败的 quick/pm-loop 记录不再算“今日已诊”，可正常重跑。
- 研究脚本：统一 legacy/XDG 数据根、ephemeral port 与 FactorPanel 修订号；
  ablation_runner 使用独立 runtime 目录，不碰运行中服务。
- 评分缓存文件名加入数据修订号；前端产物门禁覆盖 index/public/二进制资产；
  发行脚本校验 tag/版本/归一化 jar，安全文档补 XDG 与 GET 防护说明。
- 因子面板跨批复权：batchQuery 用批前最近因子续接，gap 批次首行缺因子不再整只丢失。
- 回测结果新增 `factorCoverage`（expected/covered/缺失样例），逐股因子覆盖不足显式提示。
- 回测容错：新增 `KLineStore.FactorCoverageException`，覆盖缺口可跳过，DB/事务故障
  不再被缓存成空 K 线；K线/指标 API 对覆盖缺口返回 503。
- 策略：接通 `rankByAiguScore` policy；aigu 批量/面板路径同步排除北交所；
  AiguSignalStudy 末端不足完整 horizon 的样本不再冒充 fwd5/10/20。
- 安全：SSRF 守卫补 IPv4-compatible IPv6（`::169.254.x.x` 等），公网字面量仍放行。
- 数据质量：指标工具与面板构建失败显式提示；面板行失败超 10% 记 WARN。
- 策略：aigu/aigu2 交易参数与 TimingPolicy 按 run 读取，标定旋钮不再被注入期快照冻结。
- WebUI：回测页展示逐股因子覆盖不足（covered/expected + 缺失样例）。
- 数据质量：因子覆盖查询同时检查窗口内逐日缺口；kline/factor 分开聚合，避免大库 JOIN 超时。
- 宇宙快照：实时/准实时评分遇超过 7 天的成员快照回退当前索引并 WARN；历史回测仍用历史快照。
- 数据完整性：K 线存量复权口径与请求不一致改为独立 `AdjustmentMismatchException`，
  不再被回测当缺因子跳过；K线/指标 API 返回 409。
- 性能：股票目录增加 code→entry 索引，逐码查询 O(1)。
- 可观测性：K 线刷新返回 0 条时告警并保留本地数据；空 K 线缓存每轮回测重试一次。

### P3 审计复核（PR #151，2026-12-05）

- #21 显式账户 chat 不再复用同日正式诊断报告；无账户 TUI 保持原行为。
- #22 `portfolio_trades` 分存 `research_decision` 与实际 BUY/SELL，旧库自动补列。
- #23 AgentRunner 单轮模型调用按剩余墙钟限时并取消 worker。
- #24 因子覆盖取消 5 日容差，窗口内逐日缺口显式报 PARTIAL。
- #25 实时身份改用当前索引的上市/退市状态，历史 asOf 仍用历史快照；移除固定 7 天阈值。

### P2 审计复核（PR #151，2026-12-05）

- #19 `walk_forward.py` 只在非重叠、连续、全部成功的窗口输出跨窗复合收益；重叠/缺口/失败窗口
  明确返回 `compoundedReturnAcrossWindows=null` 并给出原因，避免重复计算同一交易日行情。
- #15 AgentRunner 在模型返回后复核墙钟，慢模型越界回答不再记作 ANSWERED。
- #17 thesis_save 部分更新继承上一版，省略字段不清空、已结案条目不自动重开。
- #18 工具轨迹保留 `fullResult` 供 ChatBlockStore sidecar，摘要仍截断 200 字。
- #20 诊断记忆归档历史复盘样本；HOLD 不计方向胜负，正收益比例独立统计。

### P1 审计复核（PR #151，2026-12-05）

- #01 多标的比较保留全部代码并走 CHAT，不再收敛成首只股票单票诊断。
- #02 诊断缓存指纹纳入账户、附件正文和图片；带新材料不再回显同日旧报告。
- #03 chat 显式 accountId 贯穿工具面/诊断/持仓/自选，工具面在账户绑定后解析。
- #04 只有成功的 web 工具才标注“已联网核验”。
- #05 审批恢复使用挂起账户，最终答复写回会话历史。
- #06 复盘只取决策日及以前价格，沪深300 改读指数专表，收益百分比归一小数。
- #07 失效条件拒绝财务指标/连续/盘中措辞，并扫描建单以来每日收盘。
- #08 自动预警落回发起诊断的账户。
- #09 成交记录写实际 BUY/SELL，T+1 按当日全量成交核算。
- #10 财报更正保留历史版本，按 asOf 选择当时可见披露。
- #11 回测成交/NAV 使用原始价；送转因子按 Π(1+比例) 连乘。
- #12 Value 参数按 run 读取，标定提交/执行共用同一 ID。
- #13 加仓继承旧 addCount，addMax 不被重置绕过。
- #14 当前 TTM 取最新值，转亏后 PE 不再回退旧正 EPS。
- #16 组合风险按股票汇总批次，拆批不再改变收益/集中度。

### 审计收尾（2026-12-07）

- S1：财报版本回放范围（全局/单股 `replayCoverage`）与结果绑定；单股、冷面板、暖面板
  逐季版本及稳定因子一致性回归；明确迁移前同公告日旧修订不可还原。
- R2：行业分类历史落 `stock_industry_history` 并按 `effective_date` 回放；评分/研究按
  asOf 取历史行业；`ASSET_SCALE` 改为净利润/EPS 估算股本 × 前复权收盘价的估算市值。
- B3：成交流水记录 `fillTime` 与 `fillTimeSource`，有分钟线时取 M1/M5 首根，
  缺失回退 `MODEL_OPEN`；同轮成交时间缓存。
- 面板 `.ok` 标记增加大小/行数/SHA-256；回测结果文件名带运行 ID；结果输出数据访问指标。
- 修复空版本库 `completeHistory` 误报、全非法 run ID 空后缀等边界；工具面与文档计数同步。

## 0.1.9 — 2026-12-04

### 构建来源标记 + 版本升级

- 全模块与前端版本升级到 **0.1.9**（`jeno.toml` / `package.json` / lock / vendor 坐标）。
- `build.sh` 在构建前生成 `free-harness-app/src/main/resources/build-info.properties`
  （version / commit / branch / builtAt / dirty / javaVersion），由 app 的 `BuildInfo` 读取；
  新增 `GET /api/runtime/build-info`。
- 本地直接 `jeno build` 没有生成资源时回退 `dev`，不阻断启动；生成文件已加入 `.gitignore`。
- 构建工具升级 **jeno 0.3.7**（0.3.5 → 0.3.7）；`jeno doctor`、9 模块 build、1569 测试通过。

### 批次 B：前向宇宙快照 + 滚动 OOS 评测

- 新增 `universe_history(trade_date, code, name, is_st)`：启动自举、盘前刷新、收盘采集后
  各写一次（同日覆盖，幂等）。只从部署日起向前积累，不伪造历史。
- 评分/回测读取身份改为 `StockInfoIndex.getIdentity(code, asOf)`：有快照覆盖时按快照名称与
  成员过滤 ST；无覆盖回退当前索引。开盘/收盘评分、批量因子、持仓重算统一走该入口。
- `BacktestResult` 新增 `universeCoverage`（COVERED/PARTIAL/NONE/UNKNOWN + 首末快照 + 说明），
  同步回测与 job 结果 JSON 均可见；`COVERED` 也明确标注候选集仍来自当前索引（退市股缺口待补）。
- 新增 `scripts/walk_forward.py`：把区间切成连续窗口逐段跑固定配置回测，输出每窗 OOS
  收益/回撤/Sharpe/超额与覆盖度，以及滚动复合收益；不进行参数拟合，避免把调参窗当验证窗。

### 策略引擎：aigu / aigu2 收敛为单引擎 + 两个 preset

- 新增 `AiguPolicy`（不可变差异）与 `AiguEngine`（单引擎）；`aigu`/`aigu2` 插件改为
  `AiguPolicy.production` / `AiguPolicy.research` 两个 preset，插件 id 与 `strategyId` 不变。
- `AiguStrategy` / `Aigu2Strategy` 保留为薄适配器（`@Deprecated`），旧测试与外部构造兼容；
  决策逻辑不再有第二份实现。
- 保留旧配置键：`aigu.*` 与 `aigu2.*` 的 ETS/风险预算/否决/弱市档键位继续生效；
  policy 在构造时解析，引擎内不再按策略名读全局属性。
- **行为等价验收**：2025-01-01→2025-03-31，同一数据/配置下，旧实现 vs 新引擎的
  `aigu` 与 `aigu2` 均为 **41 笔订单、逐日持仓、metrics 完全一致**。
- 新增 `scripts/compare_backtests.py`：按 metrics/orders/positions/config 对比两份回测 JSON，
  供后续重构与策略改动做订单级回归。

### 策略研究：消融 runner 与首批负结果（默认不变）

- 新增 `scripts/ablation_runner.py`：独立重启应用跑 policy 变体，复用评分面板，保存
  metrics/orders/attribution。
- 2025Q1 筛查：仓位/排序/止损/止盈/时间止损/置信度过滤均未产生风险调整后 alpha；
  `minBreadth=8/9` 的改善仅来自 2025-03-26 两笔入场，单事件、不晋级。
- 2025-04 放宽 timing/breadth 门控会显著增加交易并亏损；记录见
  `docs/aigu-ablation-2026-12-03.md`。

### 回测：因子面板预热与 OOS 可执行性

- `BacktestRunService` 回测前按评分日预热因子面板，改走 `ensurePanels` 滚动 K 线窗口；
  单日 panel build 从 **~82s 降到 ~0.5s**，544 个评分日预热约 **14min**。
- `FundamentalsStore.loadAllRows()` 一次性装入 `fin_data`，面板按 asOf/lag 内存过滤，
  去掉每股票每日一次 SQL。
- 回看窗口 500→460 天，避开复权因子表起点；单股因子覆盖缺口改为跳过 + WARN，不再终止整轮回测。
- 2022-10–2024-12 OOS：`aigu` / `aigu2` 均 **-2.31% / 2.57% DD / 26 笔**，与历史记录一致；
  详见 `docs/backtest-panel-performance.md`。
- aigu/aigu2 默认尊重插件的 `heldDailyScoring=false`（周度缓存分），评分日 **544→109**，
  Q1/OOS 订单级结果不变；OOS 预热 106s→13s。

### 策略研究：R2/R8 组合级对照

- 新增 `aigu.rules` / `aigu.ruleBonus` / `aigu.scanTopN` 研究开关（默认不变）。
- 2025Q1：R2-only scan500 +1.71% / 0.79% DD / Sharpe 2.19（baseline 1.57% / 6.21% / 0.39）。
- 2022–2024 OOS：R2-only scan200 **+0.11% / 1.24% DD**（baseline -2.31% / 2.57%）；
  scan500 为 -1.00%，扫描深度敏感，暂不晋级。
- 2025H1 右尾验证：baseline +8.80% / 6.82% DD / 90 笔，R2-only +1.71% / 1.63% /
  20 笔、平均仓位 6.9%——R2-only 是低暴露防御变体，错过强趋势右尾，**不晋级**。
- scan200 保留全部规则会放进低质量 R4（Q1 -0.83%），R2/R8 加成不改变入选集合。
- 详见 `docs/aigu-ablation-2026-12-03.md`。

### 发布治理：文档漂移 + SECURITY（2026-12-04）

- `docs/strategy-design.md` 重写为当前五插件 + 单 `AiguEngine`/preset 架构；
  删除 `ScoringProfile definition()`、旧 `fa` CLI、FileChannel 等过时内容。
- `docs/strategy-plugin.md` 更新为五插件、`StrategyProvider` 当前契约、插件 id 精确优先/
  fail-fast；去掉 `fromId` 兜底描述。
- 新增 `SECURITY.md`：本地优先威胁模型、loopback/Admin token、CSRF/HITL、敏感数据、
  私下漏洞报告；AGENTS 插件计数 4→5。
- 版本单源已在前序完成（0.1.8）；**决定暂不加 LICENSE**（private 仓库，默认保留所有权利）。

### 另类数据覆盖审计（2026-12-04）

- 资金流/公告/研报/板块历史均不足：无 moneyflow 表/缓存，`documents` 仅 5 行，
  `research_reports` 0 行，板块/概念只有当前静态标签。
- 唯一有历史覆盖的是 `corporate_events`（57,930 行，分红/送转/配股，仅 ex_date）。
- 结论：B 的资金流/事件/行业扩散暂不可回测；详见 `docs/alt-data-coverage.md`。

### 因子横截面研究（新 alpha 源）

- 新增 `scripts/factor_ic_study.py` / `factor_portfolio_study.py`。
- 2022–2024 rank IC：STABILITY +0.039、DIVIDEND +0.032、CASH_QUALITY +0.024；
  PB -0.088、PRICE52W -0.076、MOMENTUM -0.076、CHIP_PROFIT -0.069。
- top20/top50 等权组合 2022–2024 **-11.22% / 36% DD**，仅略好于抽样基准 -13.78%，
  不构成可交易 alpha；详见 `docs/factor-alpha-research.md`。
- 行业/市值中性 IC：STABILITY +0.040（IR 0.84）、PB -0.094（IR -1.09），IC 不是行业/小市值假象。
- 行业中性 + MA200：2022–2024 top50 +15.96% vs 纯择时 +13.16%；2025 +0.98% vs +1.77%，
  无稳定超额，不接入策略。
- **修正**：`AiguSignalStudy` 早期误用个股 `000906` 当基准；已改 `kline_index/SH000906`，
  “低 timing 投降式反转”结论作废。

### WebUI：整体视觉与体验打磨

- 新增统一设计系统 `src/styles/theme.ts` + 全局语义色变量：深/浅双主题、统一
  表面层级/边框/圆角/字体层级，Naive UI 组件与自定义样式共用同一口径；主题选择持久化。
- 顶栏重构：品牌区、主导航、诊股控制组、右侧工具区分组；数据源健康在主题较多时
  收敛为单个计数徽标，悬停查看明细。
- 概览自选表重新分配列宽，6 位代码/涨跌/PE 不再截断；删除按钮低对比度、悬停变红。
- 对话首轮开场白居中并给出快捷入口；会话改名/导出/清空/删除收进 `···` 菜单。
- 设置、准备页、诊断面板、板块、批量、回测、Agent 统一表面层级与语义色，补齐加载/空态。
- 修复设置页因缺少 `NDialogProvider` 导致整页白屏。
- 修复「数据 ✓」仍调用已合并的 `resolve_data`：改用 `data_status` 的
  `LOCAL_HIT/STALE/MISSING` 判断。
- 准备页 LLM 表单按当前配置回填供应商/网关/fast/deep 模型，修正“已配置但表单全空”；
  保存搜索不再清空正在编辑的 LLM 配置。
- 批量页重复的「问 Agent 解读」按钮去重；行情请求加 20 秒超时、保留旧快照并提供重试。

### 行情：批量报价不再同步拉远端财报

- `/api/quotes/batch` 的 PE-TTM 补齐改为只读本地 `fin_data`（累计 EPS → 单季 → 滚动四季），
  不再逐码同步请求东财 `computeTtmEps`。此前远端超时会把整批报价拖到 20 秒以上，
  首页长期空白 + loading；修复后热请求约 0.2–0.5 秒。
- 去掉 `FundamentalsClient` 中重复的限流 `acquire()`（同一处连续调用两次）。

### 配置：TOML 支持与人工可读的 pretty JSON

- 配置读写收敛到 kernel `ConfigFile`：同目录 `config.toml` 优先，回退 `config.json`；
  两者同时存在时 TOML 生效并告警。JSON 一律 pretty 输出，TOML 按 Freeway 2.0.2
  的 TOML 子集写表/标量（浮点以字符串输出）。
- `AppConfigLoader` / `ConfigBootstrap` 改为读取当前生效的配置格式；嵌套键仍扁平化
  并生成 `UPPER_SNAKE` 别名。
- `/setup` 的 LLM/搜索写入跟随当前格式（TOML 激活时写 TOML），原子写 + 0600。
- 新增 `dist/config.example.toml`。

### 资金面：两融余额与北向成交额

- 新增 `moneyflow` 能力 / 两个只读工具：
  - `get_margin_data`：市场级融资余额、融资净买入、两融余额、融资余额占流通市值比，
    以及最近 N 个交易日历史；给 `code` 时返回个股融资融券明细。数据源为东财
    `RPTA_RZRQ_LSHJ`（市场汇总）/ `RPTA_WEB_RZRQ_GGMX`（个股），交易所 T+1 汇总。
  - `get_northbound`：最近交易日北向成交总额（沪/深分列）与前 N 大活跃股成交额。
    **明确不提供每日净流入**——沪深港交易所自 2024-08-19 起停止披露，工具返回
    `netAvailable=false` 并带口径说明，不用成交额冒充方向。
- 修复 `get_fund_flow` 把停披露后的北向净流入显示为 `0` 的问题：全部为 0 时返回空，
  不再输出误导性的“净流入 0 亿”。
- chat 核心工具面 56 → 58。
- TUI 新增 `/margin [N] [code]`：融资余额/净买入/两融余额、净买入柱状图与余额趋势线；
  `/north [N]`：北向成交额（沪/深分列）与 N 大活跃股成交额柱图，顶部固定标注净流入不可得。
  两个面板都按终端宽度自适应：指标在窄屏拆行、柱宽/趋势线收缩，中文按显示宽度换行，
  收尾标点不落行首；每行独立 SGR reset、不设背景色，深色终端不会跨行串色。

### TUI：工具轨迹默认折叠与视觉收敛

- 工具调用/结果默认折叠：spinner 只显示当前工具与第几次调用，轮末打一行
  `本轮工具调用 N 次：工具 ×次数 · /trace 查看详情`。
- `/trace` 查看上一轮工具调用、结果与耗时；`/trace on|off` 切换之后的实时展开，
  并持久化到当前配置文件（`TUI_TRACE_EXPANDED`，TOML/JSON 均支持）。
- 工具结果对比度 238 → 250，诊断 reasoning 同步提亮；深色背景下不再看不清。
- 配色收敛：标题柔和蓝、inline code 蓝青、粗体重点亮白；表格表头加粗、分隔线降噪；
  回答与摘要之间留白，减少噪点、保留重点。
- 排版自适应：Markdown 表格按终端宽度收缩列宽并折行单元格（竖线保持对齐，CJK 2 列）；
  长回答按显示宽度软换行，列表续行悬挂缩进，代码块不折行。
- 行内 `**粗体**` / `` `code` `` 改为“先解析样式再换行”：粗体/代码跨行时每段重新上色，
  不再出现 `**` 裸露；表格单元格内的粗体同样处理。
- 输入：`Ctrl-J` 换行、`Enter` 发送；多行输入随内容增高，超出终端高度随光标滚动；
  粘贴多行内容保持。

### Setup：供应商向导、模型热加载与真实连通性校验

- 内置 provider 目录：DeepSeek / OpenAI / Moonshot / 智谱 / Qwen / SiliconFlow /
  OpenRouter / 小米 MiMo / Ollama / 自定义兼容端点；新增 `GET /api/setup/providers`。
- TUI `/setup` 升级为向导：选供应商 → Base URL → Key → `/models` 探测/选择 fast/deep
  模型 → 保存 → 真实 chat 请求校验；Web 设置页同步 provider/模型字段。
- 新增 `POST /api/setup/models`：用尚未保存的 baseUrl/key 探测模型列表（key 不落盘）。
- `LLM_FAST_MODEL`/`LLM_DEEP_MODEL`/`LLM_THINKING_MODEL`/`LLM_THINKING_MODE` 改为运行时
  解析并跟随配置文件热加载，换供应商/模型不再需要重启。
- `LLM_THINKING_MODE=auto` 仅对 DeepSeek/MiMo 发送 `thinking` 字段，避免其他兼容网关 400。
- `POST /api/setup/test` 的 LLM 探针改为真实最小 `POST /chat/completions`，按
  401/404/400/429/5xx/超时分类并带回上游错误片段。
- 手工改 `config.toml/config.json` 约 1s 内自动生效（此前必须重启，表现为“key 已换仍 401”）。

## 未发布 — 2026-11-30

### 加固：批次 A（SSRF / 附件 / 端点 / 版本 / 假绿测试）

- **SSRF**：补 `fc00::/7`（ULA）、`2001:db8::/32`、`ff00::/8`（组播）保留段；
  原先文档段被测试显式放行，现改为拒绝。
- **附件**：docx 解压后 `word/document.xml` 上限 20MB（防 zip bomb），PDF 上限 200 页；
  超限返回明确“读取失败”而不是展开。
- **端点鉴权**：`POST /api/scheduler/trigger/*` 与 `POST /api/tools/invoke` 接入现有
  `AdminAuth`——配置 `HARNESS_ADMIN_TOKEN` 后，非 loopback 来源必须带 Bearer。
- **版本单源**：前端 `package.json`/lock 对齐后端 0.1.8；`check-structure.sh` 新增
  前后端/全模块版本一致性检查。
- **假绿测试**：`CorsSnapshotTest` 改从 classpath 读配置；`RoleSpecTest` 从
  `target/classes` 反推源码根，找不到源码根直接失败，不再静默 return。
- **前端产物门禁**：Vite chunk 哈希含环境差异，`diff -r` 会跨平台假红；改为
  `build-info.json` 源码哈希 + 逻辑 chunk 集合校验（`scripts/check-frontend-artifacts.mjs`）。

### 修复/加固：P1（CSRF / HITL / 记忆审批 / 策略身份 / CI）

- **CSRF 同源守卫**：新增 `CsrfFilter`，对 `/api/**` 的 POST/PUT/PATCH/DELETE 校验
  `Origin`/`Referer` 与 `Host` 同源；loopback 允许端口不同（Vite 开发代理），
  `Origin: null` 与跨站来源 403。
- **HITL 原子消费 + 会话归属**：`ChatHitlStore.take` 原子领取，双击/并发恢复只有一次成功；
  `resume` 可带 `sessionId`，不匹配不消费他人挂起单；前端审批卡回传 sessionId。
- **记忆写入需审批**：`memory_write` 不再 autoAllow（会注入后续 system prompt），
  `memory_search` 仍只读免审。
- **策略 id 严格解析**：插件 id 精确优先；未知 id 不再静默回落 VALUE，直接 fail-fast；
  `MultiBacktestService` / `ParameterCalibrationService` 共用同一解析器。
- **评分缓存身份**：缓存文件名加入 `ScoringProfile` 权重指纹；删除无指纹的 legacy 分数迁移
  复用路径（宁可重算，不把旧排名带进新权重）。
- **长尾工具目录尊重 deniedTools**：`tool_invoke` 不能再把被 AgentSpec 排除的工具重新暴露。
- **CI/门禁**：frontend 产物一致性从只比 `index.html` 改为 `diff -r` 整树；
  `check-structure.sh` 加 `set -e`，python/grep 自身失败不再静默判绿。

### 修复：审计 P0（失败缓存 / 分页截断 / 复权混口径 / 回测联网）

- **诊断失败不再冒充完成**：`DiagnosisResult.isFailed()` 识别 `pm_loop:failed`；账本新增
  `status=ok|failed`；`findCached` / `existsToday` / `loadToday` 排除失败条目（失败仍落账供审计，
  但不再锁死当日诊断、批量不再跳过）。
- **腾讯 K 线禁止半截 replace**：分页途中全局熔断、服务端无进展、MAX_PAGES 耗尽均抛
  `PartialFetchException`；回填 replace 前校验取数区间，起点变晚或终点变早一律拒绝，宁缺勿污染。
- **复权口径硬不变量**：缺因子时不再把 raw 当 QFQ 返回；中间缺日按最近已知因子补齐，窗口首段
  缺因子直接失败；存量 QFQ/HFQ 与请求口径不符抛错；批量查询去掉 `COALESCE(factor,1)`，
  改为逐码补齐/整只剔除，避免批量与逐股两条路径口径分叉。
- **回测期禁止联网补数**：新增 `BacktestContext`（进程级，覆盖批量虚拟线程），
  `BacktestEngine.runPipelined` 全程进入离线态；`FactorEngine.compute` 在回测期不再调用
  `FundamentalsRefreshService.ensureFresh`，同一区间回测不再因期间补数而漂移。

### 新增：宏观核心序列（CPI/PPI/PMI/GDP/M2）

- 新增 `macro` 能力 / `get_macro`：东方财富核心宏观序列，市场级数据，不按股票、
  不进 per-code 的 `ensure_data` 路由。
- 序列：`cpi`（同比+环比）、`ppi`（同比）、`pmi`（制造业）、`pmi_nonmanufacturing`、
  `gdp`（累计同比，季度）、`m2`（余额+同比+环比，亿元）。
- 字段映射显式固定（CPI `NATIONAL_SAME`、PPI `BASE_SAME`、PMI `MAKE_INDEX`、
  GDP `SUM_SAME`、M2 `BASIC_CURRENCY*`），避免按中文列名模糊匹配；
  `REPORT_DATE` 月初归一到 `yyyy-MM`，GDP 归一到 `yyyy-Qn`。
- 存储 `macro_series`（PK series+period）+ `macro_fetch`（24h 缓存标记，空结果也写）；
  接口失败时回退本地并标 `degraded`。
- 单测：五类序列字段映射、季度/月度归一、序列查询与全量最新、24h 缓存、失败回退、
  未知序列拒绝。
- chat 核心工具面 55 → 56。

### 新增：巨潮投资者关系纪要与东财研报元数据

- `search_announcements` 增加 `category=ir` 与 `days`：从巨潮披露缓存中筛出
  “投资者关系活动记录/调研/业绩说明会”，输出发布日期与 PDF 原文链接。
- 公告缓存补齐 `publishDate` 字段并新增结构化 `queryRecords`；旧缓存行无发布日期时
  回退抓取日期，文本列表查询保持兼容。
- 新增 `research-reports` 能力 / `search_research_reports`：东方财富个股研报元数据
  （标题、机构、分析师、评级/变动、预测 EPS/PE、PDF 链接）。只存元数据不落全文；
  同代码 24h 缓存，接口失败时回退本地并标注 `degraded`。
- 新增 `research_reports` 表（PK `info_code`，按代码/日期查询）。
- chat 核心工具面 54 → 55。
- 单测：IR 类别过滤/PDF 保留、缓存结构化字段、东财响应解析（含 JSONP 包裹）、
  研报存储幂等/过滤、24h 缓存与失败回退。

### 工具审视 P2：运维视图合并与命名清理

- `get_health` + `get_metrics` → `get_system_status`：一次返回 `{health, metrics}`，
  仍是精简只读视图；两个工具本来回答同一个"系统怎么样"。
- `get_scheduler_status` 并入 `get_system_status` 的 `scheduler` 段：
  `SchedulerStatusAbility` 改为普通服务（不再实现 Ability/暴露独立工具），
  调度状态随系统状态一次取回。
- `get_index_quote` 从 fundamentals 归位 quotes：指数行情属报价域，
  数据源仍走独立的 `IndexKLineStore`（指数/个股命名空间隔离）。
- 命名清理（仅重命名，行为不变）：
  - `get_factors` → `audit_price_factors`（明确是复权因子口径审计，不是因子模型）
  - `get_valuation` → `get_valuation_history`（与 `dcf_valuation` 区分）
  - `compare_stocks` → `compare_diagnoses`（与 `compare_financials` 区分）
- 同步更新 chat 提示词、TUI `/val` 命令、工具描述、文档与测试；chat 核心工具面
  仍为 54（运维工具在长尾，不计入对话面），能力池减少 1 个重复工具。

### 工具审视 P1：自选与价格预警合并

- 价格预警从全局 `alerts.json` 迁入账户库 `account_alerts`（每账户隔离）；
  首次启动自动迁移并改名 `alerts.json.bak-migrated`，保留旧 `triggered` 状态。
- 工具面合并：删除 `list_alerts`/`alert_add`/`alert_remove`；`watchlist_add` 增加
  `alertTarget`/`alertDirection`，`watchlist_set_context` 可设置/清空预警，
  `list_watchlist` 展示预警与是否已触发，`watchlist_remove` 同时移除预警。
- REST `/api/portfolio/alerts` 保留，支持 `account` 参数，后端改读账户库。
- chat 核心工具面 57 → 54。
- 单测：账户级预警 CRUD/触发状态/隔离、旧 JSON 迁移、触发一次不重复、
  工具面只剩 `watchlist_*` 且审批语义不变。

### 工具审视 P1：合并 get/list 视图

- `thesis_get` + `thesis_list` → `thesis_query(code?, status?, limit?)`：给 code 读单只，
  省略则列全部（按状态过滤）。
- `list_backtest_jobs` 并入 `get_backtest_job(id?)`：省略 id 列出最近任务，给 id 查详情。
- `memory_list` 并入 `memory_search(query?, type?, limit?)`：无 query 按类型列出。
- `rename_research_task` + `set_research_task_enabled` → `update_research_task(id, name?, enabled?)`：
  改名与暂停/恢复共用一个可逆配置更新入口，仍然免二次确认。
- chat 核心工具面 59 → 57；能力池减少 4 个重复视图。

### 工具审视 P0：一致性修复 + data_status 合并

- `resolve_data` 并入 `data_status`：传 `code` 时附每类数据的路由建议
  （状态/建议路径/最早日/缺口段），一个入口同时回答"覆盖/缺口/源健康"与"缺了往哪走"；
  能力池减少 1 个重复工具，`DataRouterAbility` 的 `decideAll` 单一真源不变。
- 修 chat 提示词与工具面不一致：`DataIntent` 不再指挥模型调用被 `deniedTools`
  隐藏的 `resolve_data`/`backfill_data`/`get_job_status`，改为 `data_status` +
  `ensure_data`，并明确"深度/全市场回补不在对话工具面内，不要假装已补"。
- 同步修正 `ChatAgent` 中 `refresh_data`/`get_profile` 的过期注释。
- 单测：`DataIntentTest` 改为断言新工具名且不含旧名；`BackfillDataToolTest`
  断言工具面不再暴露 `resolve_data`。

### 新增：长尾工具目录（tool_search / tool_invoke）

- `AgentRunner.Options.withToolDirectory()`：研究型会话可开启长尾目录（chat 已开启）。
  目录按全能力池构建（含未选中的 Ability 与被 `deniedTools` 收窄的工具），
  `tool_search` 按名称/说明/能力"何时用"检索并标注 `direct`（是否已在常驻工具面）。
- `tool_invoke` 只执行审批策略允许自动放行的工具（只读 + owner 覆写）；需要审批的写
  工具被明确拒绝并提示走正常流程——长尾可达不以绕过审批为代价。
- 执行账本记真实工具名（不是管道名），`toolsUsed`/`ToolUse`/SSE 轨迹与直接调用一致；
  守卫 HARD 仍照常终止整轮。
- 单测 `ToolDirectoryTest`：检索命中、间接调用只读工具、拒绝无审批写工具、默认不开启。

### 新增：研究笔记与研究简报

- `ResearchNoteStore`：`$HARNESS_DATA_DIR/notes/notes.jsonl`（append-only，JSONL），
  支持按股票过滤、损坏行跳过。
- `research` 能力新增 `research_note_save` / `research_note_list`（笔记记过程，
  thesis 记论点）。
- 新增 `brief` 能力 / `get_research_brief`：把自选语境、实时涨跌、最近诊断、
  开放 thesis、未来 30 天催化、近期笔记合成一页；行情不可用时降级标注、其余照常输出。
- chat 选中 research + brief，核心工具面净增 10 个（现 50，含默认联网工具；目录工具另计）。
- 单测：笔记账本、能力工具、简报聚合/空自选/指定代码覆盖。

### 新增：自选语境（关注理由 + 触发条件）

- `account_watchlist` 幂等加列 `note` / `trigger_condition`（老账号库自动迁移）。
- `watchlist_add` 支持 `note`/`trigger`；新增 `watchlist_set_context`（可清空）；
  `list_watchlist` 展示语境；UI 整表保存（`watchlistReplace`）保留仍在新集合里的语境。
- 单测：语境写入/读取/更新/整表保存保留/不在自选返回 false。

### 新增：同业财务矩阵

- `compare_financials`（2–5 只）：最新一期营收/净利/同比/毛利率/净利率/ROE/负债率/
  每股经营现金流并排矩阵 + 近 N 期营收同比序列；报告期不一致明确告警。

### 新增：回测收益归因

- `BacktestPortfolio` 记录按代码的已实现盈亏（完整卖出 + 减仓）；回测结果新增
  `BacktestAttribution`（个股已实现/未实现/合计 + 费用 + 净盈亏 + 残差对账）。
- `BacktestResult` 增加 `attribution` 字段与 4 参兼容构造，JSON 输出新增
  `attribution` 一节；文本视图提示残差异常（账本与净值不一致时可信度需复核）。
- 单测：组合已实现账本、归因恒等式/残差告警、空归因。

### 新增：估值建模与事件研究

- `dcf_valuation`（fundamentals）：显式假设的 DCF 计算器——基期 FCF、明确期增速、
  WACC、永续增速、净负债、股本 → 每股价值/股权价值/现价上行空间，附
  WACC×永续增速敏感性表；只计算，不替用户判断假设合理性。
- `event_study`（fundamentals）：公告/财报事件的市场反应——事件日按首个交易日对齐，
  计算窗口内 AAR 与 CAAR（个股日收益 − 基准日收益），窗口数据不足的事件跳过并计数；
  只用本地日线（个股 K 线 + 指数 K 线），不触网。
- 单测：DCF 基准值与非法折现率、事件研究异常收益/累计口径。

### 新增：自定义研究任务（存储 + API + 执行器）

- 独立叠加层 `ResearchScheduleStore`：存 `$HARNESS_DATA_DIR/schedules/research-tasks.json`
  （AtomicWrite），不修改固定 `SchedulerPlan`；执行面固定只选 `brief` 能力。
- 只读任务白名单：当前仅 `brief`（研究简报）；参数按类型校验归一化
  （`codes` ≤20 只 6 位、`days` 1–60、`noteLimit` 0–20）。
- 约束：最多 20 条、名称唯一、`time=HH:mm`、`weekdays=1–7`（默认工作日）；
  每条任务只存结构化参数，不存工具名或自由 prompt。
- API：`GET/POST /api/scheduler/research-tasks`、`PATCH/DELETE .../{id}`。
- 执行器 `ResearchScheduleRunner`：30s tick 内按 CN 墙钟判断"到点 + 星期匹配 +
  今天未跑"，独立单线程执行；提交前落 `lastRunAt`（防重启重跑），进程内
  `researchRunning` 防重入，重启把遗留 `running` 标为 `interrupted`。
- 固定预算：固定工具面（仅 `get_research_brief`）+ 工具 30s 超时 + 正文 5 万字符上限，
  不调用 LLM。
- 结果固定出口：Markdown 报告（`/api/reports/{id}`）+ Webhook（未配置通道则跳过）；
  失败同样推送并落 `lastStatus/lastError`，不静默。
- Agent 工具层（`ResearchScheduleAbility`，chat 选中）：
  `list_research_tasks` / `create_research_task` / `update_research_task` /
  `run_research_task` / `delete_research_task`。
  列表只读自动放行；改名与暂停/恢复（`update_research_task`）本地可逆、免二次确认；
  创建、试跑、删除会改变未来行为或销毁配置，走正常审批。执行中的任务拒绝删除。
- 手动试跑与定时执行共用单飞锁，试跑只写 `lastManualRunAt`、**不写 lastRunAt**，
  不占用当天定时执行机会。
- 单测：归一化/持久化、部分更新、非法输入拒绝、重名/上限、白名单只读、
  到点判定（星期/时刻/当日去重）、成功产物与失败可见、工具层 CRUD/审批边界/并发拒绝。

### 新增：研究报告导出（Markdown）

- `export_research_report`（brief）：把简报/复盘/分析正文落成 Markdown 报告，
  返回 `/api/reports/{id}` 下载地址；属本地低风险写，免二次确认。
- `ReportStore`：`$HARNESS_DATA_DIR/outputs/reports/{id}.md`（id 固定时间戳格式，
  路由层拒绝路径穿越与非时间戳文件名；正文上限 20 万字符）。
- 路由：`GET /api/reports`（最近 50 份）与 `GET /api/reports/{name}`（`text/markdown`）。
- 单测：落盘/列表/路径穿越拒绝/空正文拒绝、导出工具与审批放行。

## 0.1.8 — 2026-11-28

### 新增：calibrated-pressure 诊断预设（2026-11-26）

- `AiguConfig.calibratedPressure()` / `byMode("calibrated-pressure")`：calibrated 的
  规则与过滤**完全不变**，只把抛压图窗口从 0 改为 250，用于诊断时查看上方筹码/
  下方获利/HVN；不产生否决或离场，交易默认仍是 calibrated
- `aigu_diagnose` 增加 `preset=calibrated-pressure`（`calibrated+pressure` 等价别名）
- 单测：过滤/规则与 calibrated 逐字段一致、抛压窗口 250；文档与工具说明同步

### 新增：艾古框架 agent 诊断工具（2026-11-26）

- 新增只读 ability `aigu-framework` / 工具 `aigu_diagnose`：给定代码（可选 `asOf`、
  `preset=calibrated|framework|theory`）返回 AiguAssessment 的完整判定——结论、仓位系数、
  离场信号、基元、最近 HVN、箱体、波浪、触发/否决/黄牌/空头镜像/观察项
- 与策略、BiasHunter 共用同一 `AiguAssessment`，避免诊断另写一套指标；数据不足/读取失败
  明确返回 `degraded=true` 与原因
- 接入 chat 与诊断 agent 模式的能力池；只读免审批
- 单测：预设解析、工具只读、格式化输出；文档 `docs/aigu-framework.md` §十一之二、
  `docs/agent-autonomy-design.md` §2.6

### 实验：Risk-budget 组合风控 + 艾古2 框架原生策略（2026-11-26，均未晋级）

- **risk-budget**（旧 aigu 可选旋钮，默认关闭）：按组合回撤给新仓降档
  （6%/12% → 半仓/四分之一）。2025–2026 只有 11 笔新仓降档，收益
  +52.67%→+41.48%、回撤 9.04%→7.89%、Calmar 2.88→2.65；样本外未触发、与基线逐字节相同。
  降档正好发生在回撤底部，削掉反弹右尾 → **不晋级**
- **aigu2**（新插件，`strategy=aigu2`）：框架原生策略，ETS 排序 + 分段止盈/时间止损，
  可选风险预算与持仓否决离场。迭代结果：纯置信度排序 -4.05%/-0.18%；加回 ETS 后
  -0.87%（含否决离场）→ +52.21%（关闭否决离场、关闭风险预算），与旧基线
  +52.67% 基本持平；样本外 -2.31% 与基线相同。**没有改进，作为研究策略保留，未晋级**
- 修正回测策略 id 解析：插件 id 精确命中优先，避免 `aigu2` 被评分类别名归并成 `aigu`
- 单测：risk-budget 档位、aigu2 配置/ETS/否决白名单、策略 id 解析
- 记录在 `docs/aigu-framework.md` §9.2.6 / §9.2.7

### 实验：日线「出货日」代理的分时校验（Phase B，2026-11-26）

- 新增 `scripts/validate_distribution_proxy.py`：事件组（代理标记）+ 对照组
  （放量未标记）随机抽样，用 m15 分时做真值，统计精确率/漏报率并输出
  `outputs/minute-validation/<ts>/report.md` + `result.json`
- 窗口 2026-09-23 → 11-25，事件组/对照组各 120：事件组精确率 **74.2%**
  （长上影∧收盘低位 **98.7%**，假突破 **30.2%**）；放量对照漏报 **29.2%**
  （35/120，其中 30 天是上影 <0.6 但分时确实冲高回落）
- 边界：腾讯分钟线只有最近约 40 个交易日，不能回归 2025–2026 全窗口；
  检测器规则暂不改，结论与候选校准点写入 `docs/aigu-framework.md` §10 第 6 条

### 新增：分钟线旁路数据（2026-11-26）

- 腾讯 `mkline` 客户端：m1/m5/m15/m30/m60，单次 ≤640 根（m5≈13 日、m15≈40 日），
  与日线共用三入口轮换、`TencentRateLimiter` 与入口冷却台账
- 存储 `$DATA/store/minute/<period>/<code>/<date>.jsonl.gz`：按日原子写、按分钟合并、
  坏文件自愈；不写 SQLite、默认开启（`-Dminute.store.enabled=false` 关闭）
- 接口：`GET /api/minute/{code}`（读，不触网）、`.../coverage`、
  `POST .../fetch`（显式拉取最近窗口，源端不可用返回 502 而非空数据）
- 定位：只用于事后校验（日线出货日代理的误报率）与诊断佐证，不参与回测/评分；
  腾讯无历史分页，历史窗口（2025–2026）分时不可得，只能用最近窗口做前瞻校验
- 单测 19 项：字段顺序（腾讯分钟线为 time,open,**close**,high,low）、周期解析、
  存储合并/损坏自愈/开关、采集结果与失败传播
- 记录在 `docs/data-layer-v3.md` §5.9

### 改进：诊断 BiasHunter 全面接入艾古框架（2026-11-26）

- `BiasHunter` 的量化快照不再手写量价判断：一次 `AiguFramework(framework()).evaluate(bars)`
  产出结论、基元（P/上方筹码/下方获利/量比/RSI/52周位置/ATR）、最近 HVN、箱体、波浪、
  仓位系数与离场信号，以及触发/否决/黄牌/空头镜像/观察项——与策略、评分同源
- 删除诊断侧手写的量价背离、52 周位置、路线图阶段、量能分布（POC/VAH/VAL/HVN）计算，
  消除诊断与交易口径不一致
- 抽成包内纯函数 `BiasHunter.aiguSnapshot(bars)` 并补单测：空数据/不足 60 根/正常序列
  的段落标记，以及「不得回退到手写标题」的守卫
- 记录在 `docs/aigu-framework.md` §12

### 实验：艾古样本外复核（2022-10 → 2024-12，2026-11-26）

- 数据核对：窗口内 K 线 5,072 只（中位 544 根）、`fin_data` 全宇宙（中位 13 期）、
  `factor_daily` 同覆盖——数据已完整，未补采
- 结果（544 个交易日）：calibrated **-2.31%** / 回撤 2.57% / Sharpe -2.26 / 26 笔；
  framework -3.49% / 4.27% / -1.99 / 32 笔；theory **-1.65%** / 6.73% / -1.10 / 47 笔；
  P/抛压权重关闭 -3.67% / 4.43% / -1.93 / 39 笔
- 结论：framework 仍未跑赢 calibrated（与样本内一致，不晋级）；theory 方向与样本内相反但
  样本仅 26–47 笔，不构成证据；P/抛压权重在样本外仍有正贡献，保留默认 +0.04/-0.02
- 记录在 `docs/aigu-framework.md` §9.2.5

### 新增：因子面板自动清理（2026-11-26）

- `FactorPanelStore.cleanup(maxBytes)`：删除旧公式版本目录、当前版本下的旧修订目录、
  超过 `factor.panel.maxBytes`（默认 5GB）的最旧日期文件，以及超过 1 天的 `.tmp-*` 半成品
- 触发：启动异步钩子 `backtest.factor-panel.cleanup` + 每日 `cleanup` 任务
- 安全边界：回测/面板构建/采集运行中直接跳过（不删正在读的文件）；只删文件不改修订号，
  被裁日期下次回测按需重建；`status` 增加 `maxBytes` 便于对照
- 单测：旧版本/旧修订删除、maxBytes 最旧优先裁剪、忙碌跳过、禁用 no-op

### 修复：回测与数据采集/事件同步互斥（2026-11-26）

- `BacktestGuard` 扩展为回测 / 采集共用互斥锁：`beginCollection()` 与 `begin()` 互斥，
  新增 `beginAfterCollection(timeout)` / `beginCollection(timeout)` / 等待辅助
- 采集（`SchedulerModule.collect`）、事件同步、维度预热都先检查回测租约：
  回测在跑时等待其结束（最多 30 分钟），仍占用则本轮跳过并记日志
- 回测提交（单策略 job / 多策略 job / 面板构建）在采集进行中等待采集结束（最多 30 分钟），
  同步 `/api/backtest/run` 等 5 分钟、超时返回 409；不再出现
  `another thread holds an active transaction` 的中途失败
- 单测覆盖互斥、双向等待与超时

### 实验：艾古 Phase 2 弱市抛压黄牌（2026-11-25）

- 新增 `aigu.phase2.overheadCaution`（默认 false）+ `aigu.phase2.weakRegimeMax`(1) /
  `aigu.phase2.weakTimingBelow`(50)：弱市日按"上方抛压仅黄牌"框架评估，强市保持 calibrated
- 新增 `AiguConfig.overheadCaution()` / `withOverheadCaution(...)` 与 `Filters.overheadCautionOnly`
- 结果：regime 实测只有 BULL/BEAR 两态，regime≤1 门控在可交易日从不触发；改用 timing<50 后
  弱日里没有近处上方套牢（黄牌命中 0 次），两种门控回测都与基线**逐字节相同**（sha256 `e6297d08…`）
- 修正：此前按 `day` 日志还原的"2026-04-01 弱建仓日"不成立——该日 timing=30 被门控拦下，
  且 `day` 日志每 50 条记录才打印一次；建仓日口径应为"前一日决策、次日开盘成交"
- 结论：框架信号 + 市况门控在现有策略上没有杠杆；弱市降回撤应改做策略级择时门槛
  （timing<40/50 不建仓或首仓减半），留作下一步实验

### 实验：艾古 Phase 4 弱市持仓风控（2026-11-25）

- 新增 `aigu.regime0.risk`（默认 false）：regime=0 时对持仓收紧移动止盈
  （峰值回撤 `aigu.regime0.trailPct`=5%）+ 提前离场（`timeStopDays`=20、
  `profitFloor`=3%）；不改变入场与选股
- 结果：全窗口仅 **2 次移动止盈、0 次提前离场**；+52.96% vs 基线 +52.67%，
  回撤 9.04%、Sharpe 1.65、成交 254 全部不变
- 参数敏感性扫描（trail 5%→3%→2%、timeStop 20→10→5 天）：收益/回撤/成交**完全不变**，
  触发以跳空/同日组合级止盈为主，时间止损从未命中——规则在现有组合层风控下**结果中性**
- 结论：弱市日多数已空仓或先被组合级 15%/25% 止盈带走，策略级风控无作用对象；
  不晋级默认，参数扫描到此为止

### 实验：艾古 Phase 3 弱择时首仓减半（2026-11-25）

- 新增 `aigu.entry.weakTimingHalfBelow`（默认 0=关闭）：决策日 timing<该值时首仓 ×0.5；
  timing<40 不建仓本来就是现有市况门控
- 结果（阈值 50）：全窗口 **0 次减半命中**，回测与基线**逐字节相同**（sha256 `e6297d08…`）——
  建仓决策日的 timing 全部 ≥50（多数 ≥80）
- 结论：入口侧弱市规则没有杠杆；要降回撤只能改持仓/出场侧（regime=0 的持仓风控）

### 实验：艾古 Phase 1 消融（2026-11-25）

- 新增 `-Daigu.framework.mode=framework-shortmirror`：空头镜像只否决新开仓，不砍持仓
- 新增 `-Daigu.framework.mode=framework-caution`：加速顶/多头耗尽/上方抛压只记黄牌、
  扣置信度，永不硬否决（`Filters.cautionOnly`）
- 新增 `-Daigu.framework.mode=framework-overhead`：只开上方抛压（弱触发硬否决 / 强触发黄牌）
- 结果（2025-01→2026-10，v12 默认权重，基线复跑逐字节一致）：
  - shortmirror：+47.84% vs +52.67%，Sharpe 1.61 vs 1.65，回撤 9.05% vs 9.04%，
    成交 252 vs 254；右尾捕获下降（688485 65,210→45,126）
  - caution：+36.07%，回撤 **6.96%**（-2.08pp），Sharpe 1.46，成交 255；
    收益 -16.6pp，前三大赢家捕获全面下降（116,704→80,525 等）
  - overhead：+46.79%，回撤 **7.94%**（-1.10pp），Sharpe 1.58，成交 254；
    成交数与基线相同，收益/回撤比 5.89（基线 5.83），三项里性价比最好
- 结论：三项都不晋级默认；弱市/风控档优先 overhead，caution 作为更保守档

### 重构：艾古仓位档位单一来源 + ETS 权重可标定（2026-11-25，Phase 0）

- 新增 `EntrySizing`：60/45 阈值与 1.0/0.7/0.5 倍率只此一处；框架 `positionScale` 与
  策略最终仓位档位共用，消除两套 if/else
- ETS 权重可标定：`-Daigu.ets.rankWeight` / `-Daigu.ets.confidenceWeight`（默认 0.4 / 0.6，
  不归一化，每次评估现读）
- **行为不变**：默认路径回测 metrics/records 与改造前逐笔一致（Phase 0 验收）

### 新增：因子面板 Phase 3（2026-11-25）

- 滚动 K 线窗口（`BatchFactorPipeline.ensurePanels`）：首日装载 400 日全市场，之后只补
  `(loadedThrough, date]` 的增量并裁旧数据，129 个评分日的面板构建
  **40.17min → 2.33min（17.2×）**
- 数据修订号（`FactorPanelRevision`，`runtime/factor-panel.revision`）：深补 K 线/财报、
  数据包导入、复权因子重写后自动递增，旧面板整体失效；修订号每次读写现读，**无需重启**；
  新增 `POST /api/admin/factor-panel/invalidate` 手工失效
- 面板观测：`FactorPanelMetrics` 接入 `/api/metrics.factorPanel` 与
  `/api/admin/factor-panel/status.stats`（hits/misses/hitRate/builds/buildMs/buildRows/errors）
- 验收（2025-01→2026-10，129 个评分日）：四策略 metrics 与全部 records 与逐日构建
  **逐笔一致**；129 个面板文件与 r0 **语义一致**；四策略总耗时 46.60min → 9.78min
- **默认开启**：`factor.panel.enabled` 缺省 `true`，`=false` 回旧路径；面板只服务已收盘的
  历史交易日（`asOf < 今天`），当日/未来日期一律实时计算，避免盘中数据固化成旧面板

### 新增：因子面板 Phase 2（2026-11-25）

- 预构建 API：`POST /api/admin/factor-panel/build?from=&to=&lag=90`（异步单飞）、
  `GET .../build/progress`、`GET .../status`（版本/修订/覆盖/占用）
- 多策略编排：`POST /api/backtest/multi?strategies=...&start=&end=&capital=`
  - 先按各策略 `scoreRefreshInterval` 求**评分日期并集**（首日 + 每 interval-1 个交易日），
    一次性 ensurePanel，再逐策略运行
  - 异步 job：`GET /api/backtest/multi/{id}` 返回阶段、面板进度、逐策略耗时/指标/结果文件
  - 面板关闭时明确记录并退化为顺序运行，不假装加速
- 评分权重可运行时覆盖：`aigu.weight.chipProfit` / `aigu.weight.overheadPressure`
  （默认 0.04 / -0.02；改后需让分数缓存失效，否则会读旧分）
- 验收（2025-01→2026-10，129 个评分日）：冷启动 46.60min（面板 40.17min + 四策略 6.42min）；
  四策略单跑逐笔一致；调权（AIGU 0.04→0.05）面板热命中 8.4s、总 6.55min，
  value/momentum/garp 与冷启动一致，AIGU 由 +52.67% 变为 +48.85%

### 新增：因子面板 Phase 1（2026-11-25）

按 `docs/factor-panel-design.md` 落地存储与惰性填充，**默认关闭**（`-Dfactor.panel.enabled=true` 开启），
关闭时行为与性能完全不变。

- `FactorPanelStore`：按日 JSONL.gz，路径带 `公式版本 / lag / 数据修订号`；原子写、损坏回退冷算
- `FactorEngine` 拆分 `computeStable`（K线+财报）与 `applyTransient`（新闻/资金流/板块/领导力）；
  冷算与面板路径共用同一套计算
- `BatchFactorPipeline`：面板命中时跳过批量 K 线加载；未命中时为**全市场**构建面板并落盘；
  门禁快照（liquid/ST/BSE/valueGate/momentumGate）随面板保存
- 单测：round-trip、版本/修订/lag 隔离、损坏回退、关闭时不写盘
- 等价性验收：Q1 2025 回测开/关面板的 metrics 与逐日 NAV 需逐笔一致（见 PR）

### 新增：艾古框架基元进入评分（2026-11-25）

让评分与买卖判定同源，而不是两套口径：

- `Factor.CHIP_PROFIT`：获利盘比例 P×100（与 `AiguPrimitives.profitRatio` 同源）；
  AIGU 权重 **+0.04**——四个截面的 20 日前瞻 IC 均值为正，评分层做小幅强者倾斜
- `Factor.OVERHEAD_PRESSURE`：近距离上方套牢压力×100（20% 价格带内按距离衰减，
  `AiguPrimitives.overheadPressure`）；AIGU 权重 **-0.02**——用近距离带避免与 P 完全共线
- `AiguPrimitives.overheadRatio` 用 O(250) 成本近似、零对象分配；完整 30 桶量能分布
  （HVN 距离/占比）只在框架判定时按候选股计算，避免全市场批量评分被拖垮
- **修复成本口径**：`amount/volume` 的量单位混用——多数源 volume 是"手"（×100股），
  688981 等是"股"；直接用比值会让 77.5% 的K线（amount>0）成本变成 100 倍，
  P 恒为 0、上方套牢恒为 100%。改为用典型价 5 倍上界识别并除以 100，已加单测
- `SCORE_CACHE_VERSION` v7 → v12：因子/权重变更必须隔离旧分数缓存，
  否则回测会一字不差地复用旧权重结果（本次实测踩到）
- JVM 默认堆 2g → 6g（`start.sh/free.sh/systemd unit`）：冷启动批量因子
  （5127 只 × 136 万根K线）在 2g/4g 下会 OOM；6g 实测通过。这是既有峰值问题
  （`BatchFactorPipeline` 每日批量装载全部K线），被评分缓存失效暴露
- 权重 A/B：v12（+0.04/-0.02）21 个月 **+52.67%** vs 基线 +59.82%，
  Sharpe 1.65/1.75，回撤 9.04%/10.76%；v11（-0.08/-0.06）仅 +10.03%，已否决。
  小权重保留，换取评分与判定同源；极端 P 风险仍由规则层处理

### 新增：艾古量化框架（2026-11-25）

把用户提供的原文落到一个分层、可测试、可切换的框架里，作为 free-harness 中艾古判断的
唯一入口。**默认策略行为不变**（calibrated 预设与重构前逐笔等价），修正项以实验模式保留。

- **基元补全**：新增获利盘比例 `P`（换手衰减筹码模型）、抛压地图（上方套牢/下方获利 +
  最近 HVN）、ZigZag 波浪（只数 ≥5% 的摆动）、ATR、价格位置；`AiguContext` 一次算齐
- **规则层**：`AiguRules` 实现 R1-R8 + 空头镜像（放量长阴反包/双顶/多头耗尽）；
  R3/R5/R6/R7 默认只观察，R5 与 R2/R8 共振时加权
- **过滤层**：R1/空头逆击/出货日硬否决；加速赶顶/上方抛压对弱触发硬否决、对强触发降档；
  分时否决的日线代理沿用 `DistributionDayDetector`
- **结论层**：`AiguAssessment` 输出 ENTER/WATCH/AVOID + 置信度 + 仓位档 + 是否离场
- **接线**：`AiguSignalDetector.detect` 委托框架（旧 API 保留）；`AiguStrategy` 用框架
  做广度/入场/否决离场；`BiasHunter` 的量价证据改用框架输出
- **公理修正**：删除"庄的法则"，改为原文五公理（机构=散户、多空同源、获利必回吐、
  买入因想赚钱、看得见的机会就是风险）；文档/注释/诊断 prompt 同步
- **回测 A/B（2025-01~2026-10）**：calibrated +59.82% / framework +36.83% /
  theory -1.50%；R1 修复与风险降档均未跑赢基线，故默认保持 calibrated，
  `-Daigu.framework.mode=framework|theory` 可切换。证据与消融见 docs/aigu-framework.md §9

### 移除：行情库每日备份（2026-11-25）

用户判定每日 `VACUUM INTO` 快照没有价值：行情数据可重新采集，快照占 1.9GB/天、无恢复场景。
彻底移除该能力，而不是加保留策略。

- `SchedulerModule.backupDatabase()` 删除；04:00 `cleanup` 只保留输出清理与记忆过期清理
- `DataLayout.backupsDir()` 删除；启动不再创建 `data/backups/`，旧的 `db/backup` 迁移一并移除
- 文档（AGENTS.md / STORAGE.md / DataLayout 注释）同步删掉备份目录与目录树条目
- 导入数据包前的 `VACUUM INTO` 回滚快照不受影响（那是替换整库时的安全网，写在 `outputs/`）

### 修复：批量评分与采集撞库被拒上万次，评分结果静默残缺（2026-11-23）

事故：新调度器首拍补跑 `batch_score` 时，`data-warmup` 的 stale 采集正持有 K 线写事务，
评分线程对共享 `Database` 的查询被 freeway 跨线程守卫拒绝 **12209 次**；
`UniverseFilter.isLiquid` 与 `FundamentalsStore.queryHistory` 把拒绝吞成"无数据"，
于是整批股票被当成"流动性不足/没财报"静默跳过——四套策略只评出 43/188/64/81 只，
日志却报 "0 failed"。与 #98（factor-sync）同一根因。

- **根因修复（私有池）**：新增 `BatchReadPool`——market.db 的同文件独立连接池
  （WAL + `busy_timeout`，懒建，`data.cache.shutdown` 释放）。`BatchScoreEngine` 的
  K 线/基本面读取全部改走私有池；写路径仍走共享 `DbWriteGate.LOCK`
- **一次查询两用**：评分先取因子窗口 K 线，流动性过滤复用同一批（旧实现每只查两次），
  且把 K 线与基本面预取后直接喂 `FactorEngine.compute(..., bars, fundLines)`，
  因子引擎不再回查共享库
- **被拒可识别 + 可计数**：新增 `DbContention`（识别 freeway 跨线程事务守卫 /
  SQLite busy，进程级计数）；`KLineStore.query` 被拒抛 `DbRejectedException`（不再是
  通用 IllegalStateException）；`FundamentalsStore` 新增严格版 `queryHistoryStrict`
  （宽松版语义不变，但也会计数）
- **收尾日志报真实影响面**：`Scored 81 stocks (0 exceptions, 12209 db-rejected queries,
  42 db-rejected stocks) in 1024ms`；被拒 > 0 时 WARN「评分期间有 N 次查询被数据库事务
  拒绝……结果可能残缺（建议排查并发写入）」
- 测试：私有池在他人事务期间照常读（对照 #98）、跨线程被拒的类型/计数、
  严格/宽松基本面查询、收尾日志格式与 WARN 判据

### 修复：调度器改 30s 墙钟 tick，修「休眠后每日任务整体推迟」（2026-11-23）

事故：14:39 合盖休眠、晚上唤醒后，15:30 的 `data_collect` 实际要到墙钟 20:35 才触发（迟到 5 小时），
当天所有每日任务整体顺延。根因是 `ScheduledThreadPoolExecutor` 的延迟基于 `System.nanoTime()`
（Linux `CLOCK_MONOTONIC`），系统休眠期间不前进。

- `SchedulerModule` 改为单一 tick（`scheduleWithFixedDelay` 30s）+ 每日计划表 `SchedulerPlan`：
  「今天已过点 且 今天还没跑过（按 CN 日期）」即补跑——休眠醒来 / 应用在目标时刻之后启动，
  ≤30 秒内自动补上当天任务
- tick 只判断/提交，任务跑在独立单线程执行器：20 分钟的全市场采集不堵 tick；补跑按时刻顺序
  串行，前一个跑完后下一个立即执行（不并发轰炸、也不丢弃）
- `/api/scheduler/status` 文案改为现场墙钟生成：`ok @15:31 · next 15:30 (明天 · 今天已跑)` /
  `未运行 · next 17:00 (今天待补跑)` / `排队中 · next 20:30 (今天)`，不再回放启动时算出的
  `scheduled in 139 min`
- 手动 trigger 也写 `lastRunAt`：当天不再自动补跑（墙钟判重依赖它）
- 结构化工具 `get_scheduler_status` 增加 `dueNow`（今天已过点、当前 tick 正在补跑）
- 测试/应急开关 `freeway.scheduler.daily.skip`（只在 CI 整容器 smoke 里设置，生产不设；
  否则 smoke 会真跑全市场采集）

### 修复：板块涨幅口径少 100 倍、heat 恒 0、家数取成时间戳（2026-11-23）

板块快照统一存**百分比**（东财 f3 原值，`7.74` = `+7.74%`），不再 /100：

- `SectorCollector.parseConceptList`：`f3` 原样存；`stockCount` 改取 `f104 + f105`
  （上涨+下跌家数）—— 此前取的是 `f124`（行情更新时间戳），缓存里出现过 1795406052 这种"家数"
- `SignalDataClient.parseIndustryRanking`（行业榜，同口径）、`SectorDerivedService`
  （K 线推导板块，由小数收益率 ×100）
- `SectorCache.computeHeat` 按百分比校准为 `min(100, max(0, avgChange * 10 * frequency))`：
  日均 +7.74% 且每日上榜 → 77 分（此前输入是 0.0686，乘 10 后只有 0.7 分，面板热度恒 0）
- 消费方对齐：`SectorRSService` 进 RS 加速度计算前 `/100`（基准指数与 K 线路径是小数，
  不同单位相减会把 RS 信号淹没）；`SectorHeatService` 去掉"多数 >1 才当百分比"的猜测，
  安静行情日（全部 <1%）不再被误判成小数后清零
- 旧缓存（`cache/sectors/*.jsonl`）是小数口径，需清空重采（本次人工重建）

### 删除两个零调用接口 + 修一条负载敏感测试（2026-11-23）

- 删 `GET /api/batch/scores`：与 `/api/batch/recommendations` 职责重叠（后者给最新荐股，
  前者只是按日期查同一批分数），前端从未调用；`BatchDiagnosisService.queryScores` 仍有内部使用，保留
- 删 `GET /api/backtest/calibrate/{id}`：标定提案详情报告，前端只有列表 + 批准/拒绝，详情从未被打开过
- `TencentRateLimiterTest` 的 50ms 阈值在机器跑全市场采集时会假红（实测 164ms）；
  该用例防的是"被冷却睡眠持锁"（真出问题耗时为秒级），阈值放宽到 500ms 并注明判据是量级而非精确计时


### 删除：诊断复盘回放的整套 HTTP 面（2026-11-23）

`/api/backtest/{code}`、`/api/backtest/batch/{market}`、`/api/backtest/batch/{market}/csv`
三个路由，连同 `DiagnosisReplayHandlers`、`DiagnosisReplayService`、`DiagnosisGraph.diagnoseWithDate`
一并删除（策略回测 `/api/backtest/run|latest|jobs|calibrate` 不受影响）。

删的理由不是"零调用"本身，而是**代价与结果不成正比**：`/csv` 会对区间内每一个交易日跑一次完整
诊断 DAG，10 只自选 × 20 个交易日 ≈ 200 次 LLM 调用，实测 20 秒连响应头都拿不到；而输出里的
`decision` 列取的是回放结果里**第一条**的结论（`stats.results().get(0)`），与整段区间的胜率、
收益毫无对应关系，很容易被当成"批量回测结论"。要评估诊断质量，请直接读已存的诊断台账
（`DiagnosisStore`，零 LLM 成本），不要为此重跑历史。完整的历史教训仍留在 `LESSONS.md` 第 28 条。


### 清理：死代码与「写了没接线」的功能残留（2026-11-21）

两路审计一致的死代码直接删除：`ToolRuntime.fetchDetail`（连同 detail 缓存——大结果截断后
原本向模型承诺 `_detail` 分段取回，该通道从未接线，文案已同步去掉）、
`CompareStocksAbility.startAsync`、`ChatSessionStore.ioLastModified`、`AiguSignalDetector.shakeoutDone`、
`HiThinkClient.items/dumpUrl`、`TencentKLineClient.setHostCooldownForTests`、
`DataBackfillService.needBarsFor`、`SourceHealth.normalizeSource/anyAvailable`、
`KLineCacheManager.keysInAccessOrder`、`Position.clearReduced`、`SchedulerState.STRUCT_KEYS`、
`TuiMain.BLUE/GRAY`。

「写了没接线」的功能残留：`AiguSignalDetector.Signals.exhaustionTop`、`FactorParams.TimingParams` 的
`ddUpBands/ddDownBands/volBands`、`FillModel.sameDayClose`、`FundamentalsStore.writeFailureCount`
（连同计数字段）、`CollectSettings` 中八处 `*_KEY` 常量（读取方走 `@Symbol` 字面量，常量是第二份真相）、
`LenientReviewPolicy` 移至测试源（仅 `PmLoopDiagnosisTest` 使用）。

`DiagnosisResult` 的 19 参兼容构造**保留**：`DiagnosisGraph:375` 仍在用（审计记录的
「DiagnosisGraph 用 20 参」与实际不符），删除需同步改该调用点。

### 更正：东财封禁粒度是单接口签名级（2026-11-21）

上一轮「数据源探查矫正」把东财封禁写成「push2/push2his 同一套 WAF、IP 级封禁 20+ 小时」，
与 2026-11-21 本机 curl 实测不符。同日 11:00 CST 又测到第二处被封接口，最终口径：

- 阻断粒度是**单接口签名级**（host + path + 查询参数）——同一 host、同一路径，换参数即可一封一通：
  - 已实测被封：`push2his .../api/qt/stock/kline/get`（日线；换 secid、换 lmt/beg-end 均复现，
    curl exit 56）；`push2[delay] .../api/qt/clist/get?fs=m:90+t:2`（行业板块；间隔 4 秒连试
    3 次全复现）。
  - 已实测正常：`trends2/get`、`fflow/daykline/get`（push2his/push2 上）、同路径概念板块
    `clist/get?fs=m:90+t:3`、`datacenter-web`、`searchapi`。
- 所以**不是 IP 级、不是 host 级、不是子域级、不是「push2 家族」级**；任何整域熔断都会误伤。
  正确形态是「按 op 记台账 + 只封具体 op」，即现状。
- **不改控制流**：`collect.eastmoney.banWindowMs`（6h→12h→24h）保留且仍正确——它按
  `(source, op)` 分槽，只作用在被记录为失败的那个 op；生产门禁仍只挂 `eastmoney|kline_day`。
  **不要**给其它 push2 接口或子域加共享熔断。
- 子域拆分（`eastmoney` / `eastmoney-datacenter` / `eastmoney-news`）保留，理由改为
  「三处域名/接口独立可达」的实测事实（原「不同 WAF」的表述不再使用）。
- 参考项目记录的「IP 级 20+ 小时」是另一种更重的封禁态（历史记录），不是本机当前状态；
  长窗口顺延同时覆盖两者，窗口数值不变。
- 文档 §5.6 / §5.8、`SourceHealth` / `EastmoneyKLineClient` / `CollectSettings` 注释同步改写；
  `EastmoneyBanWindowTest` 补「kline 封禁不影响同 source 其它 op」断言（纯单测）。

### 数据源探查与矫正：腾讯三入口 + 东财长封禁窗口 + 子域分离（2026-11-21）

- **腾讯 K 线三入口轮换**（参考 a-stock-data §1.2）：`web.ifzq.gtimg.cn` /
  `proxy.finance.qq.com/ifzqgtimg` / `ifzq.gtimg.cn`，每入口失败（501/坏 JSON/空对象）
  只冷却该入口 120s 再换下一个，三者都不可用才抛错；入口 501 视为 WAF 限流而**非 IP 封禁**，
  不再升级全局熔断（旧实现会把可用入口一起判死）。日志打印「入口切换 + 实际命中 host」，
  健康台账仍记 `tencent`。2026-11-21 本机实测：入口 1 返回 501 风控页，入口 2/3 正常。
- **`qfq` 响应键回落**：从未除权的标的只返回 `day`（实测 688981）——`fetchQfq` 现在回落到
  `day` 取数（复权价=原始价）；但 `qfqday` **存在且为空**时不拿 `day` 顶，避免把原始价标成复权价。
- **东财封禁窗口**：`collect.eastmoney.banWindowMs`（默认 6h，钳 1min–24h）。参考项目实测
  push2/push2his 被封是 IP 级、持续 20+ 小时；旧版所有源共用 5 分钟窗口，每 5 分钟重探可能延长封禁。
  窗口到期后首探仍失败 → 6h→12h→24h 指数顺延；探测成功回到 6h。其它源仍 5 分钟。
- **东财子域分离登记**：`eastmoney`（push2/push2his）、`eastmoney-datacenter`（datacenter-web，
  财报/事件）、`eastmoney-news`（searchapi/so）三套 WAF 分别记健康，一个子域被封不判死其它；
  `FundamentalsClient` 已改记 `eastmoney-datacenter`。
  实测：2026-11-21 push2his 连接被重置期间，datacenter-web 与 push2 报价均 200。
- **文档**：`docs/data-layer-v3.md` 新增 §5.8「数据源事实表」（端点/限流/单位/深度/封禁/降级），
  §5.6 补分源恢复窗口与子域拆分；`docs/configuration.md` 补 `collect.eastmoney.banWindowMs`。
- **核对（未改代码）**：腾讯科创板 688/689 量=股、其余=手，与 `Sources.TENCENT` 的 `CANONICAL`
  一致；腾讯 K 线无成交额 → `AmountUnit.NONE` + `mergeAmounts` 只保留库内旧额，不会覆盖成 0；
  北交所腾讯（仅最新 1 根）/TickFlow 均不支持，东财 secid `0.920xxx` 理论支持但因
  2026-11-21 push2his 封禁无法实测，客户端暂继续拒绝。

### 第三梯队·第二、三档：自检三件 + 画像/批量报价（2026-11-21）

- `get_health`（整体 up/degraded/down + 检查项，截断 20 条；本地检查，不做实时新闻请求）、
  `get_metrics`（uptime/诊断错误率/缓存命中/最慢接口 top3；无样本时 errorRate=null，标注无 p50/p95）、
  `get_factors`（因子版本/覆盖区间/缺口/事件数，解释价格口径）、
  `get_profile`（只读；无画像提示去 /profile，不触发 guidance）、
  `batch_quotes`（2–20 只紧凑报价 + 三件套）
- 新能力组 `ops-status` 注册进 chat SPEC；`ChatAgent` 绑定 `userId` 供画像读取；
  「## 工具选择」补系统状态/批量报价两行

### 第三梯队·第一档：数据维护三件套（2026-11-21）

- `rebuild_periods`（异步、纯本地派生、single-flight）+ `get_rebuild_progress`
  （running/done/total/failed）；免审批但写审计日志
- `sync_events`（按 code；hithink 未配置时明确报错，`synced=0` 说明门控原因）+ `audit_events`
  （只读；事件法 vs 比值法对照，长列表截断 20 条 + 总数）；对外接口本就按 code，无市场级批量
- 三件套进 data-router 能力组（chat SPEC 已含）；系统提示「## 工具选择」补一行（重建周月线/事件异常）

### TickFlow 作为第三个深度源（2026-11-21）

- `TickFlowClient`：key 优先读配置（config.json `TICKFLOW_API_KEY`，SymbolSource）→ env → sysprop，
  任何日志不输出 key；深源取数 count=2000 → 截断/坏包重试 3 次（500ms）→ 降级 1500 → 仍失败抛错；
  UNAUTHORIZED 明确报错（不当作无数据）；解析响应自带的 `amount`（元）与 `volume`（手）；
  **请求必须显式 `adjust=none`**（默认 forward 是前复权，会把 qfq 价写进 NONE 库）
- `KLineSourceRouter` 增加 `tickflow`（能力：最近 2000 根≈2019-01-18 起），优先级
  tencent→eastmoney→tickflow；`collect.backfill.source` 可强制某一路（验收/运维）
- 口径：`SourceSpec.TICKFLOW` = LOTS/YUAN/raw，688 由 BarNormalizer ×100；切源过 AnchorValidator，
  失败记 source_rejected；窗口早于 TickFlow 起点时**只写可用段、不推进水位线**（不冒充已覆盖）
- 健康台账 source=tickflow/op=kline_day；已知坑：项目默认 UA 的 Java 客户端被 Cloudflare
  卡 body（curl 正常）→ 专用简洁 UA + 整个交换 30s 墙钟超时

### 两个结构性问题：水位线差一日 + 网络错误被当无数据（2026-11-21）

- 水位线判定加"一个交易日"容差：target 非交易日（元旦/周末/长假起点）且覆盖点为其后首个交易日
  → 视为已覆盖；`seedValue` 同规则。历史水位线里的 2019-01-02 不改写即可识别
  （实测：旧规则 已覆盖 109 只 → 新规则 2997 只 / 待探针 2531）
- `TradingCalendar` 补入 2019–2021 休市日（按 kline_daily 全市场交易日实测反推）
- 网络/解析错误不再伪装"源端无此段"：腾讯分页任一页失败、东财 rc≠0/缺 data/非 JSON 均抛错；
  只有"请求成功且 0 根"才 markSegmentMissing；异常不推进水位线

### 两个卡死 bug：自动续跑不执行 + 源健康不恢复（2026-11-21）

- 自动续跑改为单监督线程循环（幂等/可重入）：重复暂停只更新 `pausedUntil`，resume 期间再暂停
  不会被丢；异常 ERROR 留痕并 60s 重试；`pausedUntil` 随 progress.json 落盘，进程重启后
  处于 paused 且已到期 → 启动自动续跑一次（修复"承诺 46s 后续跑、3 小时零动作"）
- `SourceHealth.available()` 增加 5 分钟恢复窗口（连续失败 ≥3 且未超窗才不可用），
  超窗自动可重探；每源保留最近 3 条错误文本并在 `/api/data/sources` 暴露 `lastErrors`
- 双源不可用改抛 `NoSourceAvailableException`：立即暂停并说明原因，不再冒充限流进退避循环
  （消除"冷却 0s 却报限流退避"）

### 因子同步私有池隔离：修跨线程事务拒绝（2026-11-20）

- 缺陷（TUI 部署实测）：K 线入库事务活跃期间，`factor-sync-*` 虚拟线程对共享
  `Database` 的读/写被 freeway 跨线程守卫拒绝（双向互拒：主线程 KLineStore 查询
  也被 factor-sync 事务拒），单实例每次启动采集刷 ERROR，数据靠 raw 兜底自愈
- 修复：`AdjustmentFactorSyncService` 的全部 DB 面（factorStore 读写 / klineStore
  raw 读 / eventStore 读）改走<b>私有连接池</b>——同文件独立 `Database`（freeway
  报错信息即推荐此路），懒建、`close()` 由 `data.cache.shutdown` hook 释放；
  写闸门仍经共享静态 `DbWriteGate.LOCK` 跨池串行
- spawn 点透传 rawBars：调用方刚写库的 raw 序列直接复用，因子线程免读共享库
- `AdjustmentFactorSyncIsolationTest` 钉住：共享池持事务时私有池读写不拒 +
  反例控制（同形态走共享池仍被守卫拒——证明测试真能抓住旧缺陷）

### 夜间 live 集（R4 残留 #5 收口）

- 新增 `.github/workflows/live-release.yml`（原名 nightly-live.yml）：跑 `@Tag("live")`
  全集（真实行情源/子进程），**报数不门禁**（continue-on-error），surefire
  产物留 14 天。定位：数据源行为漂移（CDN 拦截/限流窗口）早发现；runner 出口
  IP 与本机不同，单次失败先看报告再判断（连续多日失败才是信号）
### 补数进度可见性：探针阶段实时进度（2026-11-20）

- `BackfillProgress` 新增 `stage`（seeding/probing/windows/done）、`probesDone/probesTotal`、
  `windowIndex/windowTotal`；`get_backfill_progress` 与 HTTP 进度直接返回
- 探针每处理完一只 `probesDone++`，落盘按每 20 只或每 10 秒节流（不逐只写 progress.json；
  水位线仍逐只持久化，崩溃最多丢 20 只展示进度）
- `completed` 语义不变（只在窗口收尾更新），配合 `stage` 消除"停在 1/5533 像卡死"的误读

### 数据源规范化层：SourceSpec + BarNormalizer + golden sample（2026-11-20）

- canonical 实测口径（真库只读反推）：NONE / 元 / 价格 2 位 / **非688=手、688=股**（历史既定，
  已知欠账不迁移）；判定单点 `Canonical.volumeUnitFor(code)`
- `SourceSpec` 契约 + 各 client `spec()`：tencent/sina=CANONICAL、eastmoney=LOTS（688 由
  normalizer ×100 换股）、baidu/hithink=UNKNOWN（拒绝入市，宁缺勿错）
- `BarNormalizer` 入市闸门：价>0、high/low 关系、volume≥0、amount/(股×价) ±15%（amount=0
  只校价量）、同批日期去重；不通过丢弃并计 `normalizerRejected`（进度工具/HTTP 暴露）
- 写库统一走 `KLineIngestService.ingestNormalized`（深补窗口/探针/东财/QFQ/采集）；hithink
  深补因口径未知改为拒绝入市并继续其它兜底
- golden sample 测试：腾讯/新浪/东财/百度解析 + 688 换算 + 量错 100 倍必拒

### 切源粘性：连续限流后本任务改用东财（2026-11-20）

- 本任务内记录腾讯限流：连续 2 次（或封控等级 ≥2）→ `preferEastmoneyUntil = now + 30min`
  （`collect.backfill.tencentRetryAfterMs`，默认 1800000，钳 60s–2h）
- `tencentUsable()` 在粘性期内即使冷却结束也为 false（修"冷却→重试→再封"循环）；
  到期允许一次腾讯试探：成功恢复主源并清标志，失败按 2× 顺延（封顶 2h）
- 日志 `[deep] 腾讯连续限流，本任务 30 分钟内改用东财` / `腾讯试探成功，恢复为主源`；
  进度新增 `sourceSticky`

### 探针路径修复：不再被腾讯封控闸门挡住（2026-11-20）

- `probeListedLate` 删掉 `tencentBlocked` 前置判断（腾讯被封时探针永远走不到东财，
  实测全量 12:39 连续退避）；探针与窗口统一由 `fetchDeepBars` 选源
- "空页=限流"只对**实际走腾讯**成立：东财空页是真实的「源端无此段」，正常播覆盖

### 深补降速/分片 + 东财深度备源（2026-11-20）

- 新增 `collect.backfill.*`：`intervalMs`（默认 2000，钳 500–10000，窗口+探针共用）、
  `chunkSize`（默认 1000，片间休息）、`chunkRestMs`（默认 300000，分段可取消）、
  `nightOnly`（默认 false；仅 22:00–07:00 推进，白天 pausedUntil 到下一个 22:00）
- 新增 `EastmoneyKLineClient`（push2his，深源）：**fqt=0 raw**（fqt=1 是前复权，与库内 NONE 差分红缩放）、
  量纲实测=手/元；走 `EmRateLimiter` + `SourceHealth(eastmoney/kline_day)`
- 新增 `KLineSourceRouter`：腾讯可用→腾讯；冷却/禁用→东财；两者都不可用→按既有退避等待；
  能力声明 tencent/eastmoney 全史、sina ~500、hithink ~420（浅源不兜底深补）
- 切源日志 + 进度 `source` 字段；切到东财后 `AnchorValidator` 重叠区校验，不过 → `source_rejected`
  （跳过该码、不推进水位线）；北交所暂不支持东财
- 降速阈值从固定 1000ms 改为按配置 ×2（上限 10000ms）

### 限流等待改指数退避（2026-11-20）

- 等待取**实际剩余冷却原值**（不再封顶 180s）+ 0–20% 抖动；实测旧版每 180s 在封控期重试一次，
  把腾讯冷却从 30s 抬到 308s
- 同一任务内连续限流按 1×→2×→4×… 倍增（封顶 30 分钟），日志 `[deep] 限流退避 Lv.N：等待 Ns`
- 退避 3 次仍被限流 → 任务转 `paused`，`pausedUntil` = now + 下一档退避，后台定时器到点自动续跑
  （不再永久占用工作线程死磕）
- 限流期间**不发任何腾讯请求**（含探针）：`isBlocked()` 为真时直接睡，不"先打一发再说"
- 冷却等待改**分段睡眠**（每 1s 检查 `cancelled`）：`DELETE /api/data/backfill` 立即生效，
  phase 置 `cancelled`、`running=false`（旧版取消后仍会等完整段冷却）

### 全量补数撞限流：等待续跑而不是暂停退出（2026-11-20）

- 限流单独归类（`RateLimitedException`）**不计失败**：不累加连续失败、不进 `phase.errors`；
  按 `TencentRateLimiter.remainingCooldownMs()` 等待（单次封顶 180s + 抖动）后重试同一窗口，
  不跳过代码、不推进水位线
- 自适应降速：连续 3 次限流后本任务内 200ms → 1000ms/请求（`[deep] 降速至 1000ms/请求（限流）`）
- 限流期间的空页不再被误判成「源端无此段」（QFQ 全史回填与上市前探针同规则）
- 暂停（真失败连续 10 次）记录 `pausedUntil`（now+10min）并由后台虚拟线程到点自动
  `resumeDeep()` 续跑；`get_backfill_progress` 暴露 `pausedUntil`

### 批量诊断模式归一修复（2026-11-20）

- `batch_analyze` 不再走 `PipelineContract.normalizeMode`（它只认 light，其余一律归 full——
  传 `quick` 会静默变成最贵的 DAG）。改为自身白名单 `quick|light|full`（缺省 light），
  非法值明确报错并列出可选值；`quick` 原样透传给 `DiagnosisRunService`（其在 DAG 分派前路由到 PM loop，约 light 的 1/5 token）
- 跳过口径对齐：light/full 看今日**正式诊断**、quick 看今日 **pm-loop** 条目（否则 quick 批次次次重跑），
  返回里加 `skipScope: formal|quick` 说明口径；`total == skippedToday + wouldRunCount` 保持
- 工具描述写明三种模式的成本差异与默认 light

### 意图路由修复：批量分析不再被推荐流程吞掉（2026-11-20）

- 新增 `BatchIntent`（纯函数，与 `DataIntent` 同风格）：`批量分析|批量诊断|全部自选|自选股都|
  逐个分析|批量跑|全部分析一遍` 命中即走 agent 工具循环；判定在 `STOCK_RECOMMENDATION` **之前**，
  避免「把自选股批量分析一下，给点建议」被推荐词截胡后回「您还没有设置投资画像」而从不调用
  `batch_analyze`
- 命中时系统提示追加「批量分析（本轮用户意图）」段：直接调 `batch_analyze`（异步）、说明
  `skippedToday`/`wouldRunCount`、进度用 `get_batch_status`；旧推荐路径（"推荐几只股票"）不变
- 同类修复：新增 `WatchlistIntent`——含「自选」且无明确推荐词（推荐/买什么/选股建议/值得买）
  的说法（"帮我把自选股列出来"/"从自选里删掉 600519"）不再被「选股」截胡进推荐流程，
  改走 agent 循环（`list_watchlist`/`watchlist_add`/`watchlist_remove`）；"推荐几只自选股"
  仍归推荐。批量分析说法不触发自选提示（两条指引不打架）

### T2 补修：调度状态字段错位 + 批量跳过口径（2026-11-20）

- `get_scheduler_status` 首个"任务"是 `lastRunAt`（lastStatus 塞了整段 JSON）：旧状态文件把根上的
  `lastRunAt` 当任务名写进了 `status` 段。`SchedulerState.loadState` 载入时跳过结构键与 JSON 段（自愈，
  下次落盘即干净），工具侧再做一次结构键/JSON 值过滤（双保险）
- `batch_analyze` 的 `skippedToday` 恒为 0：原因是 `existsToday` 的**风格严格匹配**——600519 今日的
  正式诊断落的是 momentum，而账户风格是 value，判为"今天没诊过"。跳过判定改为"今日已有任意风格的
  正式诊断"（`loadRecent` FORMAL，pm-loop 仍排除）；执行风格改为账户风格（与 `/api/analysis/batch` 一致）
- 新增 `-Ddiagnosis.batch.dryRun=true`：批量分析只统计（total/skippedToday/wouldRun）不发起，
  验收与排障不得靠"真跑一批"验证跳过口径
- `batch_analyze` 的 `wouldRun` 与合计对齐：`total` 改为**自选总数**（= `skippedToday` +
  `wouldRunCount`），`wouldRun` 超过 20 只时显式截断（`truncated:true` + 完整 `wouldRunCount`）
- 未知任务名不再污染调度状态：`SchedulerState.KNOWN_TASKS` 为白名单（与 `runTask` switch 对应），
  载入时丢弃计划表外的名字，工具输出只列白名单；`/api/scheduler/trigger/{name}` 对未知名返回 400
  （此前会 202 并把 `manual-error: Unknown task` 写成任务状态）

### 任务 T2：第二梯队四个 agent 工具（2026-11-20）

- 第二梯队 agent 工具：`get_pulse`（行情+最近诊断，只读）、`get_scheduler_status`（调度状态精简视图）、`get_diagnosis_trend`（历史走势：首次/维持/转向 + 变化点 + 置信度差，只读不触发诊断）、`batch_analyze` + `get_batch_status`（自选批量诊断，异步立即返回、默认跳过今日、同市场防重入）。
- `get_scheduler_status` 的 `nextRunAt` 按 SchedulerModule 的每日计划表推算（四个任务时间不再散落）；
  `SchedulerState` 增 `isRunning(name)` 只读观察，供工具报告「正在执行」

### 任务 B：剩余数据工具补齐三件套 + 回答必须说明来源（2026-11-20）

- `search_news` / `get_fund_flow` / `search_stock` 补齐 `source / asOf / degraded(+degradedReason)`：
  新闻 7 天阈值、资金流 2 天阈值（源端通常滞后 1 天）、本地索引无日期概念但如实标注；
  空结果同样标降级（新闻「无新闻结果」、资金流「无资金流数据」、检索「本地股票索引无匹配」）
- `FundFlowData` 增加 `date`（东财 klines 首列），供 asOf 使用
- chat 系统提示末尾追加常驻段 **「## 数据口径（回答必须说明）」**：带 source/asOf/degraded 的工具
  结果必须在回答里说明来源、截至日期、是否降级及原因；追加在末尾以保持前缀逐字节稳定
- `get_source_health` 描述补「回答里若引用了降级数据，先用这个工具确认当前各源状态再解释」

### 数据源三件套补修：停牌 asOf / screen 原因 / 腾讯禁用开关（2026-11-20）

- **停牌股 asOf**：成交量为 0 且成交额为 0 时改用本地 `kline_daily` 最后交易日
  （002717 实测：`asOf=2026-10-12 degraded=true（数据落后 39 天）`；此前恒为当天）
- **`screen_stocks`** 补 `degradedReason`：「实时快照为空，使用本地最近收盘（日期）」
- **新开关 `collect.tencent.disabled`**（默认 false）：打开后报价/ K 线跳过腾讯
  （单码→新浪、批量→本地兜底），且不记腾讯健康样本；实测 `get_quote` →
  `source=sina degraded=true（服务源不是首选（首选是 tencent））`
- 冷却可验证：限流器本就启动时从 `runtime/tencent_rate_limit.json` 恢复；写一个冷却态后重启
  实测 `/api/data/sources` → `tencent/quote available=false cooldownMs=597011`

### 数据源健康台账 + 工具返回 source/asOf/degraded（2026-11-20）

- 新增 `market.health.SourceHealth`：每 (source, op) 滚动窗口 50 次的成功率 / p50 / p95 /
  连续失败 / 最近成功失败时间；`available()` = 连续失败 < 3 且不在限流冷却（复用
  `TencentRateLimiter.remainingCooldownMs()`，不另造）
- 埋点：腾讯 K 线（day/qfq/index）、新浪 K 线、`QuoteService`（单码/批量/新浪兜底）、
  东财基本面、搜索链每个后端（空结果也记失败）
- `GET /api/data/sources`（admin 读）+ agent 只读工具 `get_source_health`（data-router），
  工具描述要求回答里说明数据来源与是否降级
- 新增纯函数 `SourceMeta.of(serving, preferred, asOf, now, cooldown)`：四类降级原因；
  已接入 `get_quote` / `get_indicator` / `screen_stocks` / `compare_stocks`
  （返回 `source / asOf / degraded(+degradedReason)`）
- 文档：`docs/data-layer-v3.md` 新增 §5.6

### screen_stocks 本地兜底 + 工具选择引导（2026-11-20）

- 真机实测：腾讯限流时 `screen_stocks` 返回 `scanned=0`；模型还会跳过专用工具
  （"茅台 vs 美的" 被拆成 8 次 get_quote/get_valuation/get_indicator）
- **本地兜底**：实时快照为空 → 用 `kline_daily` 最近 30 个交易日（两条 SQL，走主键索引，
  不逐股扫全历史）自算 MA5/MA10/MA20 金叉，返回 `source:"local"` + `asOf`，
  文本注明「实时行情不可用，基于本地最近收盘（YYYY-MM-DD）」；local 结果缓存 30s
- **工具选择引导**：chat 系统提示新增「## 工具选择（优先用专用工具）」段——多股对比→
  `compare_stocks`、情绪→`get_sentiment`、全市场筛选→`screen_stocks`、补数进度→
  `get_backfill_progress`，并明确"不要自己拼 get_quote/get_valuation/get_indicator"；
  四个工具的描述开头也加了同样的触发语
- 新增 `KLineStore.recentDailyCloses/latestTwoCloses/latestTradeDate`

### 第一梯队四个 agent 工具（2026-11-20）

- **`screen_stocks`**（新 `ScreenAbility`）：全市场筛选，全市场快照**进程内缓存 60s**、
  返回截断到 `limit`（默认 10、上限 20），原始 5500 条快照不进工具返回
- **`get_sentiment`**（新 `PortfolioSentimentAbility`，diagnosis 侧）：自选情绪统计
  （偏多/偏空/中性 + `missingDiag`），基于已有诊断、不触发新诊断
- **`compare_stocks`**（新 `CompareStocksAbility`，app/diagnosis）：只读多股对比
  （最近一次诊断 + 现取行情/估值），缺诊断进 `missing`；`fresh:true` 因 ToolDef.readOnly
  是静态的改为返回「逐只调 run_diagnosis」指引（同样异步不等待）
- **`get_backfill_progress`**（`DataRouterAbility`）：补数进度，去掉 doneCodes/errors 明细，
  新增 `DataBackfillService.pausedReason()`（深补暂停 / 限流冷却）
- 顺带修 `QuoteService.snapshotBatch` 原地 `replaceAll` 在不可变 Map 上抛 UOE；
  `DeepSeedTest` 在 @BeforeEach 重置限流器（本机 persist 冷却态会让探针用例假失败）
- `docs/agent-autonomy-design.md` §2.6 工具表补四行

### run_diagnosis 改异步优先（2026-11-20）

- 真机实测：light 诊断 >180s（质量门之后还有 LLM 调用），同步等待把整轮对话卡死
- **默认异步**：发起后立即返回 `{state:"running", code, name, mode, startedAt, hint}`（实测 18ms）；
  新增 `waitSeconds`（0–60，默认 0）做可选短等，命中返回精简结果、未命中返回 running
- 删掉 180/300s 同步长超时路径
- `get_latest_diagnosis`：该代码有在途诊断时返回 `{state:"running", startedAt, elapsedMs}`，
  不再误报「未诊断过」
- **完成通知**：`DiagnosisEventFeed`（环形缓冲 + SSE 广播）+ `GET /api/diagnosis/events?after=<seq>`；
  TUI 在每轮输入前拉增量并打印「✓ 600519 诊断完成（BUY · 82%）— 输入"600519诊断结果"查看」
- 防重入（在途守卫）与防递归（仅 chat SPEC）不变；诊断管线本身未改
- `DiagnosisInFlight` 从 app 模块移到 diagnosis 模块（`get_latest_diagnosis` 也要读在途状态）

### agent 可主动发起诊断 `run_diagnosis`（2026-11-20）

- 此前 agent 只有 `get_latest_diagnosis`（读缓存）与 `ask_analyst`（诊断内追问），
  **没有发起新诊断的工具**——用户说「诊断一下茅台」，agent 只能答"没有这个能力"
- 新增 `run_diagnosis`（`{code?, name?, depth?: quick|light|full}`，默认 light）：
  只给名称时用 `StockInfoIndex.search` 解析（多候选列出、无命中文案给下一步）；
  执行走 `DiagnosisRunService`（与 `/diag` 同一条链路：指纹→缓存→在途守卫→分派→落账）
- 同步等待 + 精简返回（决策/置信度/仓位/摘要≤300 字/关键因素/失效条件 + `report_url`），
  完整报告不入工具返回；超时 light 180s / full 300s → 「已转入后台，稍后用
  get_latest_diagnosis」；同码在飞 → 「进行中」，不重复触发
- **防递归**：只登记在 chat 的 `AgentSpec`；PM 编排与 analyst 工具面无此能力
  （`ChatSpecTest` / `PmLoopSpecTest` 钉住）
- `docs/agent-autonomy-design.md` §2.6 补工具面一览

### `free.sh` 陈旧端口导致「120s 未就绪」假超时（2026-11-19）

- 现象：后端 1.2s 就启动成功并在新端口上健康，`free.sh` 却等满 120s 报「未就绪」，TUI 从未启动
- 根因：`BASE` 先从 `runtime/http.port` 读到**上一个实例**的端口；拉起新实例后循环里
  `if [ -z "$BASE" ]` 永不成立，再也没重读新端口，于是一直 curl 那个死端口
- 修复：拉起前清掉陈旧端口文件；非 `--url` 显式指定时**每轮重读**；进程若提前退出立刻打日志尾巴并失败，
  不再空等 120s

### TUI 不再静默闪退 + 横向进度条（2026-11-19）

- **不再闪退**：`main` 整体 try/catch——任何未捕获异常打印一行可读诊断
  （`TERM` / `System.console()` / 终端宽高）并把完整栈写入 `logs/tui-error.log`
  （终端不可用 exit 2，其余 exit 1）
- **终端构建回退**：`system(true)` 失败 → dumb（`system(false)`）；再失败 → 可操作提示
  （建议 `TERM=xterm-256color` / 改 WebUI）后 exit 2，绝不糊裸栈
- **后端不可达不再直接退出**：横向进度条「等待后端就绪」按秒重试（上限 180s，
  `-Dharness.tui.waitBackendMs` 可调），到点打印警告（含日志路径）后照样进命令行
- **横向进度条** `hbar(percent,width)`：`[████░░] 45%`，宽度钳 20–48 格按终端宽度自适应；
  百分比与 WebUI 同口径（`phases.phases` 各阶段 completed/total 汇总）
- **`/setup` 原地刷新**：一行 `采集进度 [██░░] 38% · 已就绪 4/10 只`（`
` + 清行，不滚屏），
  `failed` 整行红并保留错误文案；轮询连续失败 3 次才放弃
- **启动档位**（只用后端 `/api/boot/status`）：A 就绪 → `✓ 数据就绪` 直接 prompt；
  B 可用未就绪（LLM 已配置 + 自选至少 1 只 klineReady）→ 一行进度条 + `/setup` 提示；
  C 不可用 → 一行进度条 + 阻塞原因（LLM 未配置 / 自选无可用数据 / 基准指数缺失）+ 进 prompt
- **一个已知取舍**：C 档没有做「模态准备视图」。JLine 3.26 里模态视图必须用
  `terminal.reader()` 独占输入通道，实测会让随后的 prompt 收不到任何输入（`/quit` 无效），
  而 `LineReader` 在该版本没有带超时的 `readLine` 重载。改为「一行状态 + 直接进 prompt」，
  准备流程与实时进度走 `/setup`

### 深补引擎按库中已有数据播种水位线（2026-11-19）

- **问题**（用户机实测）：库里有 2019-12 起全市场数据，`since=2023-01-01` 的后台深补仍把
  5533 只全部重拉，40 秒后撞腾讯限流暂停——纯浪费，还挤掉了真正需要补的部分
- **修复**：进入窗口循环前用库中已有覆盖播种水位线（`seedValue`：已有最早日 ≤ since → 播到
  since；晚于 since → 只播到它自己，更老窗口仍要补；无数据 → 全补）。只为尚未覆盖的代码播种
  （幂等，不破坏续跑）。播种后 `待补 0` → **一个请求都不发**，任务直接 done
- 日志：`[deep] 播种：已覆盖 N 只（库中已有），待补 M 只`；每码一次 `earliestDate`，
  5533 只实测 ~190ms，不做全表扫描
- **覆盖缺口阈值调宽**：`max(5, 1%)` → `max(20, 5%)`（停牌/上市首日/退市前差异属正常，
  旧口径把大批正常股票报成缺口）；缺口条目补 `expected` / `actual` / `ratio`
- **覆盖 API 体积**：向后兼容的 `missing` / `codes` 列表加 50 条上限 + `truncated`
  （全市场曾是 569KB）
- **阶段暂停联动**：kline 因连续失败暂停后，本轮不再进入 fundamentals
  （`[deep] 上一阶段已暂停，本轮不再继续（可续跑）`），下次按水位线续跑

### `HARNESS_ADMIN_TOKEN` 裸环境变量解析（安全语义修复，2026-11-19）

- 问题：`AdminAuth` 只从 `SymbolSource`（`AppConfigLoader` 合并配置，只认 `FREEWAY_*` 前缀 env）
  取 token，按文档 `export HARNESS_ADMIN_TOKEN=xxx` 的人实际拿到 null token → `require` 退化成
  no-op 放行，**看起来配了保护其实没有**
- 修复：`AdminAuth.resolveToken` —— `SymbolSource` 有值优先，为空时回落 `ConfigBootstrap.resolve`
  的完整级联（sysprop → `FREEWAY_sysprop` → env → `FREEWAY_env` → `config.json`），
  裸 env / `-D` / config.json 三种注入方式都生效
- 实测（`-Dfreeway.http.server.host=0.0.0.0`，从非 loopback 访问）：三种注入方式下
  无 token 均 401、带 `Bearer` 均 200、loopback 无 token 仍 200
- `AdminAuthTest` +4（SymbolSource 优先 / 回落 sysprop / 回落 config.json / 三处都没有 → no-op）

### 缺口检测 + 覆盖 API + agent 工具（2026-11-19）

- 新增 `CoverageService`：`GET /api/data/coverage?market=CN[&code=]` 与 agent 工具
  `market_coverage` 的共同真源，返回 `{universe, kline, fundamentals, news, fundflow,
  announcements}`；原有落后清单（`asOf`/`missing`/`codes`）保留向后兼容
- **缺口判定**：日线按交易日历推算应有根数 vs 账本 `bars`，差 > `max(5, 1%)` 判缺口；
  全市场只报「疑似缺口：应有 N 根，实有 M 根」，单码查询才逐段定位
  （`gaps.segments[{from,to}]`）。基本面按连续季报判缺季
- **只读账本、不逐股扫全表**：日线走 `data_coverage`，基本面走单条 `GROUP BY`；
  缺口清单前 20 条 + 总数，响应保持 KB 级
- **新闻/资金流/公告**：只报「实际能到 XXXX-XX」（源端滚动窗口），抽样上限 500 个文件、
  超出标 `truncated`，不假装成功
- 新增 agent 工具 `market_coverage`（只读）与 `backfill_data`（`{code|all, phases, since}`，
  异步启动深补）；`backfill_data` 的 `since` 早于 `collect.kline.earliest` → 明确报错，
  放宽到默认窗口以外写审计日志；`resolve_data` 每 topic 行补「最早日 + 缺口段」
- 新增测试 `CoverageServiceTest`（11：阈值/逐段合并与切分/周末不计/前缀和/季度折算/报告形状）
  与 `BackfillDataToolTest`（7：code 或 all 必填 / 地板拒绝 / 日期格式 / 服务不可用 / 工具清单）

### 倒序深补：窗口外层 + 水位线 + 断点续补（2026-11-19）

- **语义**：数据必须连续——一只股票从最新往回连续覆盖到边界，全市场共享同一条水位线，
  绝不跳过中间段去补更老的段，中断能续补
- 新增 `BackfillWindow`：单窗 = 源端单段上限 640 根（`TencentKLineClient.PAGE_SIZE` 转 public），
  按交易日历折算自然日边界，从近到远切到 `since`；相邻窗口无缝无叠，日历缺失时按 5/7 折算兜底
- 新增 `BackfillWatermark`：per (topic, code) 记「已连续覆盖到的最早日期」，落
  `runtime/backfill/deep-<since>.json`；同 sinceDate 续跑、换 sinceDate 新任务；
  源端无此段（停牌/退市）推进水位线但记 `exceptions`
- `DataBackfillService` 深补路径（`sinceDate != null`）改为**窗口外层 / 代码内层**：
  先把最近窗口在全市场跑一遍再进更老窗口；只拉 `kline_daily` + `fundamentals`，
  周/月线改由 `/api/data/periods/rebuild` 派生（旧链路逐只拉纯属浪费）
- 深补续跑不再被通用 phase 重置清空 doneCodes（同 sinceDate = 续跑，水位线与进度都要活下来）
- QFQ 存量代码不走分窗（`ingestRaw` 切换会先删三周期，逐窗写会截断历史），一次性全史回填
- 新增测试 `BackfillWindowTest`（8：近→远 / 无缝无叠 / 满窗精确 / 不足一窗 / 闰年 / 地板 / 日历缺失）
  与 `BackfillWatermarkTest`（7：只前推 / 含端点 / topic 隔离 / 源端无此段留档 / 落盘续跑 / 坏文件 / taskId）

### 采集窗口统一「3 年 · 年初对齐」+ 跳过准备页仍准备 + 限流重试（2026-11-19）

- **统一窗口** `collect.historyYears`（默认 3，钳 1–10）：起点 = `LocalDate.of(今年-N, 1, 1)`，
  **年初对齐**——年内任一天启动都得到同一起点（「今天减 N 年」会让覆盖判定随日期漂移）。
  两处深度采集共用：准备页快速模式（原默认 1 年）、后台全量（原默认 5 年）；
  **调度器启动自愈不参与**（只补新鲜度，套窗口会在升级后把全市场重拉一遍）
- **优先级**：显式 `since`/`sinceYears` > boot.json 已持久化的 `sinceDate`（同任务续跑不改口径）> 默认
- **数据地板** `collect.kline.earliest`（默认 2015-01-01，原 `DataCollector` 写死 2019-12-01）：
  请求早于地板**明确拒绝**（`/api/data/backfill?since=` → 400 + 地板文案，agent 工具同口径），
  不静默钳制；配置由 `CollectSettingsApplier` 启动钩子灌入静态口径 `CollectSettings`
- **P2-A 跳过准备页仍会准备**：新增 `POST /api/boot/defer`（WebUI「返回主界面」、TUI 离开准备页
  / Ctrl-C 时调用）。后端 `bootstrap.background.delaySeconds`（默认 90s）后仍未就绪 → 自动快速采集
  （自选为空用预置 10 只），完成后接力后台全量；延迟内手动「开始准备」→ 本次 defer 作废
  （令牌 + 同锁复核，避免与用户手动开始抢跑）
- **P2-B 基准指数重试按真实冷却**：`TencentRateLimiter.remainingCooldownMs()` 暴露剩余冷却，
  重试等它（封顶 150s）而不是固定 2s/4s；**0 根不再算成功**（旧日志把空响记成 ok，出现
  「8335 bars collected (5 ok, 0 failed)」的误导），失败信息带剩余冷却秒数
- 新增单测：`CollectSettingsTest`（年初对齐 / 跨年边界 / 钳制 / 地板文案）、`BootstrapServiceTest`
  +6（默认窗口 / 配置跟随 / 地板拒绝 / defer 作废与触发 / 冷却等待封顶）、
  `BackgroundBackfillServiceTest` +4（深度跟随统一窗口 / 显式覆盖 / 年初对齐 / 续跑保留）；
  `SetupView.spec` +2（离开准备页 defer、已就绪不 defer）

### 数据落点定稿 + 首启状态机两个卡死 bug（2026-11-19）

- **app 数据落点按「有库的一方赢」**（`DataLayout.resolveAppDataDir`）：`HARNESS_APP_DIR`
  显式设置 → 部署态安装目录 `data/market.db` → 部署态用户池 `$HARNESS_DATA_DIR/data`
  → 首启（两处都无库）安装目录可写则自包含、否则用户池；开发态恒用户池。
  回归了 9ee2f2d9「部署态恒用 install」——首次 `dist/` 发布后 dev 机上会出现两份库
  （dev 的 1.9GB 池与新安装目录各一份），release 应该加入已建好的池
- **选中目录必须可写**：建目录 + 写探针文件实测（root 下 `Files.isWritable` 不可信），
  不可写直接启动失败，错误信息含路径 / POSIX 属主 / `chown` 与 `HARNESS_APP_DIR` 两条出路
- **P3-A 安装目录推导**：jar 父目录名为 `bin` → 用其父目录；jar 直接在安装根 → jar 所在目录
- **`boot.json` 记 `appDataDir`**：与本次解析不一致（换安装目录 / 改 `HARNESS_APP_DIR`）视为
  首启，`stage` 打回 `pending` 重新自举
- **`/api/boot/status` 加 `layout: {appDataDir, source}`**，banner 加 `source=`
  （`override|install|home-pool|first-run-install|first-run-home`）
- **P1-A 失败后再无恢复路径**：`BootstrapService.status()` 观察即就绪原先只认 `pending`，
  `failed` / `collecting` 残档即使数据补齐也永远停在原阶段（后台补数也不启动）。
  现在无论原阶段，一律落盘 `ready`、清 `error`、幂等 `schedule()`
- **P1-B 后台补数残档卡死**：上个进程在 `running` / `scheduled` 中途被杀，重启后旧实现
  直接 return，后台全量补数永远不再启动。现在以进程内 `scheduled` 标志为真源判定无活线程
  → 重置 `pending` 重新调度（保留 `backgroundSinceDate`，断点续跑口径不变）
- **P3-B pid 文件带数据目录**：`free.sh` / `start.sh` 写两行（pid + `data_dir=`），
  `--stop` / `stop.sh` 校验不匹配则拒绝并打印记录值，不误停别的实例；`stop.sh` 与
  `start.sh` 统一按 `HARNESS_DATA_DIR` 优先解析（原 `stop.sh` 不认该变量，找不到 pid 文件）
- **P3-B 补修：全局最近启动指针**——只看 `<DATA_DIR>/runtime/app.pid` 拦不住换 env 的
  `--stop`：env 不同则路径不同，它会去读默认位置那个实例的 pid 文件并把它停掉（tester 实测）。
  启动时额外写固定位置的 `~/.free-harness/runtime/last-launch`（`pid` / `data_dir` /
  `port_file`）。停止时：**显式**设 `HARNESS_DATA_DIR` → 以它为准（指针指向别处只提示一行，不拦，
  否则显式停止会被莫名挡掉）；走**默认**路径 → 指针指向别处就一个进程都不停并提示该带哪个
  `HARNESS_DATA_DIR` 重跑；目标目录无实例记录而指针指向别处同样拒绝。停成功且指针指向本次实例时一并删除

### 首启修复：快速模式不再被全量任务锁死（2026-11-19）

- 根因：全新库启动时 `FirstBootInitializer` 与 `SchedulerModule` 启动自愈会占住**单飞**的
  `DataBackfillService`（全市场 5579 只 × 全阶段），`POST /api/boot/start` 恒返回 409，
  准备页「开始准备 / 检查并补数据」永远开始不了（release jar + 全新数据目录实测复现）
- `FirstRunGate`：`boot.json` 非 `ready` 时，首次自举 / 启动自愈 / warmup 全市场 K 线补齐全部让路；
  基准指数（5 只）照常采，就绪判定要用
- `BootstrapService.start`：未 ready 时抢占正在跑的自动回填（`cancel()` + 等 idle ≤60s）；
  已 ready 后的手动全量回填仍按原语义 409，不打断用户任务
- 快速模式自带基准指数采集（3 次退避重试）：失败提示「基准指数采集失败（数据源限流）」，
  缺 LLM Key 时优先提示补 Key
- 观察即落盘：数据本齐但从未点过快采的老库，首次 `status()` 写 `boot.json stage=ready`，
  避免每次启动重跑 seed，并让后台全量补数真正启动
- `/api/boot/status` 进度精简：**200KB → 2KB**（去 `doneCodes`/`errors` 明细，`total` 归一到 ≥ completed）
- 新增单测：`FirstRunGate` ×2、首启让路 ×1、进度精简 ×2

### 发行目录（dist/，2026-11-19）

- `dist/` 兼作发行目录与构建输出：脚本/配置/README 入库，只忽略 `bin/free-harness.jar`、
  `logs/`、`*.tar.gz`、`*.zip`
- `scripts/build-frontend.sh` 第 5 步直接落 `dist/bin/free-harness.jar`，构建完即可
  `dist/bin/free.sh`（TUI）/ `dist/bin/free.sh web`（WebUI）运行
- 移除 `free-harness-app/release/`；`assembly/release.xml` 改从 `dist/` 取脚本与文档
  （bin 只收 `*.sh`/`*.service`，jar 仍来自 target，不重复打包）
- **部署态自包含**：首启公共数据落在 `<install>/data`（`dist/bin` → `dist/data`）。
  `DataLayout` 改为按启动方式定死——部署 jar 恒用 jar 所在 `bin/` 的父目录下的 `data/`，
  不再探测「`$HARNESS_DATA_DIR/data` 已有 market.db 就加入」；此前 release 会静默并入
  用户池（本机即 1.9GB 开发池），安装目录永远不生成 `data/`。开发态仍落
  `$HARNESS_DATA_DIR/data`，`HARNESS_APP_DIR` 强制覆盖不变；`scripts/harness_layout.py`
  同步（脚本恒住仓库内 = 开发态）

### LLM 密钥入口（/setup，2026-11-19）

- `LlmCredentials`：key/baseUrl 单一持有者；`HttpLlmClient` / `LlmReadiness` 每请求读取，保存即热生效（无需重启）
- `GET/POST /api/setup/llm`：只回显脱敏 key；校验（非空/长度/URL scheme）；合并写回 `config.json`
  （原子写、权限 600）；写入口仅 loopback 或 `HARNESS_ADMIN_TOKEN`（`requireStrict`）
- WebUI `/setup`：密码输入 + 可选网关地址，保存后状态立即刷新
- TUI `/setup`：缺 Key 时 JLine 掩码输入，同一接口保存
- 新增后端 12 条 / 前端 3 条测试

### 首启引导后端（docs/first-run.md）

- `BootstrapService`：状态机 pending → collecting → ready/failed；快速模式复用
  `DataBackfillService.backfill(phases, codes, sinceDate)`（自选股 × 1 年，断点续跑）
- 状态持久化 `~/.free-harness/runtime/boot.json`（容忍缺失/损坏，AtomicWrite）
- 三个端点：`GET /api/boot/status`（聚合阶段/逐股就绪/门禁/回填进度）、
  `POST /api/boot/start`（可传 codes / sinceYears）、`POST /api/boot/skip-stock/{code}`
- 预置自选 10 只，首次启动幂等 seed；`bootstrap.defaultWatchlist` 可覆盖
- 就绪判定：LLM 已配置 + 股票索引 + 自选（日线 1 年 ≥120 根、基本面 ≥2 个年度）+ 基准指数
- 后台全量补数 `BackgroundBackfillService`：延迟 90s 启动、用户活动让路
  （`DataBackfillService.Gate`）、sinceDate 持久化续跑；`bootstrap.background.*` 可配
- `UserActivitySignal`：`ensure_data` / `request_collection` 打点，后台批量自动让路
- 全量 736 用例（新增 4 条配置 / 关闭语义测试）
- 前端 `/setup` 准备页：LLM 提示 / 自选增删 / 逐股就绪与跳过 / 总进度；就绪自动进主界面
- 全局状态条 `BootStatusBar`：首启未完成常驻提示 + 后台补数进度，可展开详情
- 启动门禁：`/api/boot/status` 未就绪跳转 `/setup`（接口不可达 fail-open）
- 前端 65 用例（新增 boot store / SetupView / BootStatusBar 三个 spec）
- TUI `/setup`：幂等首启检查——已就绪不动；缺数据触发快速补采并轮询进度
  （`formatSetupProgress` 纯函数 3 条测试）
- 前端 /setup 增加「检查并补数据」按钮，与 TUI 同语义（就绪不动 / 采集中只观察 / 缺数据再启动）
- 全局状态条始终提供进入 `/setup` 的链接（已就绪时显示「查看准备页」；只跳转，不直接补数）
- /setup 增加「← 返回」链接（返回目标保留来源页 `?from=`，按 route `meta.title` / `meta.icon`
  高亮来源页名称与图标，图标悬停显示页面名；键盘可达：Tab 聚焦、Enter 返回、focus-visible 描边、
  `aria-label=返回<来源页>页面`（图标 aria-hidden，读屏只念一次）、role=link + tabindex=0 兜底、
  点击/Enter 160ms 按下反馈（WebUI 以鼠标为主，键盘交互以 TUI 为准）；
  未就绪时作为显式逃生口，刷新重新判定）
- 后端 739 用例 / 前端 68 用例全绿

## 0.1.7 — 2026-11-19

### 前端单测起步（审计 2026-11-19 R4 · P3-1）

- 引入 vitest 5 + `@vitest/coverage-v8`（与 vite 8 兼容），新增 `npm test` / `npm run test:coverage`
- 44 条用例（9 个文件）覆盖最关键的纯逻辑与组件：
  - 纯逻辑：诊断视图归一与 SSE 解析（`diagnosisFormat`）、统一 api 客户端错误语义、
    工具面 `abilityId` 映射、诊断阶段顺序契约、diagnosis store 的实时/历史归一与 scope 查询
  - 组件渲染（@vue/test-utils + jsdom）：`DiagnosisPanel`（决策/置信度/仓位/降级/错误态）、
    `NApprovalCard`（批准/拒绝/失败恢复）、`NToolTrace`（展开后条目与 null 参数隐藏）、
    `SectorPanel`（数据行/空态）
- CI frontend job 增加 `npm test`
- 覆盖：utils / api / constants / NApprovalCard / NToolTrace 行覆盖 100%，SectorPanel 89%，
  DiagnosisPanel 42%；纳入全部组件与 store 后整体 17%（未测的 ChatPanel 等为 0）

### 前端组件测试补全（ChatPanel / AppHeader）

- `ChatPanel`：历史恢复 / 空历史欢迎语 / 发送 → SSE 流式增量 / 工具轨迹卡 / 停止等待
- `AppHeader`：品牌与账户渲染、健康点 ok/fail 映射、通知栈、主题切换、诊股前置 LLM 健康检查
- **顺带修掉真实 bug**：SSE 回调修改的是 push 进数组前的原始对象，Vue 响应式追踪不到，
  流式增量与工具轨迹卡不会实时渲染（改为 `reactive()` 创建 assistant 消息）
- 54 用例；整体行覆盖 42.19%（components/chat 38%、layout 79%）
- 前端产物已重新构建并同步 `free-harness-app/src/main/resources/frontend/`

### 管理端点鉴权（审计 2026-11-19 R4 · A16）

- 启动断言：HTTP 绑定 host 非 loopback 时打 WARN；未配 token 时明确提示管理端点已对局域网开放
- 新增 `HARNESS_ADMIN_TOKEN`：非 loopback 来源访问 `/api/admin/**`（DataPack 导入导出）与
  MCP 管理端点（`reload` / `servers` 增删）必须带 `Authorization: Bearer`；
  loopback 来源免 token——本机 Web UI 不受影响
- 默认绑定仍为 loopback（freeway `HttpServerConfig.DEFAULT_HOST`），单机零配置行为不变
- `AdminAuthTest` 钉住判定逻辑：loopback 分类 / Bearer 解析 / 启动告警文案

### S3 通知/执行器边界（审计 2026-11-19 S3-1/S3-2/S3-3，b5a56901 + 本条统一记档）

- **FlowDriver 执行器 → AppModule**（执行基础设施归 app 层）：容器拥有的 IoC singleton
  `FlowExecutor`（MDC 传播 + stop 生命周期，无静态引用、多容器隔离）；
  FlowDriver@default 全容器只允许一个贡献者（FlowDriverWiringTest 钉死）。
  注意：da86725a 曾记"留 market 与内置 seed 冲突"——该结论系实验误诊（忘删旧贡献点），
  已被复核推翻，51548917 起以本条为准。
- **通知三层归位**：NotificationEvent 驻 `market.notification`（低层事件契约）；
  WebhookClient 驻 `infra.notification`（发送基础设施）；market/diagnosis 只发布事件
  （SourceDegraded/InvalidationTriggered/HeartbeatSummary 三新事件）；
  webhook 文本映射单源 `NotificationFormatter`（无 default 的 sealed 穷举 switch）。
  da86725a 曾记"通知驻 market"——同日复核后按依赖方向重新归位，以本条为准。
- **S3-3 已落地 free-harness-kernel**：DataLayout/AtomicWrite 迁第 0 层共享内核
  （纯 JDK 零依赖，kernel ← agent ← market ← infra ← … 依赖链最底端）。
  da86725a 曾记"维持不迁（全仓 churn）"——同日评估后落地，51548917 起以本条为准。
  唯一残留候选：DataUtils/HttpClientFacade（引用面 64/29 文件，语义混载，单独评估）。
### CI 门禁覆盖迁移（审计 2026-11-19 P1-b）

门禁从「48 个类的人工白名单」改为「全量 − live」：

- 8 个网络/子进程用例贴 `@Tag("live")`（5 个行情/新闻客户端测试 + 2 个 `*LiveTest` +
  MCP python3 子进程测试），CI 用 `-DexcludedGroups=live` 执行其余全部测试
- 覆盖从 48 类 / 270 用例提升到 128 类 / 715 用例；strategy / backtest 量化内核
  （FactorEngine、BacktestEngine、ValueV2 等）首次进入 PR 门禁
- 删除 `MDCTest`——只有 `main()`、无断言的演示类，此前被 surefire 静默跳过
- 新增规则：触网或启动子进程的测试必须贴 `@Tag("live")`，否则会进门禁并在 CI 触网失败

验证：`TZ=UTC mvn test -DexcludedGroups=live` 8 模块 715 用例全绿，live 用例确认未执行。

## 0.1.6 — 2026-11-19

### CI 门禁落地（.github/workflows/ci.yml）

仓库此前无任何 CI。新增三 job 门禁，把前两轮审计反复强调的"发布就绪度"变成可执行检查：

1. **structure**（秒级，不需编译）— `scripts/check-structure.sh`：
   package=目录 / 测试类名=文件名 / infra 不依赖 market 业务子包 / market 不反向依赖 infra /
   文档无旧类名 / 业务日期无本地时区 / 不 import freeway internal（检查项以脚本为准）
2. **backend** — `mvn install -DskipTests` + **hermetic 测试集**（类清单集中在 `ci.yml`）：
   明确排除 `*LiveTest`、`McpToolsServiceTest`（启 python3 子进程）、
   真实行情源客户端测试——CI 不触网、不依赖外部进程
3. **frontend** — `vue-tsc` + `eslint`(0 error) + `vite build` +
   **dist↔resources 哈希一致**（上一轮 P0-1"仓库产物≠源码"的守门检查）

前置条件已核实：freeway 2.0.0 可从 Maven Central 解析（`_remote.repositories` 标记
`>central=`），CI 无需先本地 install 框架。

完整 `mvn test` 仍不进 PR 门禁（含大量 live API 用例，会打真实行情源）。

R4 审阅修正（2026-11-19）：`-Dtest` 清单中的 `KLineAdjustConsistencyTest` 早已改名为
`KlineAdjustConsistencyTest`，类名失配导致该回归被静默跳过；现已改正，并把
`failIfNoSpecifiedTests` 翻为 `true`——今后类名不符会让对应模块直接失败而不是绿着漏跑。


### 第二轮审计修复（AUDIT-2026-11-18-R2：A1–A16 全部落地）

16 项声明逐一核实**全部属实**（含 2 处判据修正，见下），按 P1→P2→P3 修复：

**P1（4 项）**
- **A1 DataPack 在线换库**：重写为「解压到临时目录 → `integrity_check`+核心表校验 →
  `MaintenanceGuard` 排他窗口（拒绝新工作/排空在途/关连接池）→ VACUUM 备份 →
  `ATOMIC_MOVE` 原子替换 → 导入后校验 → 失败自动回滚」。新增 `MaintenanceGuard`
  （enter/exit/withLease，30s 排空上限）；zip bomb 防护（entry 数/解压体积上限）。
- **A2 quick 读取面泄漏**：`JsonlDiagnosisStore` 引入 `DiagnosisScope{FORMAL,ALL}`，
  `loadLatest`/`loadRecent` **默认 FORMAL**（排除 pm-loop）；`/history` 支持
  `?scope=all` 并在响应回显 scope；前端历史表新增「类型」列（DAG/快速）+ 点 quick 行
  弹提示。新增回归测试 `formalScopeExcludesQuickEntries`。
- **A3 PortfolioExecute 绕过统一入口**：改注入 `DiagnosisRunService`，强制
  `mode=full`（quick 不得驱动真实成交）；缓存命中返回 409 + 提示；`trade==null`
  拆为 `NO_TRADE`（结论即不交易）与 `REJECTED`（被约束拒绝）+ 原因，不再伪装 HOLD。
- **A4 StrategyProvider 包路径失配**：package 由 `strategy.runtime` 改 `strategy.plugin`
  （与目录/文档一致），7 处 import 同步。

**P2（8 项）**
- A5 删除 infra/market 之间 javadoc-only import（`KLineStore`/`DataRouterAbility`）。
- A6 app/diagnosis 显式声明 `free-harness-agent` 直接依赖（此前靠传递）。
- A7 业务日期统一 CN 时区：diagnosis 全量 + app 业务路径 **37 处** `LocalDate.now()`
  → `TimeUtils.nowCn()`（market 数据源解析处的本地日期不属"业务今天"，保留）。
- A8 文档/POM 漂移一次改齐：4 个 POM description、README 模块列表、
  `naming-conventions.md` 类名与包路径、`logging.properties` 旧包名
  （`com.jujin.harness.analysis` → `app.diagnosis`）。
- A9 quick 指纹补全：新增 `PmLoopDiagnosis.promptFingerprint()`，覆盖 SPEC +
  `outputSpec`（`PmOutputContract.loopJsonBlock()`），不再依赖"改 prompt 记得同步 SPEC"。
- A10 存储失败不再静默：`KLineStore.query` 失败改**上抛**（区分"无数据"与"后端故障"）
  + `queryFailureCount()`；`FundamentalsStore` 批量失败改 error + `writeFailureCount()`。
- A11 `BacktestPipelineTest` 加 `harness.data.dir` 沙箱（不再写真实日志目录）。
- A12 回测指标口径：`BETA_ASSUMED=0.8` 常量 + JSON `betaAssumed` 字段；Sortino 分母
  口径在字段注释明确；`totalTrades` 标注为订单数（与 `tradeWinRate` 清仓口径不同）。

**P3（4 项）**
- A13 测试类名/文件名对齐（`DiagnosisFingerprintModeTest`、`BacktestRunRepositoryTest`）。
- A14 删除 `DiagnosisHandlers` 的 `pmLoop`/`store` 死注入。
- A15 MCP clientInfo 版本 0.1.3 → 0.1.5（对齐 POM）。
- A16 datapack 导入端点路径白名单（只允许 `dataRoot` 下）+ 维护中 503。

**新增结构门禁** `scripts/check-structure.sh`（审计 §9 建议的可执行化）：
package=目录 / 测试类名=文件名 / infra 不依赖 market 业务子包 / 文档无旧类名 /
业务日期不含本地时区。5 项全绿，可加入 CI。

**判据修正（2 处）**
- A10：审计建议"返回 Result 类型"，实际用「抛异常 + 失败计数」更贴合现有调用方
  （返回 Result 会波及 30+ 调用点且易被忽略）；计数暴露给健康检查是等价收益。
- A11：审计称 `BacktestLog` "静态初始化绑定真实路径"，实测是方法调用（`logDir()`
  每次求值）——真实缺陷只是测试未设沙箱，已修测试而非改实现。

门禁：169 测试全绿（app 34 / diagnosis 27 / market 36 / infra 40 / backtest 10 /
strategy 22）+ 结构检查 5/5 + vue-tsc 0 错误 + build-frontend.sh。


### infra 模块拆分（命名审计 §6.1 "远期"项落地）

`market` 不再是"所有非 UI 基础设施"：web 检索 / MCP 外部工具 / 长期记忆独立成
`free-harness-infra`（18 主文件 + 9 测试 + `InfraModule`）。

- **依赖方向**：`agent ← market ← infra ← diagnosis/strategy/backtest ← app`；
  market 对 infra 的引用为 **0**（循环校验通过），infra 只用 market 的共享原语
  （`DataLayout` 路径真源 / `DataUtils` 工具 / `HttpClientFacade` HTTP 门面）。
- **装配**：`InfraModule` 承接原 DataModule 的 binding、3 个 Ability 贡献
  （MemoryAbility/WebResearchAbility/McpExternalAbility）与 MCP stdio 子进程 shutdown
  hook（`infra.shutdown`，afterIfPresent data.cache.shutdown）；AgentApp 装配序列加入。
- **pom**：`free-harness-infra` 依赖 agent+market+freeway+mcp-sdk；diagnosis/app 加 infra 依赖。
- **顺带修的真实缺陷（非测试问题）**：`DataLayout.isDeployCodeSource` 只排除
  `target`/`build`，于是**任何非构建目录下的 jar 都被当成部署安装**——从 `.m2/repository`
  加载时解析出 `~/.m2/repository/com/jujin8/freeway/free-harness-market/data` 作为 app
  数据目录（写盘落进 Maven 仓库）。新增 `isMavenRepo()` 哨兵排除；同时修 `appDataDir()`
  快照缓存键漏 `harness.data.dir`（测试换沙箱后命中旧目录）。两个缺陷叠加正是
  `MemoryStoreM1Test` 搬模块后暴露的原因——在 market 模块内跑时类来自 `target/classes`
  （非 jar）故未暴露，搬走后类来自 .m2 jar 才触发。

门禁：211 测试全绿（infra 54 + app 59 + diagnosis 34 + market 32 + strategy 22 + backtest 15…）
+ 全模块 `mvn install` + vue-tsc + build-frontend.sh。


### 命名审计 Phase 2/3 落地（包搬迁 + 领域词收敛）

- **Phase 3 类名改写（§8 映射表全部剩余项）**：`PortfolioManager`→`BacktestPortfolio`、
  `PortfolioService`→`AccountTradingService`、`StrategyDef`→`ScoringProfile`（核实无持久化/
  缓存键引用后落地）、`BacktestPlan`→`BacktestAssembly`、`StrategyDescriptor`→`StrategyProvider`、
  `DiagnosisStoreV2`→`JsonlDiagnosisStore`、`LlmClientDefault`→`HttpLlmClient`、
  `DiagnosisBrief`→`DiagnosisSummaryFormatter`、`GlobalQuote`→`StockQuote`、
  `FinDataStore`→`FundamentalsStore`、`DataService`→`MarketDataFacade`、`LocalDataStore`→
  `CachedDataReader`、`DataSession`→`DataFetchSnapshot`、`DataSpec`→`DataRequest`、
  `DataRouter`→`DataAvailabilityRouter`、`DataReadinessChecker`→`DataReadinessService`、
  `InvalidationTracker`→`InvalidationLedger`、`BacktestJobService`→`BacktestRunService`、
  `BacktestRunStore`→`BacktestRunRepository`、`WeightCalibrationService`→`ParameterCalibrationService`、
  `DiagnosisCloser`→`DiagnosisClosureService`、`TokenCounter`→`TokenEstimator`。
- **Freshness 同名消歧（判据修正）**：审计建议"合并两套值"，实际两枚举语义轴不同
  （容忍档位 vs 类别语义），合并会造出勉强值——按"一个词一个概念"改为改名消歧：
  根包 `Freshness`→`FreshnessTolerance`（仅 3 处引用），`DataRequest.Freshness` 成为唯一
  Freshness 命名；顺带删除 6 个 persona 文件里未使用的根 Freshness import 残留。
- **Phase 2 包搬迁**：`app/analysis` 四域拼盘拆为 `app/diagnosis` + `app/backtest` +
  `app/portfolio` + `app/ops`（handler 随域走），跨域 HTTP 支撑独立 `app/web`；
  `diagnosis` 的 persona 拆 `role/`（RoleCatalog/AnalystRegistry/Analyst SPI）+ `analyst/`
  （7 分析师+模板+适配+工具）+ `node/`（辅助节点）；`report/`、`search/`、`ability/` 就位；
  `market` 能力集中 `ability/`、`PermissionRuleStore` 归 `store/`、`DataRequest` 归 `model/`、
  库连接拆 `store/db/`；`strategy/runtime` 拆 `policy/` + `adapter/` + `plugin/`；
  `backtest` 根包拆 `engine/` + `execution/` + `portfolio/` + `report/` + `plugin/` + `guard/`
  （`BacktestSerializer`→`BacktestResultWriter`、`RealTimeMetrics`→`LiveBacktestMetrics`、
  `BacktestLogger`→`BacktestLog` 随迁正名）。
- **边界纪律**：所有路由/SSE 类型/FlowContext 键值/DB 表/文件布局/配置键字符串不变；
  对外 `/api/analysis` 词汇按"public API term = analysis, internal domain = diagnosis"保留。
- **未做（明确遗留）**：`market` 的 web/mcp/memory 拆独立 infra Maven 模块（审计标注"远期"，
  涉及新模块与依赖重排，单独 PR）；`Ticker*` 不改名（其职责就是原始 ticker 字符串归一，
  与词汇表一致）；`CnKLine` 内部类与 `/api/cn/*` 路径（对外契约）。
- AGENTS 包图谱 / `docs/naming-conventions.md` 同步为落地后现状；设计文档
  （strategy-design/strategy-plugin/data-router/agent-autonomy/aigu-*）类名全量对齐。

门禁：151 测试全绿（app 46 + diagnosis 29 + market 39 + strategy 22 + backtest 15）+
`vue-tsc` 0 错误 + build-frontend.sh。


### 命名审计修复（AUDIT-NAMING-2026-11-18：Phase 0 + Phase 1 落地）

36+ 命名声明核实全部属实（含 `analyst-hot_money` 第三种混写形态）；按审计分阶段路线实施：

- **Phase 0（零风险）**：6 个 POM display name 对齐 artifact（`Analyst`→`Diagnosis`、
  `Data`→`Market Data`、`Stock Picking`→`Strategy`…）；删除空包 `agent/memory`、
  `market/tools`；AGENTS/`docs/strategy-plugin.md` 旧名修正（`AnalystMarket`、
  `MigrateH2ToSqlite`、`BacktestPlans.scored`——后者代码中不存在，改为真实的
  `StrategyDescriptor.create` → `BacktestPlan` 路径）；14 处 `Path appDir` 参数改
  `dataRoot`；删除 `DataPackService` 未使用注入参数与 `SectorRSService.baseDir`
  死字段；前端 `views/ChatView.vue`→`ChatPage.vue`、`components/ChatView.vue`→
  `components/chat/ChatPanel.vue`（消除重名）、`/agent` title "设置"→"Agent"、
  `api/agent.ts`→`api/tools.ts`。
- **Phase 1（编译期可验证改名）**：`AnalysisModule`→`DiagnosisModule`、
  `AnalyseGraph`→`DiagnosisGraph`（内部领域统一 Diagnosis，对外 `/api/analysis`
  与 SSE `analysis:*` 字符串不变）；handler 系改名（`CnDiagnosisHandlers`→
  `DiagnosisHandlers`、原 `DiagnosisHandlers`→`BatchDiagnosisHandlers`、
  `CnTrendHandlers`→`DiagnosisTrendHandlers`、`BatchHandlers`→`BatchScoringHandlers`、
  `ReplayHandlers`→`DiagnosisReplayHandlers`）；工具类正名（`Handlers`→`HandlerSupport`、
  `Serialization.Serialize` 扁平化为 `ResponseMapper`、`KEY`→`DiagnosisKeys`
  ——键字符串值不变、prompt 文本/SQL 未触碰）；`Agent*` 前缀收口（`AgentConfigLoader`→
  `AppConfigLoader`、`AgentHttpClient`→`HttpClientFacade`、`AgentDatabases`→`AppDatabases`、
  `AgentEvent`→`NotificationEvent`——SSE type 不变）；`AgentLoops`→`AgentRunnerFactory`、
  `LlmNums`→`LlmNumberParser`、`PmContract`→`PmOutputContract`；能力注册键
  hyphen→snake 统一（registry 按 ability.id() 索引，纯标签）；测试文件同步改名。
- **六优先事补充**：`KLine` 拼写统一（5 类 + 6 方法名；表名 `kline_*`/URL `/kline`
  不动）；`DiagnosisFreshness`→`DiagnosisFingerprint`（缓存指纹不是新鲜度）；
  新增 `docs/naming-conventions.md`（词汇表/后缀职责/缩写规则/不可动契约/新类 checklist）。
- **判定不改**：`PmLoopDiagnosis`（它就是诊断执行策略——改名 `PmLoopRunner` 与审计
  自己的"内部统一 Diagnosis"词汇表矛盾）；`LlmReadiness`（readiness 语义准确，
  改名纯 churn 无歧义收益）。
- **Phase 2/3 遗留**：`app/analysis` 四域拆包、market 拆 infra、`Freshness` 两枚举
  合并、`Data*`/`Strategy*`/`Portfolio*`/`DiagnosisStoreV2`/`LlmClientDefault` 领域词
  改名（H 风险，需 ADR + 单独 PR）。

门禁：全模块编译 + 45/24/30/19 核心测试全绿 + `vue-tsc` 0 错误 + build-frontend.sh。


### 审计 2026-11-18 修复（P0/P1/P2/P3 落地）

一次性全量审计（AUDIT-2026-11-18.md，36+ 声明逐一核实全部属实）后的修复：

- **P0-1 前端构建断裂**：99 条 TS error 清零（ChatStreamEvent 类型单源 +
  parseDiagEvent/parseChatEvent null 收窄 + rolesLoading + 未用 import）；
  dist 与打包 resources 哈希对齐。
- **P0-2 quick 诊断落账护栏**（语义：保留落账）：落账带指纹（同日二跑按指纹
  去重）、`existsToday`/`loadToday` 排除 pm-loop 条目（批量跳过/当日回显不再
  被污染）、Request 透传 imageDataUrls（看图诊股恢复）、死变量清理。
- **P0-3 组合执行重写**：目标仓位语义（SELL 清仓此前永不成交）、卖出量纲=持仓
  差额（此前=现金比例）、市价估值+股数加权成本、整手（科创板 200 股起）、
  T+1、板块涨跌停、现金严约束、账户级锁；+9 测试（此前零测试）。
- **P1**：datapack 导出流式化（~2GB 不再整读进堆）+ 导入备份走 VACUUM INTO；
  复盘次日开盘入场（消灭 same-bar lookahead）；BacktestPipeline 估值先于信号；
  DefaultBroker 印花税 0.05% + 板块涨跌停 + 前收回溯最近交易日；缓存指纹补齐
  （7 分析师/辅助节点/辩论身份句/PM 契约/LLM 身份）；诊断账本真源写失败上抛；
  KlineStore 删非事务 fallback；FinDataStore upsert 包事务；流式 LLM 首字节
  超时 + 120s 空闲看门狗；chat RunBudget 补 10 分钟 deadline。
- **P2/P3**：调度/存储时间锚定 CN 时区；appDataDir 启动快照；`appDir` 绑定
  改名 `dataRoot`；kline bars 按根数截取；quick 双入口语义对齐；行情读取收口
  QuoteService（PortfolioHandlers/AlertService 回退链）；目录权限 700；健康
  检查真实化（heap>90% / LLM key 缺判 unhealthy）；脚本日志 50MB 轮转；
  alerts/remove 空 code 400；labelOf 双重错配修复；@Inject 约定补齐；
  PortfolioManager 死代码删除；AccountStoreTest 顺序敏感修复。
- **产物**：release jar 移出 git 跟踪（构建产出，不入版本库）。
- **文档**：AGENTS（PM loop 语义/BuiltinStrategyModule 位置）、README
  （双入口/构建铁律）漂移修正。


### 全量审计八轮修复（f39c616f..d1548436）

八维度审计-修复闭环（每维审计→修复至无新发现→下一维）：

- **死代码/残留**（f39c616f+0a6b7b69）：74 处死方法 + 5 处复验补删、166 未使用
  import、pom parent SNAPSHOT 残留、git 追踪 pid、H2 过时注释、脚本残留与
  pass2-7 归档、前端 5 处死 store 成员、SinaKLineClientLiveTest 补礼貌闸。
  审计误判 4 处纠正（deltaObserver/calibrate/lastForcePassDate/accuracyStats
  均有真实调用，保留）。
- **重复/职责相近**（212afe7e）：Texts 截断单源（6 副本）、BacktestMetrics
  round 家族（5 类副本）、DataUtils.codeArg/lotsFromShares/UA 单源、
  GlobalQuote.toLlmCompactText、前端 useBatchRun/useBacktestRun/
  diagnosisFormat 三单源 + raceGuard、scripts/sina_client.py（修复 backfill
  脚本缺 4/8→bj 的在产漂移）、TestDbs fixture（test-jar 共享，14 文件）。
  判定保留：EmHttp get/getJson、新鲜度双口径、三文章 formatter（同族不同形，
  各标注）。
- **正确性**（e327cfe4）：H1 LLM 流式许可泄漏（进程级死锁）、H2 assumptions
  类型不符丢诊断、H3 cancel 无效、H4 静默吞异常、H5 均量 off-by-one、
  M1-M7（replaceRange 非原子/心跳池/状态文件/去重守卫/TOCTOU/NPE/空压缩）。
- **并发与资源**（c8cfddec）：心跳 deque 竞态+泄漏、RUN_TOKENS 失败泄漏、
  MCP reconnect 竞态孤儿进程、warm 代际号、弃置 worker 上限熔断+回收、
  eval close 无界等待、FundamentalsClient 500 并发无节流、DCL 惰性初始化。
- **配置/文档一致性**（eb96957e）：15 项漂移（MCP_APPROVAL 真默认、
  SEARCH_API_KEY 回退补实现、sysprop-only 标注、STORAGE blocks/documents/
  backups 真名、7 views、README 定位）。
- **前端**（29dccdeb）：api/client.ts 统一 fetch + AgentView 吞错修复。
- **安全**（d54d3f3e+2b5ff6ef）：CORS 打包默认关闭（drive-by 驱动 agent 面）、
  MCP addServer stdio RCE 面收口（HTTP 拒 stdio + url 连接期 SSRF）、
  datapack zip-slip 基准对齐、calibration id 白名单。
- **测试钉住**（d1548436）：+17 测试（Texts/DataUtils/MCP 安全/CORS 快照/
  replaceRange/cancelled 终态/熔断/指纹保守分支/H1 死锁专项）。

测试 658 → 675 全绿；E2E 冒烟（quote/chat 流式/quick 诊断/metrics/
runtime 描述端点）全通。

### freeway 2.0.0 正式版适配（自 SNAPSHOT）

- 依赖 `2.0.0-SNAPSHOT`（2026-11-13 适配线）→ `2.0.0` 正式版（freeway
  32150983 release，官方 CHANGELOG 2026-11-16）。
- 破坏面只有两处（SNAPSHOT 线适配已覆盖其余）：
  - **EventBus 频道词汇**（freeway-ioc 2.0.0 "channel is a method-name
    fact"）：`publish` → `publishEvent`、`subscribe` → `subscribeEvent`
    ——45 处调用点机械迁移（MetricsCollector/DataCollector/LocalDataStore/
    AnalyseGraph/Backtest 三引擎/DataModule/AppModule 等 12 文件）。
  - **`StaticResourceMount.withFallthrough` → `withRouteFallback`**：
    AppModule SPA fallback 一处。
- 全部主代码一次 clean compile 通过；6 模块 658 测试全绿（agent 79 /
  diagnosis 85 / market 290 / strategy 55 / backtest 15 / app 134）。
- E2E：重启后 healthz/quote（腾讯限流中新浪第二锚点自动接管）/chat/
  metrics（hitRate 0.75）/quick 诊断（600519 BUY 62，get_valuation
  证据完整）全链路正常。
- 教训复核：`mvn compile` 增量编译会留陈旧字节码——测试报 NoSuchMethodError
  而编译干净即"改了依赖签名但没 clean"，`mvn clean compile` 让真断裂现形
  （LESSONS.md 已有同类记录，本次是跨模块版本升级场景的复现）。

### 提示词组织机制升级 — cindy 对标三批（ac5697d4 + 本批）

- **批次 1（真问题）**：chat 记忆注入快照化（stable/context/volatile 三层
  装配——`ChatSessionStore.memorySnapshot` meta sidecar，首注入快照整个
  会话复用，system 前缀不再逐轮漂移，query 召回走 memory_search）；
  chat 数据免疫副本收口 `StyleDirectives.dataImmunity()` 单源；
  chat/runner 条款去重（notes 规则与工具面按 `RunBudget.maxTurns` 条件化，
  3 轮 chat 不再看到无效的"8 轮长任务"指令）。
- **批次 2（契约单源）**：`PmContract`（DAG llm_pm_* 与 PM loop 裸键双路径
  单源，路径独有字段显式声明）+ KEY 补 6 常量（PM 4 + analyst 2）+
  `ANALYST_CORE_KEYS` 全集；分析师 JSON 8 处复制粘贴的重复 llm_summary 键
  修复（JSON last-wins 掩盖行为差异）；AnalystBase.CONSUMED_KEYS 单源化
  （此前漏 llm_digest 致 digest 重复流入 evidence_ 槽）。
  `PmContractTest`(5)/`AnalystJsonContractTest`(2) 双向钉住。
- **批次 3（机制）**：`PromptSections`（agent 模块）声明式段装配器
  （order 排序/空段跳过/预算 fail-fast `BudgetExceeded`）——runner 骨架与
  chat preamble 收口，拼序 diff 一行可见；缓存禁令清单进 AGENTS.md
  （cindy §3.1：禁逐轮变化内容进前缀/禁调段序/禁会话中途增删工具/快照
  语义成文）；`/api/metrics` 新增 `llmCacheHitRate` + `llm.cacheHit*`
  （LlmClientDefault 进程级 TOKENS_CACHE，双来源抽取；**流式路径 token
  记账盲区补齐**——命中率分母必须含流式）。prompt 改动须附缓存率实测
  写入门禁（cindy §3.4）。

### 诊断数据接线修复（1a6fb0b4）

- 云南白药 000538 quick 诊断暴露三处断裂，全数接好：置信度 50→68，
  估值证据（PE/PB 分位、股息率）完整入链，入场价位从"暂无法给出"变
  可执行触发条件。
- `SinaQuoteClient`（新）：新浪实时行情（hq.sinajs.cn，GBK + Referer
  防盗链），与 K 线第二锚点共用 1.5s 限流闸；停牌回落昨收并标注；
  主板/科创板/北交所 920 前缀实测全通。
- `QuoteService` 回退链：腾讯空返/熔断 → 新浪 → 本地补齐 PE-TTM
  （东财财报单季分解）与 PB（fin_data 最新 BPS）——任何源回来都是
  完整报价；`GlobalQuote.dividendYield` 字段此前无人填充。
- `ValuationService`（新）+ `get_valuation` 工具：PE/PB 近 5 年分位
  （月末采样 ~60 点）与近 12 月股息率。本地财报 TTM 分解 × 前复权价，
  **送转摊薄校正**（历史 EPS/BPS ÷ 扩股倍数折算当前口径）；分母负值
  跳过；数据不足诚实降级不猜数。东财 `RPT_SHAREBONUS_DET` 字段实测
  （PRETAX_BONUS_RMB/BONUS_RATIO/IT_RATIO 均为每 10 股口径）。
- PM loop `SPEC` 加 `quotes` 能力 + preamble 数据纪律：此前 PM 无任何
  报价/估值工具，被迫新闻搜索找股价（4/10 轮浪费，BUDGET_EXHAUSTED）；
  修复后同股工具序列 4 轮 news → 1 轮，腾出轮次给取证与分析师追问。
- `FinDataStore.queryRows`（新）：原始财报行供估值序列计算（既有
  query/queryHistory 返回格式化字符串，无法参与数值计算）。

### 第二锚点降级（9ec2e434）

- 主源单点问题闭环：腾讯熔断/空返回时自动用新浪 raw 增量补齐——此前只能
  人工发现 + 脚本直补。
- `SinaKLineClient`（新）：raw 日线，1.5s 全局限速（新浪惩罚窗口敏感），
  bj 前缀，量纲按板块（688 股级不换算）。
- `AnchorValidator`（新）：重叠区 OHLC 0.1% + 量纲校验（锚点一致性闸）。
- DataCollector 双路径接线（isBlocked / 腾讯空返回）+ fresh 守卫
  （账本滞后误送的 fresh 股直接跳过——否则整轮被限速拖长 50 倍）。
- E2E（腾讯限流中）：+203 只经第二锚点写入，收敛 5520/5533（残留 13 只真停牌）。

### 多轮上下文与对话体验收口（chat-demo API 对标落地）

- 历史轮次进 LLM 上下文（d0fa1efb）：handleGeneralChat 此前只喂当前消息——
  多轮对话每轮失忆；成对轮次组装（失败/空轮不进上下文）+ AgentRunner 历史前缀重载。
- 错误统一分类 + 流中断收口（98ba937f）：LlmErrors 分类（401/402/413/429/5xx→
  条件码）、ChatStream error 事件带 condition、前端场景文案；已收 finish_reason 后
  断流按完成结算。
- usage 带内观测（a70f8fb4）：LlmUsage 贯通 TurnReply/RunReport/SSE/前端徽标；
  缓存命中双来源（DeepSeek prompt_cache_hit_tokens / MiMo cached_tokens），
  实测命中率 98-99%——prompt 前缀稳定性纪律首次可测量。
- 日期快照注入（de3da7b2）：跨日首轮 user 前缀注入【今天：YYYY-MM-DD 周X】，
  meta sidecar 存快照——chat 此前不知道今天几号。
- 续写（prefill continue）评估后降级：OpenAI 兼容无标准 prefill 语义，记档不做。

### 看图诊股（c4b5a220）

- PmLoopDiagnosis × 多模态：imageDataUrls/docText/toolObserver/account 中性值
  传参（diagnosis 零新依赖）；含图请求失败去图重试；读图要求与工具数据交叉印证。
- E2E：合成 K 线图被真实读出形态并与行情/财务交叉印证；诊断意图工具轨迹
  首次实时可见。

### 附件跨轮记忆 + 分类器劫持修复（57bb6e7a）

- 附件此前只注入当轮（追问失忆）：会话窗口 3 轮续注入 + 预算 12K→6K→3K 衰减，
  meta sidecar 持久化。
- IntentClassifier 裸"风险/设置/期限"劫持普通讨论——收紧成词匹配 +
  ProfileGuidanceAgent.hasActiveSession 兜底回落（路由错了确定性接住）。

### ChatView 收口批次（2ee364ea / 3e0f355a / b1ff8e93）

- 答案 token 级流式（2ee364ea）：LlmClient.chatTurnStream（stream:true SSE +
  tool_calls 分片重组）→ TurnChat 端口 → AgentRunner deltaObserver → SSE delta
  → 前端逐字渲染；单次尝试不重试（delta 已外发）。
- 多会话切换器（3e0f355a）：createSession/useSession 显式生命周期 + meta sidecar
  归属真源 + /new /switch 端点 + header 下拉。
- 消息编辑重发（b1ff8e93）：服务端 truncateFrom 同断真源 + 行内编辑。

### TUI 对齐（8feb727f）

- chat 切 /api/chat/stream（delta 逐字 + 工具轨迹实时 + usage 徽标）；
  /new /sessions /switch /attach 命令；GetHistory 用户无会话 NPE 修复。

### 数据缺口补数 + 源恶化告警（61c31a4e）

- 运维动作：腾讯当日顽固限流（level 3 反复熔断）致 5003 只 × 4 天增量缺口——
  生产采集多轮 + 新浪慢补脚本参数化（TARGET_DATE/WORKERS/SLEEP_MS env）+
  bj 前缀支持（920xxx 282 只从不可覆盖到 331/331 全补齐）+ 周/月线 rebuild ×3。
- 源恶化告警（61c31a4e）：collectIfStale 收尾——主源熔断 + 留待恢复 ≥50 只 →
  WebhookClient 通知（1h 去重）；构造器增 9 参全参版。
- 教训沉淀：LESSONS.md（20 条）/ TASTE.md（25 条）。

### chat 附件支持（对标 chat-demo 附件场景）

- `app/chat/ChatAttachments`——`sessions/attachments/{userId}/` 存储（id 服务端生成
  + 文件名白名单消毒（中文保留）+ `AtomicWrite.writeBytes` 二进制原子写 + 每用户
  50 个滚动清理）；文本抽取 pdf(PDFBox 3.0.8)/docx(zip+去标签)/html(去标签)/
  txt·md·csv·json 等（预算 12K chars，二进制探测拒绝，不支持类型给占位不静默丢弃）。
- `POST /api/chat/attachment`（base64 JSON，~4.5MB 上限）。
- 注入通路：文档抽文本进 text part、图片转 data URL 进 `image_url` 多模态 content
  parts（OpenAI 兼容形状，LLM 网关透传）；`AgentRunner.run` userMessage String→Object；
  含图请求网关失败 → 去图降级重试一次（代码层确定性兜底）。
- 附件内容不落会话历史——可见消息只带 📎 名称行。
- 前端三入口（📎 按钮 / 粘贴截图 / 拖拽）+ 待发 chips；发送先上传（失败不丢草稿），
  attachmentIds 随 `GET /api/chat/stream` 发送。
- 测试 ChatAttachmentsTest 7 例；E2E：md 报告 LLM 精确引用全部数字，1x1 png 网关
  视觉真实看图。

### ChatView 对标 chat-demo（两批）

- 第一批（9c1277b2）：历史恢复（`/api/chat/history?sessionId=` 附消息流）+ markdown
  升级（marked GFM + DOMPurify 消毒，审计 A1 不变量保持）+ 停止/重新生成/复制 +
  清空接 DELETE 真源。
- 第二批 SSE 流式（ac7241c3）：`AgentRunner.Options.toolObserver`（工具调用完成即
  回调）→ `ChatAgent.ChatListener` → `GET /api/chat/stream`（start→tool×N 实时→
  result 复用 serializeResponse 形状）；断连不中止服务端对话。
- 第二批多会话（3e0f355a）：`ChatSessionStore.createSession/useSession` 显式生命周期
  + meta sidecar（`sess_{id}.meta.json` 归属真源）+ `POST /api/chat/session/{new,switch}`
  + SessionInfo.preview；前端双 id 模型（chat_session=稳定用户 id /
  chat_session_id=后端会话）+ header 会话下拉。
- 第二批编辑重发（b1ff8e93）：`truncateFrom` 服务端同断真源 + `POST /api/chat/session/truncate`
  + 前端行内编辑。
- 基础设施：`GET /api/chat/history` 响应含 current；`AtomicWrite.writeBytes`。

### cindy 对标 P1/P2 收尾（2a6e4a3e）

- P1-4 循环执行器收编：`PmLoopDiagnosis` 与 `ResearchManager.synthesizeDag` 迁
  AgentRunner（chatWithTools 固定圈数循环退役）。
- P1-5 权限规则源：permissions.json（用户级）+ WatchService 热重载 +
  `PermissionEngine.replaceRules` 同实例换规则；MCP_APPROVAL 缺省 allow→ask（fail-closed）。
- P1-6 分层看门狗补齐：PM loop 10min / manager 10-12min 墙钟 deadline。
- P1-7 大结果降级：>20K 截断 + detail 缓存分段取回（`{"_detail":seq,"offset":M}`）。
- P1-8 心跳可观测：recentReports + 矛盾候选进 digest。
- P1-9 HITL 挂起单落盘（sessions/hitl-pending.json 元数据重启存活 + 降级态明确提示）。
- P1-10 诊断×账户打通：`?account=` → `KEY.ACCOUNT_ID` 随 run 下传，长期记忆按账户召回。
- P2：AGENTS.md 三条工程纪律（prompt 前缀稳定性 / 优先用代码不用 prompt / prompt 改动门禁）。

### 记忆线 M2：会话收尾巩固（L1 提炼 + L2 升格）

- `app/chat/SessionConsolidator`（memory-design §3 L1）——"对话 → 长期记忆"从模型
  自觉变管线：fast model 保守提炼（寒暄/过程性内容一律丢弃）→ preferences/facts 落
  user（per-account 永久）→ conclusions 落 digest（7d）；digested sidecar 标记
  （零格式迁移——会话文件保持纯消息数组）；LLM 失败不标记可重试，成功但空提取标记
  （避免重复烧 LLM）；每会话 ≤5 条 + slug 白名单（key 注入防护）双护栏。
- 触发接线：① ChatAgent.clearSession 提炼前置（会话文件删除前的最后机会，fail-soft
  不阻塞清空）；② auto_reflect（06:00）闲置扫荡（>12h 未活跃会话，单次 ≤10 个）。
- L2 升格：近 24h digest ≥2 条才触发（跨会话语义）→ 模式识别 → 升格 pattern
  （harness 域，单次 ≤3 条）；无新 digest 零 LLM 短路。
- userId→account 映射：local↔default（chat 用户 id 与 account id 当前唯一接线点）。
- ChatSessionStore 配套：userIdOf/allSessionIds/isDigested/markDigested（sidecar）。
- 测试：SessionConsolidatorTest 7 例（落桶正确/幂等/过少跳过/失败可重试/slug 防注入/
  L2 门槛+升格/idle 窗口）。

### 记忆线 M3：注入归口 + 观测面（记忆线收官）

- 诊断归口：ResearchManager（DAG ctx2 与 agent 模式 runner userMessage）前置
  MemoryContextBuilder 记忆块（与本股相关的个股认知/教训模式）——诊断 prompt 此前
  只见 DiagnosisMemory 复盘，长期沉淀不可见；default ∪ harness 并集（诊断无账户
  上下文，多账户接线留后续）。心跳不注入（工具面已有 memory 组，自主检索优于
  静态注入——设计决策）。
- 观测面：`GET /api/memory/stats`（MemoryStore 类型存量/principal 分布/hits 榜/
  过期未清存量）——与既有 `/api/memory`（DiagnosisMemory 诊股复盘）区分命名。
- 测试：stats 聚合 + hits 榜降序；回归 market 271 + agent 74 + diagnosis 73
  + app 113 全绿。记忆线三批次（M1/M2/M3）收官。

### 决议：openapi.yaml 不建（悬置项关闭）

- 评估结论：API 消费者全在仓内（Vue 前端 fetch / TUI / 脚本），无跨边界契约需求；
  freeway `Route` record 无 schema 元信息，自动生成不可能、手写必漂移（102 路由无人守，
  失真契约比没有更危险）；契约真源 = AGENTS.md API Quick Reference（人读）+ Route 注册
  （机器精确），不造第三个真源。触发再评估的条件：对外开放 API / 前端 TS 类型生成 /
  前后端分团队。AGENTS.md API 节已写明。

### E2E 复验：AgentView 形状修复 + 全面板验证通过

- 修复 fetchAbilities 字段形状（后端 abilityId → 前端 id），能力池标题 undefined 消除。
- 浏览器复验：/agent 五面板（能力池/心跳/任务表/长期记忆/标定提案）全渲染、
  11 组能力工具明细全可见（含 ensure_data/propose_experiment/reflect_diagnosis）、
  零 undefined。

### E2E 实测抓出并修复：跨模块 Ability 聚合断裂（P0，chat/心跳核心能力不可用）

- **浏览器 E2E 实测**首次真实驱动对话（前端 Agent 化三批 UI 此前仅构建验证）——立即抓出
  `AgentSpec [chat] 引用未知能力: diagnosis-history`：live registry 只有 DataModule 的
  8 组，AnalysisModule/BacktestModule 的 3 组（diagnosis-history/orchestration/backtest）
  全部丢失。
- **根因**（插桩实证）：drain 逐条 realize 贡献时，FlowDriverDefault 的字段注入链拉取
  AbilityRegistry——此刻 AnalysisModule/BacktestModule 的 class contribution 尚未
  realize（extension.all() 仅返回已 realize 项），registry 单例固化 8 组。
- **修复**：AbilityRegistry/AnalysisAbilityRegistry 惰性化——新增 Supplier 构造器，
  List 在首次 all()/require()/resolve() 时才固化（首次使用发生在请求期 post-seal，
  extension 全量就绪）；DataModule/AnalysisAbilityRegistry 绑定改传 Supplier。
  诊断测试（整容器）断言 registry 11 组 + 二次 get 稳定。
- **顺带修复**：① freeway `StaticResourceMount.withFallthrough` 缺 SPA index 回退
  （history-mode 深链 /chat 在 fat-jar 部署 404 JSON——SPA 前端从未真正可导航），
  withSpaIndex 已提交 freeway（be67d4ee，1.5.8-SNAPSHOT 线，发布后可切换）；free-harness
  侧以显式 SPA 深链路由收敛（/chat 等六条 serve index.html，立即生效）。
  ② DataRouterAbility.autoAllow 覆写漏掉缺省"只读放行"——resolve_data 被拦进审批
  （冒烟 invoke 实测），修复。
- 启动 config 注入修正：沙箱 config.json 须落 data 根（DataLayout.configJson =
  dataRoot/config.json，非 home/.free-harness）。

### 自主轮审计：前端线 P0×2 + P1×6 + 文档一致性 11 处

- **P0**：① ChatView 缺 NToolTrace/NApprovalCard import——F1 核心交付（审批卡/轨迹卡）
  实际不渲染，web HITL 仍是断的；② NToolTrace 的 `v-model:expanded-names` 三元表达式
  非法（补上 import 后构建必炸）。两处修复 + 前端构建验证。
- **P1**：invoke 端点缺 resetRun（keep-alive 单线程上守卫状态跨请求累积，30 次相同
  调用即永久 409）；invoke"点击=授权"注释与实现不符（实际 fail-closed，注释为准 +
  NToolInvoke 待审批渲染非成功态）；AgentView NSpace 未 import + scheduler 形状错配
  （扁平 map）+ 错误处理统一 toast；AppHeader 就绪徽标防抖 + 乱序守卫 + 口径对齐
  （KLINE/FUNDAMENTALS 与 ensure_data 按钮一致）；AgentHeartbeat 未用 import。
- **冒烟抓出**：DataRouterAbility.autoAllow 覆写漏掉缺省"只读放行"——resolve_data 被
  拦进审批（invoke 端点全通验证时实测抓出，已修 + 其余 5 处覆写核查无同类问题）。
- **文档一致性 11 处**：STORAGE.md（memories 表+principal/hits、calibration_proposals、
  heartbeat.json、*.digested 水位线、/api/memory/stats、shard=导出非真源语义）；
  configuration.md（HEARTBEAT_INTERVAL_MINUTES）；AGENTS.md（/api/tools/invoke 与
  calibration/proposals 路由、chat/ 条目子目录）；frontend-agent-design.md（八形态/
  五面板/路由已落地）。
- **孤儿收编**：AnalystBaseConcurrencyTest 留旧 analyst/ 目录（批次 3 遗漏，
  target 陈旧 class 间歇引爆 3 errors）→ 归位 persona/。
- 回归：market 281 + agent 74 + diagnosis 73 + app 115 全绿；前端构建通过；
  冒烟：invoke resolve_data 结构化返回 + ensure_data busy 预检 fail-closed 验证。

### 前端 Agent 化 F3：传统视图 agent 入口（收官）

- `uiStore.chatDraft` 跨视图上下文通道：视图把当前状态摘要写入 draft →
  ChatView 挂载时预填输入框（用户确认后发送——不自动发，人在回路）。
- 三视图"🤖 问 Agent"按钮（frontend-agent-design §3）：
  · BacktestView——带最新回测指标（收益/夏普/回撤）请求解读；
  · BatchView——带批量评分综合结果请求解读；
  · SectorView——板块轮动解读（板块数据 agent 侧工具可达，上下文只表达位置）。
- 前端 Agent 化三批次（U1 动作域统一 / F1 会话层 / F2 状态面 / F3 视图入口）收官。
- 回归：market 281 + agent 74 + diagnosis 73 + app 115 全绿；前端构建通过。

### 前端 Agent 化 F2：Agent 状态面（五面板 + 标定提案审批落地）

- **后端**：标定提案路由——`GET /api/calibration/proposals[?status=]`（列表）+
  `POST /api/calibration/proposals/{id}/decide`（approved|rejected，一次定型）——
  C3 安全栏的"人审批"在 web 上落地。
- **前端 AgentView**（新路由 /agent + 导航）：五面板全部消费既有观测面 API——
  能力池（/api/tools 分组渲染）、心跳（节拍窗口/最近报告/未竟笔记）、任务表
  （scheduler status + 手动 trigger）、长期记忆（/api/memory/stats 存量/强化榜）、
  标定提案（基线/候选指标对比 + 批准/拒绝）。
- 回归：market 281 + agent 74 + diagnosis 73 + app 115 全绿；前端构建通过。

### 前端 Agent 化 F1 完成：审批卡 + 工具轨迹卡（web 端 HITL 打通）

- **后端 ToolTrace**：AgentRunner per-tool 轨迹（ToolUse：tool/argsSummary/resultSummary/
  elapsedMs）随 RunReport 与 Suspended 携带（resume 透传不丢前段轨迹）；ChatResponse
  新增 `ToolTraceResponse` 变体（有轨迹时取代 TextResponse）+ serializeResponse
  TOOL_TRACE case。
- **前端审批卡**（NApprovalCard）：ApprovalResponse 渲染为交互卡片（工具名/参数/
  批准·拒绝）→ POST /api/chat/hitl/respond → respond 端点返回的**就是恢复后的续跑
  结果**，前端直接以 applyChatResponse 消费（含二次挂起/轨迹/诊断流各形态）。
  **web 端 HITL 从断裂到全通**。
- **前端工具轨迹卡**（NToolTrace）：折叠时间线（工具/耗时/参数/结果摘要）。
- ChatView：applyChatResponse 提取（sendMessage 与审批恢复共用）；ChatMsg 扩展
  tool_trace/approval 类型 + resolved 标记（防重复提交）。
- 测试：resume 签名适配；回归 market 281 + agent 74 + diagnosis 73 + app 115 全绿；
  前端构建通过。

### 前端 Agent 化 F1/U1：组件升级 + invoke 端点 + 首个按钮=工具投影

- **前端组件全量升级**：vue 3.5.45 / vite 8.3.8 / lightweight-charts 5.3.0 / naive-ui
  钉 2.45.2（2.45.3 的 Flex.mjs 与 vite 8 rolldown 有 PARSE_ERROR 回归，bisect 定位后
  精确钉版）；eslint/typescript-eslint/vue-tsc 同步 wanted。构建验证通过。
- **设计文档**：docs/frontend-agent-design.md（三层：F1 会话层升级 / F2 Agent 状态面 /
  F3 传统视图 agent 入口；明确不做 generative UI 框架、浏览器端第二 agent）。
- **U1 后端**：`POST /api/tools/invoke {tool, args}`——前端按钮 = agent 工具的 UI
  投影（动作域统一 ToolRuntime：用户显式点击 = 授权跳过 owner 审批，PermissionEngine
  DENY 规则仍拦截；返回 result + parsedJson 双通道供图表/表格消费）。
- **U1 前端**：`api/agent.ts` client（invokeTool/fetchAbilities）+ `NToolInvoke`
  通用组件 + **首个试点**——AppHeader"采集"按钮（原直调 REST /api/data/collect）
  替换为 `ensure_data` 工具投影（数据就绪徽标 = resolve_data 决策）。
- 效果：新能力上线一次（Ability + tools()），对话/心跳/按钮三处生效——一处定义
  四处生效的 agent 化本质收益开始兑现。
- 回归：market 281 + agent 74 + diagnosis 73 + app 115 全绿；前端构建通过。

### DataRouter R3：审计修正（P0 ensure 真闭环 + P1×5）

- **P0**：ensure(FUNDAMENTALS) 的 before/after 闭环原为假——ensureFresh 异步
  fire-and-forget 且有 1h 冷却/批次门控，复核恒等于 before 却谎报"源无数据"。
  修正：有界轮询（3×2s 观察 fin_data 变化）+ 门控如实措辞（"已触发（可能被门控
  跳过）——稍后复核"）。
- P1：FUNDAMENTALS 阈值判发布期（COALESCE(publish_date, report_date)）120 天
  （原判报告期 90 天，年报→Q1 空档使 1-2 月/7-9 月常年误报 STALE）；采集闸预检
  （120s 工具超时不回收 collectOne 的 CAS 闸）；IOException 重分类（busy 走
  入口预检，catch 即真失败）；ensure_data 文案四 topic（原停在 R1 的
  "新闻/资金流暂只做决策"）；QuotesAbility 3 天字面量归口
  DataRouter.KLINE_STALE_DAYS。
- P2：WEB_ONLY 死枚举删除；ensure_data 输出 before→after + 保留 after 自身建议
  （原 advice 覆盖）；NewsCache/FundFlowCache.count asOf 语义修正（原 now+1 混入
  未来行）+ javadoc 归位；心跳 digest 文案改 ensure_data；文档状态与引用修正。
- 测试 +2（FUND_FLOW decide / KLINE busy 预检路径）+ 120d 阈值适配；回归
  market 280 + agent 74 + diagnosis 73 + app 115 全绿。

### DataRouter R2：叙事性数据 ensure 接通

- ensure 的 NEWS/FUND_FLOW 分支接通 `DataFeed.fetch`——发现**无需新增采集方法**：
  采集本就走 adapter 路由（EastMoneyNews/FundFlow/VolumePriceFundFlow 的 fetch
  自写缓存 per-code append）；空返回 = 源无数据（决策维持 + advice 说明）。
  设计文档原计划的 DataCollector 新增方法取消（重复建设，落地注回写）。
- 路由四 topic 全部可执行；测试 +1（narrative ensure 的 DataFeed 不可用路径）；
  回归 market 279 + agent 74 + diagnosis 73 + app 115 全绿。

### DataRouter 自动路由深化 R1（docs/data-router-design.md 新增）

- **路由决策表单一真源**：`market/service/DataRouter` 服务（decide/decideAll/ensure）——
  原四行路由原则只在 DataRouterAbility javadoc 注释里、实现是 resolve_data 里的一段 if，
  现代码化归口。新鲜度阈值单一真源：KLINE 3 天（与 DataCollector stale 同源）/
  FUNDAMENTALS 90 天（季报节奏）/ NEWS、FUND_FLOW 1 天。
- **ensure_data 执行式路由**（新工具，autoAllow）："缺失/陈旧 → 采集 → 复核"一次调用
  闭环，返回决策（原建议式路由要三步工具调用 + 空闲等待）；KLINE → collectOne、
  FUNDAMENTALS → ensureFresh；NEWS/FUND_FLOW 只做决策（单码采集入口 R2）。
- resolve_data 归口 decideAll（决策只读版）；request_collection 保留窄语义。
- 心跳 freshnessGaps 归口 DataRouter.decide(KLINE)（消 3 天阈值双真源）。
- FinDataStore.latestReportDate + NewsCache/FundFlowCache.count(code)（路由判定数据源）。
- 测试：DataRouterTest 6 例（决策矩阵/ensure 防护/全 topic 覆盖）；回归 market 278
  + agent 74 + diagnosis 73 + app 115 全绿。

### 记忆线审计与打磨（M1/M2/M3 后）

- **P1 修正**：digested sidecar 升水位线语义（重启续聊后新内容不再丢失——原会话级布尔
  使新对话永不提炼）；提炼对活消息列表 synchronized 快照（防 CME 打死当天 L2 升格）；
  clearSession 提炼异步化（同步 fast model 拖住 HTTP DELETE 数分钟）；account 贯通
  （chat 注入与 memory 工具绑定共用 userId→account 同一映射，原两端不一致）；
  MemoryStore.write 返回布尔（写入全失败时水位不推进，原实现写失败也标记=永久丢数据）。
- **P1 修正（存储）**：curatedIndex SQL 参数化（原字符串拼接 principal——public API
  的注入沉点）；memory_list 先过滤后 LIMIT（原 LIMIT 后 stream filter，多账户视图可空）；
  textScore per-term 累加封顶（原 Math::max 使匹配 1 词与 2 词同分）；memory_search
  输出 score 与 importance 粘连修复。
- **契约兑现**：`importance ≥7 永久`不再只是工具描述（MemoryTypes.expiresAt 按
  importance 重载）；recency 时钟回拨 clamp；`exists()` 不强化 hits（内部探存在性
  不污染 spaced-repetition）；ALTER 迁移后 PRAGMA 校验列存在（失败告警）。
- **护栏**：无账户上下文的调用方禁止写 user/feedback（心跳等非用户产物不污染
  default 用户桶）；闲置阈值 720→420 分钟（06:00 覆盖前一晚盘后）；完整 UUID sid
  （防截断碰撞旧 sidecar）；clearSession 删水位 sidecar；listDirSafe try-with-resources。
- **清理**：删死代码（byTicker/curatedIndex(int)/search(String,int)/cleanupExpiredSessions）；
  语义校准 javadoc（shard 是导出非真源、TTL 物理清理时机）。
- 测试 +3：水位延续（续聊新内容再提炼）/ 写失败不推水位 / TTL importance 契约；
  噪声断言清理。回归 market 272 + agent 74 + diagnosis 73 + app 114 全绿。

### 记忆线 M1：身份域 + 混合排序（memory-design.md 新增）

- **身份域（§2.1）**：`memories` 表加 `principal` 列——user/feedback 按账户隔离
  （写入口 `write(account, type, ...)` 按类型强制落桶，架构保证而非 prompt 约定），
  stock/pattern/digest 保持 harness 全局；检索按账户 ∪ harness 并集。
- **读路径（§2.2）**：`searchRanked` 四因子混合排序——0.45·文本（per-term 匹配，
  多词 OR 语义，textScore=命中率）+ 0.25·时效衰减（half-life 按类型：user 180d /
  pattern 60d / stock 30d / digest 7d）+ 0.20·importance + 0.10·hits 强化
  （召回即 +1，spaced repetition）。不引入向量库（FTS+衰减拿 80%）。
- **注入收口（§2.3）**：`MemoryContextBuilder` 三段式带预算上下文块——chat preamble
  首个消费方接入（M2/M3 归口诊断与心跳）。
- MemoryAbility：memory_search 走排序检索（score 展示）、memory_write 账户自动落桶。
- 测试：MemoryStoreM1Test 7 例（账户隔离 / 排序序 / hits 强化 / builder 三段格式 /
  预算截断 / 空记忆零成本）。

### 架构（agent 域重构，批次 1-5）

- **批次 1**：新建 `free-harness-agent` 模块——agent 框架（域无关）从 data 模块移出：
  Ability/AnalysisAbility SPI、`AgentSpec`、两能力池、`ToolDef`/`ToolRuntime`（PermissionEngine +
  ToolLoopGuard）、记忆类型词表。
- **批次 2**：`free-harness-data` → `free-harness-market`（模块 + Java 包 `harness.data` →
  `harness.market`）；`db` 包按职责拆 `store`（持久真源）/`collector`（采集写入）/`cache`
  （可再生缓存）/`migration`（启动迁移）；`DataHandlers` 按域拆 5 文件。
- **批次 3**：`free-harness-analyst` → `free-harness-diagnosis`（模块 + 包）；`analyst.analyst`
  → `persona`（7 角色分析师归口）。
- **批次 5**：收尾验证——新增 `scripts/smoke-boot.sh` 沙箱冒烟验收（`-Dharness.data.dir`/
  `harness.app.dir` 系统属性隔离路径，校验两层数据布局落点与 Python/Java 路径解析对齐；
  注意 `$HOME` 环境变量不在 freeway 路径解析链内，设它隔离无效）。
- **批次 4**：app handler 按域重组——大杂烩文件拆解（Batch/Backtest/Ops/Search/System/Portfolio/
  Replay），剥离 `Analysis` 冗余前缀；一个文件一个域，module 只接线自己域的路由。

### 构建

- **构建体系由 Maven 迁移到 jeno 0.3.5**：9 个模块各一份 `jeno.toml`，仓库根 `jeno.ws.toml`
  为本地 workspace（不入库）；`vendor/` 是本地 jeno 仓库，由 `build.sh` 按依赖序发布本仓模块。
- freeway 依赖写绝对 source `https://dzb.github.io/freeway/@2.0.2`（0.3.5 起描述符可携带
  absolute native source）——不再需要把框架镜像进 vendor。
- freeway 依赖 `1.5.7-SNAPSHOT` → `1.5.7` → **2.0.2**（jeno 仓库消费，锁定版本与 sha256）。
- Maven 的 shade/assembly 由 `jeno package --uber` + `scripts/build-release.sh` 组装替代；
  `pom.xml` 全部删除。
- 跨模块测试夹具独立成 `free-harness-testkit` 模块（`TestDbs` 从 market test-jar 迁出），
  消费方在 `[deps-dev]` 声明；其 freeway-db 依赖与其他模块一样走 vendor 仓库。
- live 测试增加 `HARNESS_LIVE=1` 门控（jeno 无 tag 过滤）；两个源码扫描测试改用类路径定位
  模块根，不再依赖构建工具的 `user.dir`——此前在 Maven 下静默跳过。
- CI `backend` job 改为安装 jeno → `build.sh --skip-tests` → `jeno test`。

### 自主能力批次 B1：AgentRunner 自由循环执行器

- `agent/runner/TurnChat` 端口（LLM 依赖倒置，agent 模块保持域无关）+ `AgentRunner`：
  预算制替代圈数制（maxTurns 降为保险丝 24 + 历史体量估算 + 时限）、内置 `update_notes`
  scratchpad（压缩时笔记永不摘要）、上下文压缩（干净重建不产生悬空 tool_call id）、
  每 4 轮 successCriteria 进度自检（达成即注入收尾指令）、无进展笔记提醒、
  SUSPECTED → ReviewGate 裁定接线（纠正注入/弃子目标）。
- `LlmClient.chatTurn` 单轮原语（default 方法，仅 AgentRunner 路径需实现）+
  `LlmTurnChat` 适配器；`LlmReviewPolicy`（fast model 结构化裁定，fail-open：
  只有显式 loop_confirmed 才判实锤）；AnalysisModule 绑定 ReviewPolicy。
- `ResearchManager.synthesizeAgent` 迁移 AgentRunner——DIAGNOSIS_MODE=agent 完全接线
  （maxTurns 8→24 保险丝 + 复核 + 自检）。
- ChatAgent 迁移（含 HITL 挂起语义上收）留批次 B2。
- 测试：AgentRunnerTest 7 场景（直答/工具执行/scratchpad/纠正/弃子目标/保险丝空工具面/
  自检提前收尾）+ LlmReviewPolicyTest 5 例。

### 自主能力批次 B2：ChatAgent 迁移 AgentRunner，挂起语义上收

- `AgentRunner.Suspended`：HITL 挂起异常携带续跑全部状态（messages/scratchpad/toolsUsed/
  gaveUp）；`resume(spec, bindings, opts, messages, ...)` 从挂起点续跑（进度自检与压缩
  在新一轮预算继续）；`Options.suspendOnAsk` 区分可恢复（chat）与不可恢复（诊断）语义。
- `ChatAgent.handleGeneralChat/resume` 迁移 AgentRunner（maxTurns=3 不变、复核关、
  可挂起）；批准调用仍由 ChatAgent 以 preDecision 复用原 call id 执行；回答提取
  （reply/最长字符串兜底）与联网核验标注（按 toolsUsed）行为保持。
- 孤儿退役：`LlmClient.chatWithToolsResume`（唯一调用方 ChatAgent 已迁移）及其
  LlmClientDefault 实现、`ToolLoopSuspendResumeTest`（场景由 AgentRunnerTest 挂起/恢复
  两例覆盖）——循环执行器收敛一处完成。
- 测试：挂起状态完整性与恢复续跑 2 例（挂起调用不计 toolsUsed 语义钉死）。

### 自主能力批次 C1/C2：经验闭环（矛盾复盘 + 票据巡检）

- `diagnosis/experience/ExperienceLoop`（agent-autonomy-design §3.1/3.2）：
  **C1** `reflectContradictions`——扫描 DiagnosisMemory 已结算条目，决策方向与行情
  矛盾（买入亏/卖出踏空，阈值 3%）→ fast model 提炼跨情景 pattern → MemoryStore
  （pattern 类型 30d TTL，key per ticker+style 刷新不堆积；LLM 失败降级模板不丢经验）。
  **C2** `checkInvalidations`——pending 验证单巡检：价格型按最新 RAW 收盘 vs level 判定
  （below/above 语义与 DiagnosisCloser 同源）应验即 invalidated；到期未应验 held；
  语义型到期后 fast model 判定（不可判定留待下次）。invalidated → pattern 记忆 + 
  持仓账户 Webhook 通知。全链 fail-soft，幂等可重入。
- 接线：调度器既有 `auto_reflect`（06:00）追加 C1；新增 `invalidation_check`（06:30，
  per-task 互斥 + trigger 路由对齐惯例）；`reflect_diagnosis` 工具进 diagnosis-history
  能力组（复用手动端点的 resolvePending 路径）。
- 测试：判定函数矩阵（矛盾阈值/价格 below-above/到期语义含坏数据 fail-soft）。

### 自主能力批次 C3：标定实验闭环（propose → run → read → save）

- `market/store/CalibrationProposalStore`（experiments.db）：标定提案账本——
  状态机 proposed → approved|rejected（一次定型），基线/候选指标快照随提案落库。
- `BacktestAbility` 新增三工具（+ 既有 submit_calibration 构成四件套）：
  · `propose_experiment`——单旋钮假设 → 白名单校验（ALLOWED_KNOBS：value.* 十个标定旋钮）
    → 提交当前值 vs 提议值对照网格（含基线格）
  · `read_experiment`——读矩阵：每格 knobs→指标紧凑文本 + 收益最优格标注；磁盘回读跨重启
  · `save_calibration`——结论落提案（从矩阵提取基线/候选格指标快照；提议值须与网格一致）；
    **产线参数不自动修改**——安全栏持久化形态，人工审批后才可能采纳
- 绑定：CalibrationProposalStore 入 DataModule（BacktestRunStore 旁）。
- 测试：store 状态机 4 例（提案/按状态过滤/一次定型/坏动词拒绝）。

### 自主能力批次 H：心跳（自主性的时间结构，主线收官）

- `diagnosis/experience/HeartbeatClock`：四相节拍纯函数（盘前 08:30-09:30 / 盘中每
  HEARTBEAT_INTERVAL_MINUTES=30 / 盘后 15:30-16:30 / 非交易日 09:00-17:00 轻巡检），
  相位互斥按窗口先后判定， TradingCalendar.isTradingDay 对齐（含补班日）。
- `diagnosis/experience/AgentHeartbeat.tick`：调度器 5 分钟 tick 只当闹钟（per-task 互斥），
  触发放虚拟线程异步——分层：①确定性先手（价格票据结算委托 ExperienceLoop，零 LLM 幂等）
  ②StateDigest 确定性拼装（到期语义票据/自选新鲜度缺口/上轮未竟子目标/市场脉搏）
  ③**空待办 no-op 不调 LLM**（实测 4ms）④digest 非空才喂 AgentRunner（心跳专用 spec
  纳入式白名单：quotes/market-data/data-router/invalidation/memory/diagnosis-history；
  maxTurns=6，一个心跳一个主行动）。
- 跨心跳续跑：runner scratchpad → runtimeDir()/heartbeat.json（AtomicWrite）→ 下轮
  digest.pendingSubgoals。盘后摘要推送（WebhookClient，有实质内容才发）。
- 观测：GET /api/heartbeat/status（状态快照 + in-flight + 节拍窗口）；手动 trigger
  绕过窗口仍走完整流程。
- 教训回写：freeway 配置注入是 @Symbol 不是 @Inject（冒烟抓出容器装配失败）。
- 测试：HeartbeatClockTest 5 例（窗口/去抖/相位互斥/非交易日/非法间隔回落）。

### 自主能力全量审计与打磨（批次 A/B/C/H 之后）

- **P0 修正**：AgentRunner 挂起时同 reply 兄弟 tool_call 补占位 tool 结果（此前挂起快照
  尾部悬空 tool_call，恢复请求必 400——单调用测试掩盖的 HITL 主流程真实路径，+回归测试）。
- P1：ToolLoopGuard.evidence() 改返回有界原始 Call 队列（复核 LLM 此前看到的是指纹拼接串
  且无工具输出）；criteriaMet/compact 重抛 InterruptedException（取消语义）；
  ChatAgent.resume 补 AbortedException/RuntimeException 防护（此前守卫中止穿透为 HTTP 500）
  + resetRun + 批准调用计入 toolsUsed；心跳 tick 移独立调度线程（POST_MARKET 窗口不再被
  分钟级每日任务吞掉）；batch_score 在标定运行期自动跳过（标定经 System.setProperty 全局改
  value.* 旋钮）；request_collection 显式 autoAllow（心跳"补采"行动此前永远到不了执行层）。
- P2 一批：HEARTBEAT_SPEC deniedTools 结构化排除 reflect_diagnosis；digest 只放语义型票据；
  force 触发不污染去抖状态；error 报告 noop 语义；reflectNow fail-soft；矛盾反思当日
  新鲜度门；update_notes 缺参保留原笔记；criteria 空白短路；giveUp 收尾轮查 deadline；
  强制收尾轮入 try；标定 id 白名单防路径注入；save_calibration obj 判空与死代码清理；
  index 常量替换硬编码；未用 import ×3；陈旧 javadoc（chatWithToolsResume/ChatHitlStore/
  DiagnosisHistoryAbility）；scheduler 任务计数与类头表。
- 测试 +7：挂起兄弟调用快照闭合（P0 回归）/ compaction 触发与保留边界 / ERROR 分支 /
  节拍窗口边界（08:30/09:30/15:00/15:30 整点）+ 补班日。
- 文档：设计文档 §2.3/§3/§7 落地注补全（大结果降级未实现、字符预算替代 token 预算、
  plan-replan 简化、run_experiment 并入、token 总闸未接线等六处如实回写）；
  AGENTS.md API 表与 experiments.db 行补齐。

### 自主能力批次 A：复核层

- `agent/runner/` 包建立（批次 1 预留位）：`ReviewPolicy` SPI（判定与消费分离）+
  `Review` 裁定 record + `ReviewGate` 执行规则（同工具 3 次误报熔断复核 / 连续 2 次确认
  弃子目标，"连续"语义中间被打断即清零）+ `LenientReviewPolicy` 行为保持缺省；
  LLM 裁定实现（LlmReviewPolicy）批次 B 驻 diagnosis 模块（LlmClient 所在地）。
- `ToolRuntime.dispatchWithVerdict`：守卫判定透出（AgentRunner/复核层入口）；
  legacy `dispatch` 行为保持（SUSPECTED 静态警告注入不变）；HARD 中止红线不变。
- 设计文档 §1 落地校准注。

### 审计收尾（批次 1-5 变动全量审计）

- **P0**：恢复批次 4 拆分中丢失的 `POST /api/portfolio/execute` 路由注册（归位 PortfolioModule）；
  修复 `rebuild_factors_from_events.py` 结果文件名字面量残留（审计结果此前从未真正落盘）。
- agent 模块：ToolLoopGuard 只读判定改为 `ToolDef.readOnly` 驱动（删除硬编码工具名白名单，
  消除对 market 模块的反向耦合）；ToolDef 手拼 schema 补全 JSON 转义（反斜杠/控制符），
  `degraded()` 透传 timeoutMs；删除空文件 HitlBatchGate；`Decision2` → `Evaluation`；
  两个无断言测试补真实断言。
- app handler 拼装残留：7 文件清除 90 个未使用 import、双空行归一、params() javadoc 补回。
- 脚本：harness_layout.py 补 APP_DIR_PROP 对称与部署态门控注释；smoke-boot.sh 清理补 wait；
  rebuild 脚本端口读取失败友好退出。
- 文档：AGENTS.md 补 agent 模块 Package Map 小节与依赖链 agent 层、修 `data.DataLayout`/
  `data+backtest` 残留、MemoryTypes 归位 market 行；configuration.md/STORAGE.md 探查链与 4 步
  实现对齐。

### 数据布局


- 新增 `HARNESS_PUBLIC_DATA_DIR`（系统属性 `harness.public.data.dir`）：安装目录没有
  `market.db` 时，作为公共数据池的显式落点；安装目录自带数据时仍按自包含优先。
- 启动 banner 打印解析后的 app / user 数据目录，便于确认自检落点。

### 数据布局

- **app 数据目录解析简化**（谁有数据谁赢，4 步收敛）：`HARNESS_APP_DIR` 强制覆盖 →
  `<install>/data/market.db` 自包含 → `$HARNESS_DATA_DIR/data/market.db` 池（开发固定池
  与"已建池兼容"合并为同一条探测）→ 兜底（全新安装自包含 / 开发态用户池）。
  `HARNESS_PUBLIC_DATA_DIR` / `harness.public.data.dir` 删除，其职责由 `HARNESS_DATA_DIR`
  吸收（一个 env 定位整棵数据树）。脚本侧 `harness_layout.py` 同步。

### 工具面

- 新增边界层 `ToolReply(text, ok, degraded, legacy, meta)`：工具可返回显式状态，旧字符串自动 legacy 包装；
  LLM 仍只看文本，执行账本与 `/api/tools/invoke` 增加 `ok/degraded/meta`。
- `AgentRunner` 分类改为「非 legacy 用显式状态、legacy 回落文本启发式」，degraded 计为成功。
- 四个数据工具接入显式状态：`get_quote`（无源/无报价→error，源降级→degraded）、
  `search_news`（空/滞后→degraded）、`get_fund_flow`（无数据/源滞后→degraded）、
  `get_signals`（异常→error）。
- `ToolRuntime` 增加状态日志：每次调用一行 `[tool-call] status=ok|degraded|failed|legacy`，
  降级另打 `[tool-degraded]`（WARN）。
- 新增 `scripts/tool_degraded_rate.py`：统计最近 N 小时各工具降级率/失败率（表格输出，
  支持轮转 gz，legacy 单列不计率）。
- 调度新增每日 22:00 `tool_health` 任务：读最近 24h 日志统计降级率，超阈值
  （`TOOL_DEGRADED_ALERT_PCT`，样本 ≥ `TOOL_DEGRADED_ALERT_MIN_CALLS`）时 WARN + Webhook 告警。
- 通知 WebHook 双通道：新增 `SLACK_WEBHOOK_URL`（Slack Incoming Webhook），与企业微信
  `NOTIFY_WEBHOOK_URL` 并行发送；未配置的通道自动跳过。

- 数据就绪/进度工具归并：`check_data`/`market_coverage`/`get_source_health` → `data_status`；
  `get_backfill_progress`/`get_rebuild_progress` → `get_job_status(kind)`；下线 `request_collection`。
- 工具重命名：`search_stock` → `lookup_stock`（名称→代码，区别于内容检索）、`deepen_data` → `refresh_data`。
- chat 只暴露 30 个核心工具（+1 联网开关；MCP 元工具另计）：回测标定、数据补采/重建、
  系统自检、艾古专项、反思/记忆列表等长尾能力保留在能力池，经 `deniedTools` 从对话面移除。
- 能力合并：`pulse`/`portfolio-sentiment` 并入 `diagnosis-history`，`compare-stocks` 并入
  `diagnosis-run`，`scheduler-status` 并入 `ops-status`（组合，不再各自注册）。
- 联网设置改由设置端点承接：新增 `GET/POST /api/settings/web`（开关/后端链/权威站点白名单），
  `set_web_tools` 从工具面移除；新增 `WEB_AUTHORITATIVE_DOMAINS`（默认收录部委、交易所、
  巨潮、中登、中证/国证指数等官方渠道），搜索结果按白名单标注 `[权威站点]`。
- `check_data` 删除（覆盖信息统一走 `data_status`）；`batch_quotes` 归位到 `quotes`；
  `get_factors` 归位到 `market-data`；`get_profile` 独立成 `profile` 能力；
  MCP `mcp_tool_detail` 并入 `mcp_search_tools` 返回的 schema。

### 基本面工具

- 新增 `fundamentals` 能力（5 个只读工具，全部走本地库/缓存）：
  `get_financials`（财报三表摘要）、`get_consensus`（一致预期）、`search_announcements`（公告检索）、
  `get_corporate_events`（分红送转/配股事件）、`get_index_quote`（指数行情与 5/20 日涨跌）、
  `get_sector_members`（板块成分股，东财板块代码解析 + 10 分钟代码表缓存）；
  另有 `get_signals`（龙虎榜/异动，market-data，实时源）。
- chat 核心面 30 → 37 个工具。

### 研究闭环

- 新增 `research` 能力：`thesis_save`/`thesis_get`/`thesis_list`/`thesis_close`（结构化论点账本，
  append-only 修订，存 `$HARNESS_DATA_DIR/thesis/{CODE}.jsonl`）与 `get_catalyst_calendar`
  （thesis 催化剂 + 公司事件合并时间线）。
- `portfolio` 增补 `portfolio_risk`（只读）：持仓权重、盈亏、集中度（top1/top3/HHI）、
  行业暴露、近 60 日年化波动与最大回撤，全部本地计算。
- chat 核心面 37 → 43 个工具。

### 诊断


- 对话诊股改走 PM 编排（工具循环、不落账本）；正式诊断、批量、回测对照仍走固定 DAG。
- 各节点 prompt 审计修复：注入面、指令冲突、风格错配。

### 文档

- 新增 `docs/agent-autonomy-design.md`：下一周期实施方案基线——复核层（SUSPECTED 消费者）、
  长自由循环（AgentRunner + 预算制 + 上下文工程）、经验闭环（复盘/验证/实验三子闭环）、
  §7 心跳（AgentHeartbeat：交易历节拍 + StateDigest 确定性拼装 + no-op 空转 +
  行动三档 + 跨心跳续跑——B+C 交付后的收束形态）。

- 新增 `README.md`、`CHANGELOG.md`；现状文档不再记录变更史。
- 数据层实测/落地记录从 `data-layer-v3.md` 拆到 `data-layer-v3-log.md`。
- aigu 参数校准记录从 `aigu-pattern-standard.md` 拆到 `aigu-parameter-calibration.md`。
- 已完成的前端重构方案归档到 `docs/archive/`。

## 0.1.5 — 2026-11-08

**架构定稿**

- 两层存储布局：app 级（机器共享）与用户级（per-OS-user），`DataLayout` 单一真源，
  启动自检决定数据池；四库所有权清晰（`market.db` 行情 / `experiments.db` 实验 /
  `accounts/{id}.db` 账户 / `diagnosis/search.db` 诊断索引）。
- 取消 `registry.db`；账号文件即账号（`account_info` 并入账号库），回测 runs 与验证账本并入
  `experiments.db`。
- Agent 概念模型四件套：Ability 能力池、`ToolRuntime` 唯一工具出口、`AgentSpec` 选择结果、
  Harness 装配。
- 应用装配按域拆分：Data / Analysis / Backtest / Portfolio / Ops / Scheduler / Flow / Http / App / Db。

**能力与闭环**

- Chat 接入工具循环与 HITL 审批恢复；MCP 外部工具接入与审批语义（`MCP_APPROVAL`）。
- 诊股路线 B：分析师入能力池、manager 定向追问、失效条件→验证账本+自动预警、
  agent 自由模式 + token 预算。
- 诊断历史 FTS5 搜索；辩论轮数可配置且默认关闭，observer 常在。
- 长期记忆（五类型分片 + TTL + FTS）与 web 检索沉淀（documents 知识层）。
- DataRouter：路由原则代码化，agent 数据自感知。
- 回测 Job 化（凭据跨重启）+ 网格标定服务。
- TUI 重写（JLine 3）；`free.sh` 一体化（后端未运行自动拉起）。

**数据层**

- 三类数据路径归一：DataLayout + 三库拆分 + 会话落盘。
- 官方复权因子事件层（事件法生成因子）；启动补采自愈。
- 只保留 A 股，移除港股/美股。

**审计与收敛**

- 修三处假成功端点（画像落库 / 会话历史磁盘发现 / 会话清空）。
- 修 `SectorHeatService` 读侧路径失效（板块因子与行业标准化从未生效）。
- 修双 Webhook、双 15:30 采集调度、9 处绑定类缺 `@Inject`。
- 删死类/死装配/死方法（-1238 行）；`AtomicWrite` 收编三份副本；配置文档与代码对账。

## 0.0.15 — 2026-08-21

- 结构简化三阶段：删除 965 行死代码；四份限流器合并为 `IntervalRateLimiter` 基类；
  策略插件宿主契约（`StrategyPlugin` 承接策略描述，插件并入 strategy 模块）。
- JSONL 缓存 schema 版本标识：首行 header 统一读写，格式变更可检测、可作废。
- 数据层增强：指数 K 线独立采集、就绪检查回放、回填/基本面/资金流韧性。
- VALUE 策略迭代：越跌越买、仓位阶梯、估值回归退出、回撤减半门控、价值陷阱双确认。
- AIGU 策略接入批量评分；多市场收敛为 A 股。

## 0.0.5 – 0.0.8 — 2026-07-09

- CLI 重构：对齐全量 API，新增 10+ 命令（板块、趋势、报告、批量、画像、数据运维）。
- 月/周 K 线；DeepSeek 合规与 thinking 模式；板块加速。
- 多源数据持久化与板块趋势分析；风格感知搜索缓存。
- 规格审计与 IoC 收敛；诊断置信度与诊断缓存。

## 0.0.4 — 2026-06-27

- 数据层重构：DataSource/Adapter 架构、适配器信誉体系。
- 日/周/月多周期 K 线（CN 走 mootdx，US 由日线聚合）。
- 统一配置级联（sysprop → env → file → default）。
- 新增 `/api/pulse`、诊断历史导出、数据源健康检查。

## 0.0.3 — 2026-06-27

- 多深度诊断、批量诊断、趋势分析、财务报表、行业排名、热门股。

## 0.0.2 — 2026-06-27

- 数据源 fallback、风险指标、股吧情绪、HTML 报告、价格预警。

## 0.0.1 — 2026-06-27

- 首个可用版本：A 股行情层、多分析师 DAG 诊断、Vue 3 前端、筛选引擎骨架、
  TDX TCP 协议、SSE 进度。
