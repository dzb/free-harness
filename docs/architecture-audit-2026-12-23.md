# 全仓架构审计与收敛（2026-12-23）

> 基线：`main` @ `37b20cc2`（PR #214–#219 之后）。范围：9 个 jeno 模块 + 前端 + 脚本 +
> 顶层/专题文档。目标：结构清晰、逻辑一致、收敛接缝，为后续迭代扩张留出清晰边界。
> 本报告区分“本轮已修”和“有触发条件再做的遗留项”；不制造新的固定工具计数，
> 运行时仍以 `/api/tools`、`/api/routes`、`/api/roles` 为准。

## 0. 方法与结论

- 读依赖图（`jeno.toml` + 主源 import 实测边）、包结构与高风险类，按模块读关键服务/入口/契约。
- 检查跨层漂移：Java ↔ Python 数据集/目录解析、Java route ↔ frontend payload、文档 ↔ 代码计数。
- 检查生命周期与单一真源：锁、进度、指纹、审批、评分排序、stats/cache、数据真源表述。
- 既有 10 组 `scripts/check-structure.sh` 门禁通过；本轮另补分析数据集注册表漂移测试和
  KLineStore 大小写误拼门禁。

**总体判断**：依赖方向真实无环；ToolDef/ToolRuntime/PermissionEngine、数据布局/原子写、
诊断角色/节点绑定等核心契约清晰。主要问题不是“模块架构散”，而是若干横切接缝
（agent 硬编码业务语义、MCP 审批、diagnosis 直调路径、策略装配/评分口径）存在重复与漂移。
本轮关闭了最容易真实出错的跨语言/跨入口一致性问题；剩余项按下面触发条件分阶段处理，
不建议继续大爆炸重构。

## 1. 模块体检

| 模块 | 审计结论 | 本轮处理 | 剩余重点 |
|---|---|---|---|
| kernel | DataLayout/AtomicWrite/ConfigFile/CanonicalJson 是干净的第 0 层；但 `CollectSettings` 承载 A 股采集运维策略 | 保留 | 迁往 market；@Symbol 默认值与常量合并 |
| agent | 工具唯一形状、审批 preflight、循环守卫、审计接缝是强项；仍含业务工具名/中文业务文案；运行级 ToolRuntime 状态为进程静态 | 长轮询名单补齐 `get_diagnosis_progress` / `factor_run_status` / `task_wait` | RunScope 化 static ABANDONED/reset；业务文案下沉；MCP 审批语义修复 |
| market | 存储/采集/路由依赖边界清楚；数据集清单与读取层能对齐；残留未用 flow/MCP 依赖 | 删无引用依赖；补 Java/Python 数据集注册表测试；analytics env 对齐 | MCP 代理审批与 runner 守卫是 infra/agent 重点；CollectSettings 归属 |
| strategy | AIGU 单引擎双 preset 已收口；评分入口策略口径存在多处 def== 分支与手写 DTO | volume/fieldRegistry 已于 PR #215 收；本轮收敛 weeklyTrendConfirm、缓存排序 tie、style alias | StrategyPlugin.create 死接缝、统一策略评分 policy、StockScore codec、ScoringSignalProvider 拆分 |
| backtest | 回测 PIT 不变量与单一插件入口方向清晰 | 保留 | create 死接缝/多入口装配仍是后续，与 strategy 一起做 |
| diagnosis | 角色/图/节点契约、FORMAL 隔离、DAG/PM 双路径边界清楚；运行生命周期有三套登记 | quick/pm/pm-loop 在 Request 边界归一；report_url 修正；refresh/compare/batch 仍补过 evidence | 直调路径统一进 DiagnosisRunService、合并 run registry、result 事件唯一出口 |
| infra | egress/Ssrf/memory/MCP 边界清晰；长期记忆“真源”文档打架 | 统一 SQLite memories 为唯一真源、md 为导出；修 stale MCP doc | DocumentKnowledgeIndex 死 search/双 FTS；LlmTool 第二 DTO |
| app | 分域模块装配 + 路由贡献结构成立；巨型类/多入口重复是主要复杂度来源 | 诊断入口 mode/report_url 一致性；weekly 默认；每日线程池未动 | ChatAgent/SchedulerModule/BacktestRunService 首个协作者拆分；执行器生命周期；路由级鉴权 |
| frontend/scripts/docs | API 路径面对齐；本轮发现 `/api/screen` payload 契约真实断裂与多处计数/路径漂移 | `/api/screen` envelope + signal 字段修复与 vitest；修 docs | 版本/toolchain 多份手写字面量；文档 API 门禁；旧文档批量去数字 |

