# Freeway Harness

**AI-powered A-share stock analysis platform with LLM diagnosis, quantitative strategies, and portfolio backtesting.** Stack: Java 25+ (Freeway IoC), Vue 3 + Vite 8 + TS frontend. Web-only（picocli CLI 已移除，脚本化走 HTTP API）。

## Project

- **Owner:** `com.jujin8.freeway:free-harness-parent:0.1.3` (Maven multi-module)
- **Backend entry:** `free-harness-app/.../AgentApp.main()` — IoC container with `AppModule` + `DbModule` + `DataModule` + `AnalysisModule` + `SchedulerModule` + `FlowModule` + `HttpModule`
- **Frontend entry:** `free-harness-frontend/` — Vue 3 + Vite 8 + naive-ui + Pinia + vue-router
- **Config:** `~/.free-harness/config.json`（经 `AgentConfigLoader` 装配，缺省 `HARNESS_DATA_DIR` 可重定向）

## Config

```bash
# LLM（诊断必需其一；其余可选）
LLM_API_KEY | DEEPSEEK_API_KEY   # LLM key（DEEPSEEK→LLM 自动补全）
LLM_BASE_URL                     # default https://api.deepseek.com/v1
LLM_FAST_MODEL | LLM_DEEP_MODEL  # default deepseek-v4-flash / deep-v4
LLM_FAST_TEMPERATURE             # analyst/debate 采样温度 (0.4)
LLM_FAST_MAX_TOKENS              # fast 模型输出上限含 reasoning (16384)
LLM_THINKING_MAX_TOKENS          # PM 决策输出上限 (32768)
LLM_MAX_CONCURRENCY              # 进程级并发闸门 (4)
DIAGNOSIS_DEBATE_ROUNDS          # bull/bear 辩论轮数 0-4 (0 = 跳过辩论)
DIAGNOSIS_TIMEOUT_MINUTES        # 整跑预算 (25)
NOTIFY_WEBHOOK_URL               # 企业微信通知（WebhookClient）
HITHINK_FINANCE_API_KEY          # 同花顺官方源（2s 限流）
MCP_APPROVAL                     # MCP 外部工具审批语义 (ask|allow)
```

**Config provider = app entry point.** `AgentConfigLoader`（`AgentApp.main` 经 `.config(...)` 接入）是唯一 provider：产出完整 `AppConfig`——合并 `~/.free-harness/config.json`（嵌套键摊平 + UPPER_SNAKE 别名）、框架级联（profiles → `FREEWAY_*` env → CLI）与 api-key 补全。所有层经 `@Value`/注入消费容器配置，**没有任何层 import 配置类**。解析级联在 `app/ConfigBootstrap`（`sysprop → FREEWAY_` sysprop → env → `FREEWAY_` env → config.json`），供 `AgentConfigLoader` 与容器装配前的预检门（`AppModule`/`AnalysisModule`/`AgentApp`）共用。

## Commands

```bash
mvn install -DskipTests                      # build everything
mvn test                                     # all tests (live API, no mocks)
mvn -pl free-harness-app test -Dtest=XxxTest  # single test
mvn -pl free-harness-app exec:java -Dexec.mainClass=com.jujin.harness.app.AgentApp  # run backend (random port → ~/.free-harness/runtime/http.port)
mvn -pl free-harness-app package -DskipTests && java -jar target/free-harness.jar

free-harness-app/release/bin/free.sh  # TUI 终端客户端（发行包内，或 java -cp jar tui.TuiMain）（agent 全流程：对话/审批/诊股/回测/账本）
cd free-harness-frontend && npm install && npm run dev  # frontend :3000, proxies /api → discovered backend port
./scripts/build-frontend.sh                # 一键构建前后端一体 free-harness.jar
mvn -pl free-harness-data compile       # build the data module alone
```

## Architecture

| Module | Role |
|---|---|
| `free-harness-data` | Unified data layer (四合一: POJO/SPI + HTTP clients + storage + adapters + orchestration) |
| `free-harness-strategy` | Quantitative scoring (BatchScoreEngine, FactorEngine, StrategyDef) + built-in strategy plugins (momentum/value/garp, self-contained params per strategy) + strategy-agnostic runtime (`ScoringSignalProvider`, `TradingStrategy`+capabilities, `StrategyDescriptor`, `BacktestPlans`, `ExitRule`, `KlineMarketDataAccess`) |
| `free-harness-analyst` | LLM diagnosis engine: 7 role analysts, debates, DAG (35 nodes — light runs 23; full runs 26 at default debate rounds 0, 31 at 2) |
| `free-harness-backtest` | Portfolio backtesting engine + plugin host (`StrategyPlugin`/`StrategyPluginRegistry`/`BacktestPlan`) |
| `free-harness-app` | HTTP handlers + AgentApp.main() — umbrella module |

**Dependency chain:** `data ← strategy` · `data ← analyst`（技术指标工具在 `data.indicator`，analyst 不依赖 strategy） · `data+backtest ← strategy`（内置插件驻留 strategy 模块，backtest 不依赖 strategy） · `all ← app`（`BatchDiagnosisService` 等跨域编排服务驻留 app/analysis）。策略插件经 `b.contribute(StrategyPlugin.class)` 注册，`AnalysisModule` 显式委托 `new BuiltinStrategyModule().bind(b)`——**不能用 `@SubModule`**（freeway 1.5.7 实测子模块的 `b.contribute(...)` 不排空，registry 注入空表，2026-11-06 回测 Job 化时发现）。

**Data layer:** 统一 HTTP 门面 = `com.jujin.harness.data.http.AgentHttpClient`（单例、无状态；重试仅 IOException、charset per-request、超时挂 HttpRequest、限流由客户端调用；`RequestOptions` 提供 per-request 重试/编码覆盖）。两套采集模式 — (a) 直接客户端 (own HTTP/TCP)，(b) `SourceAdapter` SPI → `DataFeed` → parallel collect + failover chain + health-aware routing。20 adapters registered in `DataModule`（`TickFlowKLineAdapter` commented out, needs API key; `Mootdx` removed — TDX public servers 半废空返回; `FuyaoClient` removed — source 403/404, concepts 由东财 `ConceptBlocksAdapter` 接管; `HiThinkSignalAdapter` = 同花顺官方龙虎榜+异动, cred 8 压过东财; `HiThinkQuoteAdapter`/`HiThinkKLineAdapter` = CN 行情/日线替补; 需 `HITHINK_FINANCE_API_KEY`/`hithink.apiKey`, 2s 限流）。CN 日线 = **raw 原始价 + 复权因子表**（V2，见 `docs/data-layer-v2.md`）：`DataCollector`/`DataBackfillService` 用腾讯 day(raw) 写入 NONE 口径，切换时用存量 qfq 比值生成每日因子（`factor=qfq/raw`，与腾讯/同花顺官方 forward 实测 100% 一致）；读取侧 `KlineStore.query(..., adjust)` 本地计算复权价（口径自控），消费方显式 QFQ（评分/回测/诊断/图表）；`corporate_events` 开放事件表支持任意事件源（hithink/手动 POST `/api/data/factors/{code}`）经事件法生成因子；存量 QFQ 双轨直读过渡。腾讯封禁时对无基准代码回退 Baidu（前复权标 QFQ）；周/月线 100% 由日线派生。全部源限流：腾讯 500ms+熔断、Baidu 500ms、东财 1s、hithink 2s，`ratelimit.*` 可配置。`TradingCalendar` 启动时经 `HiThinkCalendarSync` 用官方交易日历同步 CN 休市覆盖层（含周末补班，静态表 2022-2027 兜底）。东财 `push2.*` 子域间歇被 CDN 拦——所有东财客户端走 `EmRateLimiter`(1s)；板块采集 `SectorDerivedService` 用腾讯行情 API（qt.gtimg.cn）从成分股价反推，作为可靠兜底。

**Diagnosis:** DAG from `stock-diagnosis.json` (35 graph nodes; executed: light 23, full 26 at default debate rounds 0 / 31 at 2). 2 modes: light (23 nodes — collect → 7 analysts (low-weight roles pruned per style) → quality_gate → manager → assumptions → observer → plan → trader → completeness → pm) and full (26 nodes at default: adds catalyst + 2 risk rounds; debate rounds 1-4 add bull/bear pairs + the neutral referee). Observer runs in BOTH modes (too valuable to drop in light). Each risk round is ONE call producing all three stances (aggressive/conservative/neutral), not three calls. Mode is `light` or `full`; any other value runs full. 7 role analysts（`AnalystRegistry`）：Market(技术) / Fundamentals(基本面) / Sentiment(情绪) / News(新闻) / Policy(政策, CN) / Lockup(解禁, CN) / HotMoney(游资, CN)，另有 CatalystHunter/AssumptionExtractor 辅助节点。The per-node key contract lives in `dag/PipelineContract` — mode-aware and the single source of truth for what each node writes; `CompletenessGate` measures a run against its own mode's expectations. Debate rounds are configurable (`DIAGNOSIS_DEBATE_ROUNDS`, 0–4, **default 0 = bull/bear debate and neutral referee skipped**; the graph defines 4 gated rounds, mode_gate_1 routes rounds=0 straight to the observer). Observer runs in every mode/round config; risk rounds are fixed at 2 (`PipelineContract.RISK_ROUNDS`).

## Concept model（agent 概念，2026-11-05 起）

| 概念 | 落点 |
|---|---|
| **Harness**（怎么跑 + 持有能力池，×1） | freeway 容器+既有装配；能力池=`data.ability.AbilityRegistry`，守卫调度=`data.tools.ToolRuntime`（PermissionEngine 裁决 + ToolLoopGuard 循环守卫，唯一工具出口） |
| **Ability**（领域本事 + 何时用，×N） | 工具型 `data.ability.Ability`（tools()，进 LLM 工具面）+ **分析型 `data.ability.AnalysisAbility`**（analyze()，可被定向追问；2026-11-06 路线 B 阶段 1）。工具池 11 组：quotes/portfolio/diagnosis-history/backtest/invalidation/data-router/market-data/web-research/mcp-external/memory/orchestration；分析池：7 个角色分析师（`AnalystAnalysisAdapter`）。chat 选 10 组（含 memory），research-manager 选 orchestration+三组（agent 模式另加 quotes） |
| **Tool**（对模型露出的动作，×M） | `data.tools.ToolDef` 唯一形状；`LlmClient.chatWithTools` 收 `List<ToolDef>` |
| **Agent**（= 选择结果，非容器，M:N） | `data.ability.AgentSpec`（abilityIds + deniedTools）；首实例 `research-manager`（ResearchManager 经 `registry.resolve(spec, Bindings)` 取工具面）。词表外注：`*Manager`（ResearchManager=管线节点、AccountDbManager=文件连接器）不入 Ability/Tool 词表；"memory" 三义已划界（MemoryStore=长期沉淀 / ChatSessionStore=对话原始流 / DiagnosisMemory=per-ticker 复盘） |

新能力接入：实现 `Ability`（id/title/whenToUse/tools）→ DataModule contribute → 需要它的 AgentSpec 加 id。工具调用一律走 `ToolRuntime.dispatch`，不要自己 if/else 分发。详见 `docs/agent-upgrade-assessment.md` 五·补4。

## Package Map

```text
free-harness-data/src/main/java/com/jujin/harness/data/
├── *.java        POJO/值类型门面 (Market, StockIdentity, TickerNormalizer/Resolver, KLineBar,
│                 GlobalQuote, DataLayout, AtomicWrite, TradingCalendar…) + 编排 (DataModule, DataFeed)
├── model/        DataTopic/DataItem/DataCategory
├── spi/          SourceAdapter/DataSpec
├── client/       数据源客户端 + 限流器 (Tencent/Sina/Baidu/EastMoney/HiThink/TickFlow/Cninfo…)
├── http/         统一 HTTP 门面 (AgentHttpClient + RequestOptions)
├── adapter/      20 个 SourceAdapter（fallback 优先级注册）
├── service/      业务服务 (AlertService, StockInfoIndex, QuoteService, SectorDerivedService…)
│                 + 数据能力 (QuotesAbility, MarketDataAbility, DataRouterAbility)
├── db/           存储与采集 (KlineStore, DataCollector, AccountStore, AgentDatabases, 迁移类…)
│                 + 账户能力 (PortfolioAbility, InvalidationAbility)
├── ability/      Ability SPI + AgentSpec + 两能力池
├── tools/        ToolDef/ToolRuntime/PermissionEngine/ToolLoopGuard（守卫调度）
├── indicator/    技术指标工具 (TechnicalSummary, VolumeProfileEngine…)
├── store/        LocalDataStore/DataSession
├── memory/       MemoryStore/MemoryAbility（agent 长期记忆）
├── web/          web 检索沉淀 (WebToolsService, SearchChain, SsrfGuard, DocumentKnowledgeIndex…)
├── mcp/          MCP 外部工具 (McpToolsService/McpClientProvider)
├── screener/     StockScreener 实现
├── handler/      DataHandlers (HTTP 路由)
└── bootstrap/    MarketDataBootstrapService/FirstBootInitializer