## 2. 本轮已修（都有回归/门禁）

1. **`/api/screen` 前端契约**：后端返回 `{criteria, matched, stocks[]}`，前端此前把 envelope 当数组。
   `market.ts` 改为读 `stocks`，`SignalRow` / `signal` 列名对齐；容忍旧 bare array；非 2xx 清空；
   新增 `market.spec.ts`（envelope、失败）。`npm test` 129 passed。
2. **诊断 quick 模式单一入口**：`DiagnosisRunService.canonicalMode()` 统一
   `quick|pm|pm-loop → pm-loop`，`Request` compact constructor 归一后进入 cache 指纹、
   InFlight key、Progress、指纹；HTTP/Cancel/run_diagnosis 的本地判定改用同一个 helper。
   新增 `DiagnosisRunModeTest`。
3. **run_diagnosis `report_url` 死路由**：`/api/diagnosis/{code}` → 真实存在的
   `/api/analysis/{code}`；更新 3 处测试。
4. **`weeklyTrendConfirm` 入口漂移**：移除手工回测/标定按 `"garp".equals(canonical)` 猜默认，
   默认由 `TradingStrategy.weeklyTrendConfirm()` 决定，只有显式请求 knob 可覆盖；
   调度直接走插件默认。补注释，行为与文档“动量默认开启”一致。
5. **评分缓存顺序与量化**：Parquet 读取无 ORDER BY 时按统一 comparator
   `score desc, code asc` 重排，和 JSONL 生成顺序/批量/串行一致；批量/串行排序也加同 tie-breaker。
6. **评分风格别名单一源**：`ScoringProfile.find` 接管 `quant/quantitative`，诊断 evidence 与
   因子暴露都调用 `ScoringProfile.fromId`，删除重复的 hand-written normalizeStyle 判定。
7. **长期记忆真源文档**：SQLite `memories` 是唯一读写/检索真源；md shard 是 write-through
   人读导出、不回灌；改 `MemoryStore` javadoc、STORAGE、AGENTS、memory-design。
8. **分析层契约**：`configuredRoot()` 支持 `-Danalytics.duckdb.dir` → `HARNESS_ANALYTICS_DIR`
   → `ANALYTICS_DUCKDB_DIR` → 默认；统一“导出 19 = 读取型 18 + `diagnosis_outcomes` 导出账本”，
   并加跨语言注册表漂移测试（49 scripts tests）。
9. **文档/门禁小漂移**：ops-api 的 `/api/data/collect/progress` 改真实 backfill 路径；
   KLineStore 大小写误拼加入 STALE 门禁；设置页四 Tab→五 Tab；README 的“唯一环境变量”限定为
   数据布局环境变量；ACP/DSL 旧固定工具数改为运行时清单；MCP `mcp_tool_detail` 说明改为
   实际 summary/proxy 两阶段；去掉市场模块无引用的 flow/MCP 依赖。
10. **长轮询名单补齐**：ToolRuntime 排除隐藏名单加 `get_diagnosis_progress`、`factor_run_status`、
    `task_wait`，避免合法状态轮询被死循环守卫误杀；文档同步（仍是集中名单，metadata 化留后续）。

## 3. 未关闭项（按触发条件，而不是现在大改）