free-harness-analyst/src/main/java/com/jujin/harness/analyst/
├── *.java        引擎门面 (AnalyseGraph, DiagnosisResult, LlmClient/Default…)
├── dag/          DAG 内部 (PipelineContract, CompletenessGate, DiagnosisInterceptor)
├── store/        DiagnosisStoreV2, DiagnosisSearchIndex, DiagnosisHistoryAbility, DiagnosisBrief
├── memory/       DiagnosisMemory（per-ticker 诊股复盘）
├── ability/      ResearchOrchestrationAbility（编排工具面）
├── prompt/       DiagnosisPrompts, ReportGenerator, SearchRouter, TokenCounter
├── analyst/      7 分析师 + AnalystAnalysisAdapter（分析型能力适配） + CatalystHunter/AssumptionExtractor
├── debate/       DebateBullBear, DebateNeutral, DebateRisk, Observer
└── manager/      ResearchManager（orchestration 能力驻 ability/）

free-harness-app/src/main/java/com/jujin/harness/
├── app/          AgentApp, AgentConfigLoader, ConfigBootstrap, MetricsCollector
├── analysis/     AnalysisModule + BacktestJobService/WeightCalibrationService/DataPackService
│                 + handler/（~14 handler 组）
├── chat/         ChatAgent, IntentClassifier, ChatSessionStore, ChatHitlStore, ChatHandlers
├── profile/      ProfileGuidanceAgent, StyleMatcher, StyleBasedStockPicker, UserProfileStore
├── scheduler/    SchedulerModule（6 个每日任务）+ SchedulerAdmin
├── tui/          TuiMain（JLine 3 终端客户端）
└── tools/        MigrateH2ToSqlite（运维工具）
```

## API Quick Reference

路由分驻 DataModule / AnalysisModule / AppModule 三处 handler 组——精确参数以 grep `Route.get/post/delete` 为准：

- **行情/数据（DataModule）**：`GET /api/quote/{code}`、`/api/quotes/batch`、`/api/quote/{code}/kline`、`/api/cn/indicator/{code}/{name}`、`/api/screen`、`/api/sectors/{trend,acceleration}`、`/api/datafeed`、`/api/alerts`（+POST、`/api/alerts/remove`）、`/api/watchlist/{market}`、`/api/watchlist/overview/{market}`
- **数据运维（DataModule）**：`/api/data/{collect,stats,freshness,coverage,readiness}`、`POST /api/data/backfill`（+progress、DELETE）、`POST /api/data/periods/rebuild`、`POST /api/data/factors/{code}`、`/api/data/events/{sync,import,audit}`
- **账户与工具面（DataModule）**：`/api/accounts`（+`/{id}`、`/{id}/watchlist`）、`/api/tools`（观测能力池/工具面）、`/api/tools/mcp/{servers,status,reload}`、`/api/scheduler/{status,trigger/{name}}`
- **诊断（AnalysisModule）**：`GET /api/analysis/{code}`、`/{code}/stream`（SSE）、`/{code}/latest`、`/{code}/history`、`/{code}/trend`、`/{code}/report`、`POST /{code}/rerun`；批量 `/api/analysis/batch/{market}`；`/api/diagnosis/search`（FTS）
- **批量评分与回测（AnalysisModule）**：`/api/batch/{run,status,scores,recommendations}`；`POST /api/backtest/run`、`GET /api/backtest/jobs`（+`/{id}` 凭据跨重启）、`/api/backtest/latest`、`/api/backtest/calibrate`（+`/{id}`）、`/api/backtest/batch/{market}`
- **组合与记忆（AnalysisModule）**：`/api/portfolio`（+`POST /api/portfolio/execute`）、`/api/memory`（+`/{code}`、`/{code}/reflect`）、`/api/invalidations`、`/api/compare`、`/api/pulse/{code}`、`/api/sentiment/{market}`、`/api/search`、`/api/dag`、`/api/analysis/stats|latest|health`、`/api/health/all`
- **对话与画像（AppModule）**：`POST /api/chat`、`/api/chat/history`、`/api/chat/session`（DELETE）、`POST /api/chat/hitl/respond`（审批恢复）、`/api/profile`（+`/api/profile/guidance/{start,answer,confirm}`）、`GET /api/metrics`、`GET /api/events/stream`（SSE）、`/api/admin/{export,import}-datapack`
- 基础设施：`GET /healthz`（HealthFilter 聚合各 HealthCheck）

## Conventions

- **Freeway IoC wiring:** `ModuleEx.bind(Binder)` — `b.bind(Iface.class).to(Impl.class)`, `b.contribute(Route.class).add(Route.get(...))`, `b.contribute(RuntimeHook.class).add(...)`. `@Inject` constructors；Binding 只有两态：`.to(Class)`（构造注入够用时的首选）与 provider `.to(c -> ...)`（混入普通值/按配置分支/已有实例/延迟装配——freeway **没有 `.to(instance)`**）。`List<T>`/`Map<String,T>` 消费 contribution（`Extension<T>` 不可注入）；`Container` 不可注入（只经 RuntimeHook/provider 获取）。经 `.to(Class)` 绑定的类构造器一律标 `@Inject`，不赌 freeway 的无参/最多参回退。
- **Logging:** SLF4F → JUL (java.util.logging). Config file at `free-harness-app/src/main/resources/logging.properties`. Root INFO; `com.jujin.freeway`=WARNING; `com.jujin.harness`=INFO. DEBUG ↔ FINE.
- **Tests:** Real integration tests (live APIs, no mocks/stubs). Spread across modules: `free-harness-app` (`app/`, `profile/`), `free-harness-analyst`, `free-harness-backtest`, `free-harness-strategy`, `free-harness-data`.
- **Storage:** SQLite 多库（2026-11-07 layout 定稿 + registry.db 取消 + users/ 层摊平）+ **两层所有权**（app 级 `HARNESS_APP_DIR` 机器共享 / 用户级 `HARNESS_DATA_DIR` per-OS-user，缺省 `~/.free-harness`；所有路径经 `data.DataLayout` 单一真源）：**app 级 `<install>/data/market.db`**（公共/可再生：kline_*/factor_daily/fin_data/corporate_events/universe/data_coverage，1.9GB 不按 OS 用户复制）+ **app 级 `experiments.db`**（agent 级实验闭环：backtest_runs + invalidation_tickets——一个 agent 服务所有 OS 用户）+ **app 级 `backups/`**（fundamentals 等派生备份）+ **app 级 `memory/`**（agent 记忆分片）+ **用户级 `accounts/{id}.db`**（每账号**全态**：account_info 元数据（原 registry.db accounts 行）+ account_state 现金 + watchlist/holdings/trades——cindy 模式文件即账号，**目录扫描即注册表（`AccountDbManager.storedIds`），没有独立 registry.db，也没有 users/ 层**，原子性由同文件事务保证）+ **用户级 `sessions/`**（对话会话落盘，原名 chat/）+ **用户级 `diagnosis/search.db`**（诊断 FTS 派生索引，JSONL 是真源可重建）。改名/拆库/吸收迁移启动自动执行（migrateLayout 先于 initDataDirs——顺序反了 migrateDir 的"目标不存在"守卫会失效；ATTACH 逐表 DDL+数据复制→行数校验→旧库留档；registry.db 经 `RegistryAbsorbMigration` 分发后留档 .absorbed.bak，旧路径陈旧副本防复活）。路由：主库注入=market.db，实验库经 `AgentDatabases`，账号库经 `AccountDbManager`（直收 accounts 目录）。id 安全校验拒路径穿越。

**Multi-account:** `AccountStore`（data 模块；账号库五表：account_info / account_state / account_watchlist / portfolio_holdings / portfolio_trades + market.db 的 universe）。账户绑定 investStyle（诊断风格随账户）；**universe（采集域，bootstrap 全市场同步）与 account_watchlist（用户自选）语义分离** — 采集/评分/新鲜度吃 universe，诊断面吃账户自选。`PortfolioService` 按账户记账，成交=trade+holdings+cash 单事务。API `?account=` 缺省 default 账户；账户 CRUD 走 `/api/accounts`。Scheduler `auto_diag` 逐账户×各自风格×各自自选。
- **Release:** `scripts/build-release.sh vX.Y.Z` → 前端构建+jar+assembly 发行包（tar.gz/zip）+ 版本锚定 setup.sh；`curl|bash` 安装器含 java 检查/配置骨架/`--with-systemd` 可选注册。数据与程序分离（升级只覆盖 bin/）。
- **Stock identity:** `StockIdentity(code, name, market)` → `StockInfo` (Exchange, Board, area, industry, conceptTags)。`StockInfoIndex`（~6000 CN 股票，5 段式搜索）+ `StockInfoEnricher`（缓存/持久层；在线源已废，concepts 由东财 `ConceptBlocksAdapter` 提供）。`TickerNormalizer` canonizes A-share (6-digit) codes, `TickerResolver` 中文名/简称→代码; 港股/美股已移除。
- **Investor profiles:** 4 profiles (momentum/value/garp/quant). `InvestStyleProfile` hard-caps max position.
- **LLM clients:** `FastLlmClient` (analysts + debate/risk + trader, default 16K output tokens), `DeepLlmClient` (plan/catalyst/observer/neutral, 16K), `ThinkingLlmClient` (PM final, 32K + reasoning). Shared process-wide concurrency gate + 429/5xx backoff via `LLM_MAX_CONCURRENCY` (default 4). Retries centralized in `LlmClientDefault`（429/408/5xx 指数退避 + Retry-After + 空/解析失败重试，单次调用最多 3 发；analyst 节点不再各自重试——审计 2.3 叠加重试放大最坏成本；失败文案"暂不可用"）。Configurable via `LLM_API_KEY` (fallback `DEEPSEEK_API_KEY`), `LLM_BASE_URL`, `LLM_FAST_MODEL`, `LLM_DEEP_MODEL`. Unparseable/truncated LLM output fails loudly; collect/plan/trader/pm failure aborts the run (never persisted/cached).
- **No secrets in code.** All API keys and URLs via env vars or `~/.free-harness/config.json`.
- **Frontend:** Vue 3 Composable API + TypeScript（naive-ui / lightweight-charts / pinia / vue-router）。4 Pinia stores (market, diagnosis, ui, notification). 6 routed views (Home/Chat/Backtest/Batch/Sector/Settings, lazy-loaded)；个股诊断不是独立路由——HomeView 内嵌 `DiagnosisPanel.vue`。Dev server proxies `/api` → discovered backend port (`runtime/http.port`)。

## Supplemental Documentation

- `STORAGE.md` — 数据模型全貌：目录布局、SQLite schema、缓存 JSONL 格式、文件生命周期
- `docs/data-layer-v2.md` — CN 日线 raw+复权因子 V2 设计
- `docs/strategy-design.md` — 策略与回测架构：三策略、因子体系、标定流程
- `docs/configuration.md` — 全量配置参考（LLM/诊断/HTTP）、默认值与 provider 解析
- `docs/agent-upgrade-assessment.md` — agent 化路线评估与各阶段落点

## Notes

<!-- Quick scratchpad — add ephemeral findings here without editing the rest. -->

- **registry.db 取消（2026-11-07）**：注册表概念消灭，行全部分发——accounts 行 → 各账号库 `account_info` 表（文件即账号，`AccountDbManager.storedIds()` 目录扫描即注册表，`AccountStore` 不再有 userDb 依赖）；backtest_runs + invalidation_tickets → app 级 `experiments.db`（agent 级实验闭环，经 `AgentDatabases` 替代已删除的 `UserDatabases`）；diagnosis_fts 不迁移（派生索引，JSONL 真源，首搜自动重建）。一次性迁移 `RegistryAbsorbMigration`（VACUUM INTO 快照 → 逐表写入→行数校验→删源行 → registry.db 留档 .absorbed.bak 后删除；INSERT OR REPLACE 幂等，失败下次启动重试）。**陈旧副本防护**：吸收完成后旧路径 `store/sqlite/registry.db` 若还在（拆库时代残留），migrateLayout 会因 users/registry.db 已消失而把它搬回来 → 二次吸收会复活已删账号；防护 = 见到 `registry.db.absorbed.bak` 即把旧路径文件归档 .stale.bak 不吸收。
- **布局命名定稿（2026-11-07，评估落地）**：三处名实分裂修复 + 两层摊平——① `MemoryStore` 曾硬编码 `dataRoot/shared/memory`（与 `DataLayout.memoryDir()`=app 级 memory/ 分裂）、`ChatSessionStore` 曾硬编码 `appDir/users/chat`（`chat/` 目录永远是空的）、fundamentals 备份游离在 `dataRoot/db/backup`（`db/` 撞已废弃旧库目录名）：现统一走 DataLayout（memory/、**sessions/**（chat 改名，内容是 sess_*.json 名实更符）、**app 级 backups/**），migrateLayout 自动搬运旧目录；② **users/ 层取消**——registry.db 取消后该层只剩 accounts 一个子目录，且 dataRoot 本身 per-OS-user 再叫 users/ 语义重复，`users/accounts/{id}.db` 摊平为 **`accounts/{id}.db`**（migrateDir 迁移，users/ 留档）；③ `state/` 并入 `runtime/`（双易失目录边界只是实现巧合；顺带修 TencentRateLimiter 硬编码 `user.home/.free-harness/runtime` 不吃 HARNESS_DATA_DIR）；④ **启动顺序教训：migrateLayout 必须先于 initDataDirs**——initDataDirs 先建新目录会让 migrateDir 的"目标不存在"守卫永不触发，旧数据搬不过去；⑤ 测试卫生：RuntimeHookOrderingTest 整容器启动曾把真库写花（实测污染出 `shared/experiments.db`），已加 `harness.data.dir`/`harness.app.dir` 沙箱，回归期间真库零触碰。保留不改：market.db（市场域名可辩护）、experiments.db、documents.db、HARNESS_APP_DIR（改名收益低于部署成本）、`.bak-*` 后缀约定。

- **value 门禁复核**（2026-11-01）：价值策略三层门 = 质量门 `GateService.valueQualityPass`（ROE>0 / ROE 连续两期为负拒 / 净利 YoY 跌幅>30% 出现两次拒 / opCFps÷eps≥0.3 / 资产负债比≤10）+ 入场评分门（原 `valueScore≥55`、`valuationScore≥55`、`fund≥40`）+ 走势门（不接价跌量增/出货日/只在更低价接回）。**实测**：① 质量门不是瓶颈 —— 只改跌幅回看窗口（16→4 季）回测指标逐位相同（−5.05%/43 笔不变）；② 入场评分门只在分数压缩的近期 regime 卡人（2026-10-30 全市场 valueScore 最高 58.2、≥55 仅 7 只 = 0.13%，22 个月只成交 43 笔），放宽到 45/45 后 2025-01~2026-10 收益 −5.05%→**+3.83%**、清仓胜率 50%→80%、回撤 17.4%→20.2%；③ 但 2023/2024 基线本就成交 24/32 笔，放宽后仅 −16.26%→−16.81% / −8.56%→−9.84%（基准 −10.37%/+12.20%）——**放宽门禁不是收益来源，价值策略在 2023-2024 无边际**；④ 批次 value 池口径（`valueScore≥45 & fund≥40`）与策略入场门不是同一口径，评分榜不能当可买清单；⑤ `valueQualityPass` 第 2 条（ROE 连续两期为负）在第 1 条之后不可达，属死代码。标定旋钮：`-Dvalue.entryValueMin/-Dvalue.entryFundMin/-Dvalue.valuationMin/-Dvalue.entryPct/-Dvalue.gateDeclineQuarters`（默认 45/40/45/0/16）。

- **value 选股门禁：价值类标的画像**（2026-11-01）：旧口径只用综合分（valueScore≥45 / valuationScore≥45 / fund≥40）做阈值，池子里混着「便宜但没分红的高估值故事股」与「一次性便宜、盈利在下滑」的票 —— 2023 −16.3%、2024-01~2026-10 −24.3%、2025-01~2026-10 +3.8%，全部跑输基准。新增**资产类别门禁** `GateService.valueClassPass`（回测走 `TradingStrategy.factorsPass` 新钩子，批量评分走 `BatchFactorPipeline` 同一函数）：① 便宜度（1−PE强度 与 1−PB强度 的均值）≥ **60**（≈PE≤15 / PB≤2.2）；② 股息率 ≥ **1%**（DIVIDEND 强度≥20，缺失即不合格）；③ 不是高估值故事：PS 强度 ≤ **65**（≈PS≤3.2）；④ 盈利质量底线 ROE 强度 ≥ **15**（≈ROE≥6%）。旋钮 `-Dvalue.class{On,Cheap,Div,PsMax,Roe}`，`-Dvalue.classOn=0` 回旧口径。**实测（同一套数据与门禁，仅差这一层）**：2023 **−7.14%**（基准 −10.37%，超额 +3.2pp，回撤 17.8%）；2024-01~2026-10 **+49.42%**（基准 +16.05%，超额 +33.4pp，Sharpe 0.67，回撤 19.8%）；2025-01~2026-10 **+28.98%**（基准 +3.43%，超额 +25.6pp，回撤 20.1%）。**两个副作用**：① 每交易日入池只剩 31–105 只（旧 ~1000），跌穿 `MIN_BATCH_COVERAGE=400` → 批量快速路径回退到逐股串行，单轮回测从 1 分钟变 12 分钟；② 批量评分的价值池同口径缩小，评分榜终于等于可买清单。

- **批量评分路径的复权口径事故**（2026-11-01 发现并修复）：`BatchFactorPipeline` 用 `KlineStore.batchQuery()` 直读库内**原始价**（CN 日线存 NONE，`batchQuery` 从不套因子表），而 `FactorEngine`（逐股路径）走 `query(..., QFQ)` 套 `factor_daily`。于是同一策略在两条流水线上算出**不同因子、不同排名**：同一配置 2024-01~2026-10，QFQ 路径 **+49.42%** vs raw 路径 **+1.72%**；2023 **−7.14%** vs **−11.04%**。批量评分榜（`/api/batch/scores`、每日 TOP10）走的就是 raw 那条，所以**评分榜与回测本来不是同一口径**。偏差量级：2024-06-28 有 63% 的股票因子 <0.99（raw 与 QFQ 差 >1%，平均 0.937），2022-06-30 是 72%/平均 0.886，极端标的 0.18~0.32。**修复**：`KlineStore.batchQuery(market, period, from, to, adjust)` 在 SQL 侧 `LEFT JOIN factor_daily`、Java 侧 BigDecimal 乘回（QFQ 直接乘，HFQ 再除窗口最小因子），`BatchFactorPipeline` 改用它；新增 `KlineAdjustConsistencyTest` 把"两条入口逐根价格相等（±0.0002）且 QFQ ≤ raw"钉成不变量。修复后两路收敛（默认配置 2023 −7.48%/超额 +2.89pp、2024-01~2026-10 +49.42%/超额 +33.4pp）。**连带教训**：2026-11-01 早先那版 24 格参数网格是在 raw 路径上跑的，结论作废（已作废目录 `logs/grid-rawpath-invalid/`），只保留"24 格无一在 2023 超过基准"这一条方向性结论；正式网格在 QFQ 对齐后重跑。

- **只保留 A 股（2026-10-31 多市场移除）**：`Market` 枚举只剩 `CN`（`detect` 恒 CN，新增 `Market.parse` 对旧数据 "US"/"HK" 降级 CN 而不抛）；`TickerNormalizer` 只做 6 位 A 股归一（非 6 位一律空串＝无效代码），`Exchange`/`Board` 删 `NYSE/NASDAQ/HKEX`、`HK_MAIN/US_MAIN` 且对非 A 股代码返回 `UNKNOWN`（不再猜交易所）。**删除的类型**：`HkQuoteClient`/`HkKLineClient`/`UsQuoteClient`/`UsKLineClient`、`YahooKLineAdapter`、`SinaQuoteAdapter`(US)、`SinaKLineAdapter`(US)、`AnalysisMarketHandlers`（美股/港股诊断路由），`TickerNormalizer.toSourceUs/toYahoo` 与 `TencentQuoteClient.parseGlobal`、`NewsClient` 的 Yahoo RSS 通道一并删除；**下架的接口**：全部 `/api/us/*`、`/api/hk/*`（行情/批量/K线/指标/自选/诊断 SSE）。`DataCollector.collectAllMarkets{,Force}` 只剩 CN 全量；前端去掉市场切换与美股/港股列、`Market` 类型收成 `'CN'`（localStorage 里的旧 `US/HK` 回落 CN）。**迁移要点**：持久化里残留的 `market:"US"/"HK"`（诊断/记忆/自选）由 `Market.parse` 兜底读成 CN，`data_coverage`/`kline_*` 的 US/HK 行已删（`kline_daily` 50,581 行、10 只自选，删前备份 `store/sqlite/freeway.db.bak-us-removal`；库文件 2026-11-06 改名 harness.db，启动自动迁移）。

- **2026-10-30 补数（本周轮）**：源状态再次恶化且已实测确认 —— 腾讯 fqkline 返回 501 WAF 页（curl 直连）、百度 `hit risk` 403、东财 push2his 一开始通、按频率一封（4 连发即 `000`）；应用内 `DataCollector` 对已有 raw 基准的代码只等腾讯恢复（`fallbackToBaidu` 主动跳过），于是当日 `scope=all&force=1` 全市场 0 收。只有新浪 money 存活，两个新脚本直写库：`scripts/backfill_cn_kline_sina_week.py [TARGET] [PACING] [LIMIT]`（全市场逐股 1.2s；重叠区价格 0.1% 零容忍 + **逐股量纲**手/股探测；只补 `db_max` 之后；写完刷新 `data_coverage` 的 DAILY 行，应用据此判定落后，不写则 `/api/data/*` 与启动补采全瞎）与 `scripts/backfill_cn_index_sina.py`（`kline_index` 5 个基准指数，量纲 /100：新浪给股、库内是手；`IndexKLineCollector` 只走腾讯，源挂时同样补不动）。补完必须 `POST /api/data/periods/rebuild?market=CN`（5533 码约 4.5 分钟），否则周/月线停在旧日期；本次结果 5523/5533 码到 2026-10-30，剩余 10 只是停牌/退市（新浪最新 == 库内最新，非失败）。**两个已知缺口**：① 920xxx（北交所）331 只里只有 3 只有周/月线 —— `PeriodsRebuildService`+`PeriodKlineDeriver` 对 92 前缀无效，属既有缺口；② 新日期无 `factor_daily` 行，QFQ 读取按原样降级（factor=1），窗口内除权的股票会有 1-2% 偏差，等腾讯/事件同步恢复后由 `forceSyncFromRatio`/`syncFromEvents` 自愈。**运维坑**：长任务必须 `setsid` 并写 `~/.free-harness/logs/`——app 进程退出会带走同组子进程，`/tmp` 也可能被系统重启清空（本次 23:28 机器重启过一次）。

- **CN日线源故障与直补脚本**（2026-10-14/15）：腾讯/百度/东财历史K线（push2his）相继不可用（腾讯501、百度403风控、东财时通时堵），仅**新浪 money.finance.sina.com.cn** 存活。应用内三条补数路径全堵：collect 链（腾讯+百度）双死；backfill 新鲜度路径被 `hasQfqBasis` 守卫挡住（Sina 只补无 QFQ 基准的码）；backfill 深源路径仅 `needsDeepen` 走同花顺。直补脚本驻留 `scripts/backfill_cn_kline_sina{,_pass2,_pass5}.py`（新浪→sqlite NONE 口径，只补 `trade_date > db_max` 的缺失日期）。**三个坑**：① 库内 volume 是**混合单位**（部分股票按股、部分按手，如 600519 按手 vs 001201 按股）——必须逐股重叠区探测量纲，固定 /100 假设会误杀 1104 只价格完全正确的股票；② 新浪 money 接口有**惩罚窗口**——burst 并发（≥3 worker 或 ~3req/s 持续）后约 10 分钟内对所有请求返回空 json，慢速（1req/2s）即可绕过，勿重试硬闯；③ 尾部的 `empty` 大半是**停牌/退市股**（新浪本身无新数据），需 `sina最新<=db_max` 甄别而非当真失败。补完日线后必须 `POST /api/data/periods/rebuild` 重建周/月线（异步，GET 同一路径轮询 `{"running":...}`）。

- **审计修复驻留的运行时护栏**（2026-09）：LLM 全局闸门 `LLM_MAX_CONCURRENCY`(4)+429/5xx 退避、`DIAGNOSIS_TIMEOUT_MINUTES`(25) 整跑预算、SSE 断连→`ctx.stop()` 中止（`ClientGoneException`）；collect/plan/trader/pm 失败或 stop → run 抛错不落缓存；诊断入口 `DiagnosisInFlight` 同 (market,code,style,mode) 409；组合回测 `BacktestGuard` 进程级 single-flight + 引擎开跑 `resetRunCaches()`；CN 日线唯一写入方=DataCollector（DataService read-through 亦委托之），口径切换单事务（`KlineStore.transactional`）；周/月线仅由日线派生且派生窗口回补周一/月首+范围删旧自愈，存量修复走 `POST /api/data/periods/rebuild`；调度任务 per-task 互斥 + fixed-delay 每日墙钟重排；HFQ=raw×factor(t)/factor(t₀)；限流器冷却等待全部锁外。

- **Freeway 1.5.7-SNAPSHOT API 映射**（1.5.6 → 1.5.7，2026-10-30）：**唯一编译断点**是 `boot.internal.ConfigLoaderImpl` 改名 `ConfigCascade`（包内纯静态工具，`ConfigCascade.load(loader, args)`）——本项目只此一处，改完即绿。其余破坏面本项目均未触及，逐一核过：`EventBus` 构造改收能力（装配点用 `EventBus.create(container)`）——本项目只 `@Inject EventBus` 并按类型订阅 `MetricEvent`；`AppStartedEvent`/`AppStoppingEvent` 合并为 `AppLifecycleEvent(Container, AppState)`——本项目不订阅生命周期事件（只用 `RuntimeHook`）；`AccessLogFilter` 删除、改由 `freeway.http.access-log.enabled` 让 `HttpModule` 在 `HttpExchangeEvent` 出口写行——本项目不开访问日志；`Scopes`/`DeferScope`/`ScopedCache.Session` 收敛为 `ScopeSession`、`Defer.within` 收成 `Runnable`/`Supplier` 两载、`PathJoiner` 删除（并入 `PathPattern.join`）、`PathPattern.normalizePath`→`normalize`、`ExchangeMetaDefault`→`ExchangeMetaImpl`、`Node.hasMeta/metaAsBool/metaAsNumber/prevNodes` 与 `NamedTaskHandler` 删除、PlantUML 回调改 `PlantUmlSubject`、`CloudEventStats.framesSent`→`framesQueued`——本项目零引用。**语义变更需知晓**：① 入站请求头名统一小写（`Headers.copyOf` 在 context 边界归一，h2 不再保留 `Traceparent` 式大写）——本项目从不在入站侧按名取头，只有出站 `HttpRequest.Builder.header(...)`，无影响；② 404/405/500 错误体统一 JSON（`{"error": …}`，405 仍带 `Allow`）——CLI `CliSupport.get` 与前端 `ChatView` 都按不透明文本回显，实测 `GET /nonexistent` 得 `{"error":"Not Found"}`，无需改；③ `Sql` 子句改字段化渲染（`limit(5).orderBy("id")` 合法、重复子句构造期拒绝、`ON CONFLICT` 的目标必须先于动作、`doUpdateSet` 只收列名）——本项目全裸 SQL（`db.query/execute`），不用 builder；④ flow 的 join 域校验从 `load()` 移入 `Graph` 构造（不可计数的图建不出来）、`GraphSpec.normalize()` 缓存变真、`beginBranch()` 返回可 `commit()` 的 `Branch`——DAG 走 JSON 图 + `PipelineContract`，图仍正常构建（`DiagnosisGraphWiringTest` 绿）；⑤ **flow 新增事件出口**：`FlowModule` 把 `context.eventBus().publish(topic, payload)` 转发为应用 `EventBus` 的 `flow.<topic>`——本项目节点不发 flow 事件（`eventBus()` 零调用），类型化订阅不受影响；⑥ `JsonObject` 标量 getter 现在委托内置 `Coercer`（`getInt("1.5")` 不再抛、`getBoolean` 认 `yes/on/1`）——语义放宽，第三方 JSON 解析处可能少抛错；⑦ `SymbolSource.resolve(SymbolSpec)` 不再是接口默认方法、`SymbolProvider.TIER_*` 数值未变（CLI=0/sysprops=5/env=10/files=20）——`AgentConfigLoader` 的 15/30 自定义层与 `SymbolSource.of(CoercerDefault, providers…)` 写法照旧。验证：`mvn -o clean install -DskipTests` 六模块全绿；离线测试 202 项全绿（data 66 / backtest 8 / strategy 30 / analyst 31 / app 67）；`java -jar free-harness-app/target/free-harness.jar` 以隔离 `-Duser.home` 启动成功（端口落盘、`/healthz`→`{"status":"ok"}`、`/api/health/all` 与 `/api/metrics` 200、静态 `/` 200、`POST /api/data/factors/600519` 事件数组写入并生成 1675 条因子），启动日志无 `UnknownKeysHook` 的未读 `freeway.*` 键告警。

- **Freeway 1.5.6-SNAPSHOT API 映射**（1.5.2 → 1.5.6）：`AppBuilder` 删除、`ModuleNode` 移入 `ioc.internal` —— `FreewayApp` 自身即 builder（`create(...).name(..).config(..).autoDiscovery(..).start()`，单次使用），`Freeway.create`/`Container.of` 只收模块列表。**ordering 引用改为严格校验**：boot 对 `RuntimeHook` 调 `Extension.validateOrdering()`，`before/after` 指向未安装的 id 直接启动失败，跨层引用必须用 `beforeIfPresent/afterIfPresent`（本项目 `DataModule↔AppModule` 的 `app.events`/`data.warmup` 即是）。`DbConfigKeys`/`HttpConfigKeys` 收纳为 `DbModule.ConfigKeys`/`HttpModule.ConfigKeys`，新增 `SchemaMode`（`freeway.db.schema.mode`=auto|validate|off，默认 auto，等价旧 `schema.auto=true`）。`AppConfig` 新增 `keys()`（boot 的 `UnknownKeysHook` 据此对无人读取的 `freeway.*` 键告警，模块经 `KnownKeys` 申报词表）；`Contribution.add(Class)` 现在会触发 `@PostConstruct`（本项目无 `@PostConstruct`，无影响）。其余为内部重构：`HttpUtils`→`HttpHeaders`、`BinUtils`→`Bytes`、`MethodHandleUtils`→`ReflectiveHandles`、`LazyHandler/LazyEndpoint`→`Resolvable*`、`Sql` 支持标量子查询、`RequestBody` 限额构造化。消费侧无编译断点。

- **Freeway 1.5.2-SNAPSHOT API 映射**（相对 1.5.1）：`ConfigLoader` 接口与 `AppConfig.snapshot()` 已删——自定义配置源实现 `AppConfig`（`profiles()`/`providers()`/`close()`），读值统一走 `SymbolSource.resolve`；自定义层挂 `SymbolProvider` 并申报 `order()`（框架层 CLI=0 / sysprops=5 / env=10 / files=20，app 补全层 15、config.json 层 30）。`FreewayApp.of` → `create`；`Binder.install` 删，子模块用 `@SubModule` 注解；`ErrorHandlers.defaultHandler()` → `ErrorHandler.defaults()`；flow `Graph/Node` 访问器去 get 前缀（`nodes()/task()/id()/type()/title()/metaAsString()`）；`JsonObject.getObject` 对"存在但非对象"抛异常（先 `get()` 再 `instanceof` 判断）。env 层只映射 `FREEWAY_` 前缀进 `freeway.*` 命名空间，应用 UPPER_SNAKE 键的裸 env 仅 API key 补全类（经 `ConfigBootstrap`）可达。