| 优先级 | 模块 | 问题 | 触发/退出条件 |
|---|---|---|---|
| P1 | agent/infra | `MCP_APPROVAL=allow` 对 HEAVY 写工具在 preflight 被挡；>100 工具代理直接 `target.execute(inner)` 绕过 preflight/审批/守卫 | 若启用外部 MCP 写工具或工具数 >100：资源类别显式 metadata + proxy 走 ToolRuntime preflight；补审批语义测试 |
| P1 | app/diagnosis | batch / compare / report refresh 仍直调 graph（已有 evidencePack），缺 fingerprint/InFlight/Progress/落账统一语义 | 要扩大诊断入口/批量缓存复用：加 `DiagnosisRunService` 非缓存/持久化 Request 策略，handler 只渲染 |
| P1 | agent | ToolRuntime 的 abandoned worker 为静态集合，resetRun 会影响并发 run；run lifecycle 由调用方手动 reset | 要并发多会话/多入口共用 ToolRuntime：RunScope 实例化，runner begin/close；禁止入口手动 reset |
| P1 | agent | AgentRunner 成功/失败分类依赖中文业务文案；工具描述含诊断/回测等业务词 | 新 AgentSpec/新业务工具接入前：ToolReply 加结构化 outcome / ToolDef 声明 metadata，文案 fallthrough 只保留 legacy |
| P2 | strategy/backtest | `StrategyPlugin.create` 死接缝，三个宿主重复装配/按 `garp`/`value` 猜参数；评分 gates/asset class 在串行/批量/引擎各硬编码一份 | 新增第 6 个插件或改评分能力位前：先落唯一的 StrategyScoringPolicy/Assembly 构建入口 |
| P2 | strategy | `StockScore` 手工 DTO 映射 4 处；JSONL 严格/Parquet 宽松语义不同；compositeFor unknown 回落 VALUE | 增评分字段/接分析层 schema 时：做 StockScoreCodec + 单一字段清单 |
| P2 | strategy/app | `ScoringSignalProvider` 混评分/cache/交易后处理，5 个 telescoping 构造；ChatAgent 2259 行/18 依赖；SchedulerModule 静态 Container.get | 下一次在这些文件加功能前：先抽一个可单测协作者（ScoreCacheStore / ChatDiagnosisCommands / SchedulerTasks） |
| P2 | app | 后台虚拟线程 Executor 各自 new，有的不 close；Auth 为 handler 手写 3 种语义 | 增后台入口/模块前：容器托管共享 executor；Route 级 auth metadata 统一 filter |
| P2 | infra | DocumentKnowledgeIndex 的 `search`/`documents_fts` 是第二套死检索（真实走 DocumentChunkStore）；WebToolsService 保留 LlmTool 第二 DTO | 动 RAG/搜索契约前：删死 search/FTS 维护，WebToolsService 直接返回 ToolDef |
| P2 | kernel/market | `CollectSettings` 住 kernel，@Symbol 默认值与常量双份；LLM default 同样多处字面量 | 增采集源/改默认时：迁 `market.collect`，默认值单源注入；版本/toolchain marker 用脚本 single-source |
| P3 | docs | 跨语言 doc API 路径、版本 marker、历史计数无自动门禁 | 新审计/发布前：extract route 对拍门禁（allowlist）与版本 bump 脚本 |

## 4. 健康面（后续请保持）

- **依赖方向**：主源 import 与 jeno 依赖一致，无环；kernel 主源只依赖 freeway-commons。
- **工具治理不变量**：ToolDef 唯一形状/强校验；PermissionEngine 只判定、ToolRuntime.preflight 单一路径；
  审批记忆/循环守卫共用 CanonicalJson。修 MCP 问题必须沿用这条路径，不能另起 bypass。
- **数据布局/原子写/时间**：`DataLayout`、`AtomicWrite`、`ConfigFile`、CanonicalJson、TimeUtils 单一口径。
- **诊断契约**：RoleCatalog/RoleSpec/PipelineContract 双向测试；FORMAL/ALL 隔离默认安全。
- **PIT/缓存**：asOf QFQ、factor>0、score/panel key、calibration/universe/data revision 都在 key/校验里。
- **测试**：`check-structure.sh` 10 组 + scripts tests + frontend vitest/tsc/lint；新增回归都先用现有
  结构测试锁定，不新增维护成本高的 mock 系统。

## 5. 建议的后续顺序（如果继续）

1. 只做有明确使用者触发的 P1：MCP approval 或 diagnosis 统一入口（二选一，不要同时大改）。
2. 接新策略插件前做 strategy policy/assembly 单一入口；否则不会影响现有 5 个插件。
3. 接新评分字段前做 StockScoreCodec；接新后台入口前做 managed executor。
4. 巨型类按“加功能前先拆一个协作者”处理，禁止为了拆而拆。
