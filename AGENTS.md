# Freeway Harness

**AI-powered A-share stock analysis platform with LLM diagnosis, quantitative strategies, and portfolio backtesting.** Stack: Java 25+ (Freeway IoC), Vue 3 + Vite 8 + TS frontend。入口为 Web 前端与 TUI 终端客户端；脚本化走 HTTP API。

> 本文件只描述**现状**。版本变更史见 [CHANGELOG.md](CHANGELOG.md)，数据布局细则见 [STORAGE.md](STORAGE.md)。构建工具 = **jeno**（版本单一来源 `scripts/tool-versions.env`）；运行于 **freeway 2.0.2**（jeno 仓库 `https://dzb.github.io/freeway/`；2.0.0 适配面：HttpExchange、Row asXxx、JsonUtils.toJson、FlowEngine.run、Contribution.addDeferred、ErrorMapper/HealthResult、EventBus publish/subscribe、StaticResourceMount.withRouteFallback；2.0.1–2.0.2 见 freeway CHANGELOG）。
>
> **维护：** 行为以代码为准；本文与代码冲突时改本文。改路由/工具/计数时，同一 PR 更新本节或改为指向运行时清单（`/api/routes`、`/api/tools`、`/api/roles`）；历史写 CHANGELOG。

## Project

- **Owner:** `com.jujin8.freeway:free-harness-parent:0.1.17` (jeno multi-module)
- **Backend entry:** `free-harness-app/.../AgentApp.main()` — 显式装配 15 个模块：App / Chat / Profile / EventStream / Db / Data / Infra / Diagnosis / Backtest / Portfolio / Ops / Boot / Scheduler / Flow / Http。
- **ACP entry:** `java -jar free-harness.jar acp`（或 `dist/bin/free-acp.sh`）— ACP v1 只读 stdio 宿主：stdout 只出 JSON-RPC，日志 stderr，不装 HttpModule；见 `docs/acp.md`。
**Frontend entry:** `free-harness-frontend/` — Vue 3 + Vite 8 + naive-ui + Pinia + vue-router；首启 `/setup` 准备页（见 `docs/first-run.md`）。
- **Config:** `~/.free-harness/config.toml`（优先）或 `config.json`（HOME 固定 `~/.free-harness`，经 `AppConfigLoader` 装配）；LLM 供应商/模型可在 Web/TUI `/setup` 向导中热更新。

## Config

最小必需：一把 LLM key；其余均有默认值。全量键、默认值与 setup 热更新见 `docs/configuration.md`。

```bash
LLM_API_KEY | DEEPSEEK_API_KEY   # 二选一；DEEPSEEK→LLM 自动补全
LLM_BASE_URL                     # 默认 https://api.deepseek.com/v1
LLM_FAST_MODEL | LLM_DEEP_MODEL  # deepseek-v4-flash / deepseek-v4-pro
LLM_MAX_CONCURRENCY              # 进程级并发闸门 (4)
DIAGNOSIS_DEBATE_ROUNDS          # 0-4 (0 = 跳过 bull/bear 辩论)
DIAGNOSIS_TIMEOUT_MINUTES        # 整跑预算 (25)
NOTIFY_WEBHOOK_URL               # 企业微信通知
SLACK_WEBHOOK_URL                # Slack（可选；与企微双通道）
HITHINK_FINANCE_API_KEY          # 同花顺官方源（2s 限流）
HARNESS_DATA_DIR                 # 市场类数据目录本体（market.db 直接在里面；缺省 <APP_DIR>/data）
```

`MCP_APPROVAL`（MCP 外部工具审批 ask|allow，缺省 ask）与 `HARNESS_ADMIN_TOKEN`（管理端点鉴权）见 Operations。

**Config provider = app entry point.** `AppConfigLoader`（`AgentApp.main` 经 `.config(...)` 接入）是唯一 provider：合并 `config.toml`/`config.json`、框架级联与 api-key 补全，再加最低优先级 `AppDefaultsProvider`（`freeway.db.*`/端口兜底；不写全局系统属性）。解析级联在 `app/ConfigBootstrap`（`sysprop → FREEWAY_` sysprop → env → `FREEWAY_` env → config.toml/config.json`），供 `AppConfigLoader` 与装配前预检门共用。所有层经 `@Symbol`/注入消费容器配置，**没有任何层 import 配置类**；唯一登记例外是 `AppConfigLoader` 引 `freeway.boot.internal.ConfigCascade`（结构门禁第 6 项豁免）。运行时标定旋钮（`value.*`/`aigu.*`/`collect.*`）走 `market.CalibrationSettings`（有意 sysprop-only，`ParameterCalibrationService` 运行期全局改）。

## Commands

前置：JDK 25、jeno（版本与安装 URL 见 `scripts/tool-versions.env`）、Node 22（前端）。根目录 workspace 首次需 `jeno init --ws`。

```bash
./build.sh                                  # 冷启动：按依赖序 build/test/package，非 app 模块发布到 vendor/
./build.sh --skip-tests                     # 跳过测试（CI 用）
jeno build                                  # workspace 内全模块编译
jeno test                                   # 全模块测试（hermetic；live 集见下）
cd free-harness-market && jeno test         # 单模块测试
cd free-harness-app && jeno package --uber  # 前后端一体 uber jar → target/dist/
cd free-harness-app && jeno run             # 启动后端（随机端口 → ~/.free-harness/runtime/http.port）

dist/bin/free.sh                            # TUI 终端客户端
cd free-harness-frontend && npm install && npm run dev  # :3000，代理 /api 到后端
cd free-harness-frontend && npm test && npm run lint && npx vue-tsc -b
python3 -m unittest discover -s scripts/tests          # 研究脚本回归（CI research job）
./scripts/build-frontend.sh                 # 一键构建前后端一体 jar
./scripts/check-structure.sh                # 结构门禁（10 组，含 3b/3c，见脚本）
python3 scripts/walk_forward.py --start 2024-01-01 --end 2025-12-31 --test-days 120
                                            # 固定配置滚动 OOS 评测（不拟合参数；读 ~/.free-harness/runtime/http.port）
```

Windows PowerShell 入口（与 `.sh` 并存，薄封装转发到 Git Bash；`HARNESS_BASH` 可覆盖 `bash.exe` 路径）：
`build.ps1`、`scripts/test-clean-env.ps1`、`scripts/check-structure.ps1`、`scripts/build-frontend.ps1`、
`scripts/build-release.ps1`、运行入口 `dist/bin/free.ps1`/`start.ps1`/`stop.ps1`（转发到同名 `.sh`，
lib 查找兼容仓库与发行包两种布局）。`.sh` 仍是 Unix/CI 唯一真源，不复制业务逻辑。

**构建模型：** 模块间依赖以 jeno 原生坐标解析——本仓模块写 `vendor:0.1.17`（本地仓库由 `build.sh` 按依赖序发布），freeway 写**绝对 source** `https://dzb.github.io/freeway/@2.0.2`（jeno 0.3.5 起描述符可携带 absolute native source，框架无需镜像进 vendor）。`vendor/` 与 `jeno.ws.toml` 都是本机文件、不入库。日常在仓库根跑 `jeno build`/`jeno test` 时，workspace 用兄弟模块的 `target/classes` 代替已发布 jar。

**CI（`.github/workflows/ci.yml`，PR / main push / `v*` tag 触发）四个 job：**
1. `structure` — `scripts/check-structure.sh`（10 组，秒级）
2. `backend` — 安装 jeno（版本读 `scripts/tool-versions.env`）→ `./build.sh --skip-tests` → `jeno test`（全模块 hermetic）
3. `research` — `python3 -m unittest discover -s scripts/tests`
4. `frontend` — `vue-tsc` + `eslint`（0 error）+ `npm test` + `vite build` + **源码哈希/逻辑 chunk 一致**

`live-release.yml`（report-only live 集）仍仅 push `v*` tag 触发，不设定时。
live 集（真实行情源 / LLM / 子进程）由 `HARNESS_LIVE=1 jeno test` 开启；未设时自动跳过。
新增触网或启动子进程的测试**必须**贴 `@Tag("live")` 并带 `HARNESS_LIVE` 门控，否则会进 PR 门禁。

## Architecture

构建侧是 **9 个 jeno 模块**（含 testkit）；运行时 app 容器再拆成 **15 个装配模块**（Project 一节）。

| Module | Role |
|---|---|
| `free-harness-kernel` | 第 0 层共享内核：DataLayout / AtomicWrite / ConfigFile / LlmProviders / DbActivityGuard / FactorPanelRevision / SecretRedactor。只依赖 freeway-commons（JSON/TOML），不依赖任何 harness 模块 |
| `free-harness-agent` | 域无关 Agent 框架：Ability/AnalysisAbility SPI + AgentSpec + 两能力池，ToolDef/ToolRuntime（PermissionEngine + ToolLoopGuard 守卫调度 + 审批预检）+ AgentRunner（批挂起/续跑）+ approval 域模型 |
| `free-harness-market` | 行情数据层：POJO/值类型 + HTTP 客户端 + SourceAdapter 采集 + SQLite 存储（store/collector/cache/migration）+ 市场域能力（quotes/portfolio/data-router…）+ `collect.CollectSettings` |
| `free-harness-strategy` | 评分/因子（BatchScoreEngine/FactorEngine/ScoringProfile）+ 内置策略插件（momentum/value/garp/aigu/aigu2）+ 策略无关运行时（ScoringSignalProvider/TradingStrategy/StrategyProvider/BacktestAssembly/ExitRule/KLineMarketDataAccess） |
| `free-harness-diagnosis` | LLM 诊断引擎：7 角色分析师 + 辩论 + DAG（35 图节点，light/full 两模式） |
| `free-harness-infra` | 非行情基础设施：web 检索（SearchChain/SsrfGuard/DocumentKnowledgeIndex）+ 文档 RAG（DocumentChunkStore/TextChunker）+ MCP 外部工具 + 长期记忆（MemoryStore/MemoryAbility）。依赖 kernel/agent/market，不反向依赖 diagnosis/strategy |
| `free-harness-backtest` | 组合回测引擎 + 插件宿主（StrategyPlugin/StrategyPluginRegistry/BacktestAssembly） |
| `free-harness-app` | HTTP handlers + chat/TUI + AgentApp.main() — umbrella module |
| `free-harness-testkit` | 测试期共享 fixture（TestDbs 临时 SQLite）。只进 `[deps-dev]`，不进运行时依赖链 |

**app 层模块拆分：** AppModule（错误映射/健康/静态前端/metrics）+ ChatModule（`/api/chat`）+ ProfileModule（`/api/profile`）+ EventStreamModule（SseHub + `/api/events/stream` + EventBus→SSE/Webhook 桥）+ BootModule（首启/设置）+ Diagnosis/Backtest/Portfolio/Ops/Scheduler 各域模块——AgentApp 显式全装。**通知 = 受依赖方向约束的共享契约**：`NotificationEvent` 驻 `market.notification`（market/diagnosis 只发布事件）；`WebhookClient` 驻 `infra.notification`（发送基础设施）；webhook 文本映射统一在 EventStreamModule 消费事件后发送。market→infra 反向依赖由结构门禁 3b 钉死。FlowDriver 执行器（DAG 并行 + MDC 传播 + stop 生命周期）驻 AppModule；`FlowDriver@default` 全容器只允许一个贡献者（两个都贡献即启动失败，`FlowDriverWiringTest` 钉死）。SchedulerModule = 8 个每日任务 + 心跳 5 分钟 tick + 自定义研究任务。

**Dependency chain:** `kernel ← agent ← market ← infra ← diagnosis/strategy/backtest ← app`；`market ← strategy` · `market ← diagnosis`（技术指标工具在 `market.indicator`，diagnosis 不依赖 strategy） · `market+backtest ← strategy`（内置插件驻留 strategy 模块） · `all ← app`。策略插件经 `@SubModule(BuiltinStrategyModule)` **声明式注册**；`StrategyPluginRegistry` 注入 `Supplier<List<StrategyPlugin>>` 惰性读（deferred drain 期 eager `List<T>` 构造参数被拒——freeway「仍发布中」守卫），空表检查在 `backtest.plugins.check` RuntimeHook.start（drain 后）。`infra` 承载 web/mcp/memory；market 反向引用 infra 为 0，无环。

**Data layer:**
- 统一 HTTP 门面 = `market.http.HttpClientFacade`（单例、无状态；重试仅 IOException、charset per-request、超时挂 HttpRequest、限流由客户端调用；`RequestOptions` 提供 per-request 重试/编码覆盖）。
- 两套采集模式：直接客户端（own HTTP/TCP）与 `SourceAdapter` SPI → `DataFeed`（parallel collect + failover chain + health-aware routing）。`DataModule` 注册 **17 个 adapter**；`HiThinkSignalAdapter` = 同花顺官方龙虎榜+异动（cred 8，正常时压过东财）；`HiThinkQuoteAdapter`/`HiThinkKLineAdapter` = CN 行情/日线替补，需 `HITHINK_FINANCE_API_KEY`（2s 限流）。
- CN 日线 = **raw 原始价 + 复权因子表**（`factor=qfq/raw`，与腾讯/同花顺官方 forward 一致；详见 `docs/data-layer-v2.md`）：`DataCollector`/`DataBackfillService` 写入 NONE 口径 + 每日因子；读取侧 `KLineStore.query(..., adjust)` 本地计算复权价，消费方显式 QFQ（评分/回测/诊断/图表）；**评分/回测使用 asOf 锚定 QFQ**（`query/batchQuery(..., QFQ, asOf)` = `raw(t)×f(t)/f(asOf)`，t>asOf 不返回；存量 QFQ/HFQ 对 asOf 显式拒绝）；`corporate_events` 开放事件表支持任意事件源（hithink/手动 POST）经事件法生成因子；周/月线 100% 由日线派生（`POST /api/data/periods/rebuild` 重建）。
- 全部源限流：腾讯 500ms+熔断、Baidu 500ms、东财 1s（`EmRateLimiter`）、hithink 2s，`ratelimit.*` 可配置。板块采集 `SectorDerivedService` 用腾讯行情 API（qt.gtimg.cn）从成分股价反推兜底。`TradingCalendar` 启动时经 `HiThinkCalendarSync` 同步官方交易日历 CN 休市覆盖层（含周末补班，静态表 2022-2027 兜底）。
- **DuckDB 分析层（只读派生）**：`<DATA_DIR>/analytics/v1` 的 Parquet 分区 + manifest，由 `scripts/analytics_export.py` 从 SQLite/outputs/store 文件生成；SQLite 仍是唯一事务真源。Java `DuckDbAnalyticsReader` / Python `analytics_read.py` 按 `auto` 源指纹/输出清单新鲜度校验优先读 Parquet，缺失/stale/损坏自动回退 SQLite/JSON/JSONL/gz；分析层数据集 19 = 读取型 18 + 导出账本 `diagnosis_outcomes` 1：覆盖 K线/因子/财务/事件/主数据/行业/宇宙/面板/评分缓存/自定义面板/分钟线/宏观/研报；`diagnosis_outcomes` 仅导出审计、不进读取型 `KNOWN_DATASETS`。**按需预热**（无定时任务）：回测 / 批量评分 / 大批量因子预取 / `/api/screen` 等重入口调 `AnalyticsWarmup` → `AnalyticsExportService.ensureAnalyticsReady`，manifest 缺失/stale 时后台异步触发导出（本次不等待，继续 SQLite）；Python 缺 duckdb 时自动建 `<DATA_DIR>/analytics/venv` 安装。源表修订号 `analytics_source_revision` 触发器（INSERT/UPDATE/DELETE）把 `|rev=<n>` 追加进 sourceFingerprint.extra（`trading_calendar` 复用 kline_daily），补 `universe_history` 同日覆盖等聚合指纹盲区。详见 `docs/analytics-export.md`、`docs/analytics-coverage.md`、`docs/analytics-benchmark.md`。

**Diagnosis 两条执行策略：**
- **PM 编排**（`PmLoopDiagnosis`）— **不跑 DAG**：一次工具循环里 PM 自己决定查什么数据、问哪几个分析师（`ask_analyst` 有次数上限），直接给结论。用于对话诊股（"分析下 X"）。产出 `orchestration=pm-loop`，落诊断账本但**带编排标记**——`existsToday`/`loadToday` 只认 DAG 条目，quick 结果不进批量跳过/当日回显/复盘序列（同日同配置去重）。无投资计划/仓位，缺失效条件 → `degraded`。**禁止用于回测/批量**（必须逐日可复现）。
- **DAG**（`DiagnosisGraph`）— 固定图，用于正式诊断（`/api/analysis/{code}`、自选股每日自动诊断、回测对照）。用户说"深度诊断/完整诊断/出报告/投资计划"时从对话升级到这条路。

**DAG 细节：** 35 图节点；执行数 light 23 / full 26（默认辩论 0 轮），辩论 2 轮时 31。light 路径：collect → 7 analysts（低权重角色按风格裁剪）→ quality_gate → manager → assumptions → observer → plan → trader → completeness → pm；full 增加 catalyst + 2 轮 risk；辩论 1-4 轮增加 bull/bear 对 + neutral referee。Observer 在所有模式/轮数下都跑；每轮 risk 是一次调用产出三种 stance。Mode 只认 `light`/`full`，其他值按 full。7 角色在 `AnalystRegistry`；per-node key contract 在 `dag/PipelineContract`（mode-aware），`CompletenessGate` 按 run 自身模式度量完整性（空白算缺失，summary 列缺失键与质量门失败数；降级文案统一走 `DegradedSignals`）。`DIAGNOSIS_DEBATE_ROUNDS`(0–4, default 0 = 跳过 bull/bear 辩论与 neutral referee)；risk rounds 固定 2（`PipelineContract.RISK_ROUNDS`）。`quality_gate` 硬失败达到 `DIAGNOSIS_QUALITY_ABORT_FAILURES`（默认 4，1–7 钳制）即 `ctx.stop()` + `error_quality_gate` → fatalError。整跑预算经 `DiagnosisRunGuard` 收缩 LLM request timeout 并在超时后阻止重试。chat 的「完整诊断」续句在上一条 assistant 恰有唯一 code 时可走 DAG 直达；`run_diagnosis`/直达路径使用账户 investStyle 并带 account；审批摘要显示 depth/waitSeconds。`run_diagnosis` 异步返回 running 时挂 `DiagnosisChatNotifier` 完成回调：成功/失败后通过 `ChatAgent.appendAsyncDiagnosisMessage` 在发起会话自动追加一条助手消息（同会话 chat run 正忙时最多等约 5s；同步 waitSeconds 拿到结果不挂回调，避免重复；不走 LLM）。`DIAGNOSIS_MODE=agent` 走自由循环（TaskContract 约束，opt-in）。

**诊断角色命名（RoleCatalog 是唯一 id 真源）：**

1. **一个 id 三个派生** — DAG 节点 id = Ability id = ask_analyst 参数 = ctx 键前缀（`id_summary`）；TaskHandler 绑定键 = `@id`（同一串，只差引用符）。
2. **类别前缀只给多成员类别** — `analyst_*`(7) / `debate_*`(8) / `risk_*`(2)；单成员角色与流程节点用裸名（`pm`/`manager`/`observer`/`catalyst`/`assumptions`/`plan`/`trader`/`collect`/`quality_gate`/`completeness`/`neutral_debate`）。
3. **角色目录 ≠ 流程节点目录** — 流程动作无角色身份，不进角色表（常量仍在 RoleCatalog）。

| id（节点/Ability/ask 参数） | prompt 身份 | 中文显示名 | 职责 | 权限 |
|---|---|---|---|---|
| analyst_technical | Technical Analyst | 技术面分析师 | 量价/趋势/多周期技术证据 | 只读+质询接收 |
| analyst_fundamentals | Fundamental Analyst | 基本面分析师 | 财务/估值/盈利质量证据 | 同上 |
| analyst_sentiment | Sentiment Analyst | 情绪分析师 | 情绪与事实背离、极端情绪 | 同上 |
| analyst_news | News Analyst | 新闻分析师 | 事件核验、price-in 判定 | 同上 |
| analyst_policy | Policy Analyst | 政策分析师 | 政策传导链与反向风险 | 同上 |
| analyst_lockup | Lockup Analyst | 解禁分析师 | 解禁/减持/可交换债供给面 | 同上 |
| analyst_hot_money | Hot Money Analyst | 游资分析师 | 主力资金/席位/炒作阶段 | 同上 |
| manager | CHIEF RESEARCH DIRECTOR | 研究总监 | 综合 7 报告立论点、裁决矛盾（ask_analyst ≤3） | 质询权有、决策权无 |
| assumptions | Assumption Extractor | 假设评估 | 提取可证伪假设与失效阈值 | 纯推理 |
| observer | Bias Hunter | 观察员 | 独立挑思维盲区与证伪视角 | 纯推理 |
| catalyst | Catalyst Hunter | 催化事件探测 | 未来 1-6 月催化事件与时间窗 | 纯推理 |
| plan | Planning Specialist | 投资计划 | 入场/加仓/止损/目标价位 | 纯推理 |
| trader | Trading Specialist | 交易方案 | 仓位节奏/分批/风控执行 | 纯推理 |
| pm | Portfolio Manager | 投资决策负责人 | 唯一决策者：五档裁决+置信度+失效条件 | 决策权有、无工具 |

`diagnosis/prompt/RoleSpec` 是身份句的**唯一入口**：`opening()`（角色）/ `openingOf(identity, market)`（辩论双方/中立裁判/复核员）/ `openingZh(中文身份)`（复盘/心跳/复核）；模板统一为 `You are a/an {IDENTITY} covering {MARKET} stocks.`，风格差异归 body/lens。`RoleSpecTest` 钉住三条：每个角色恰好含 identity 一次、模板必须带 identity+market 占位、源码不得在 RoleSpec 外硬编码身份句。

`RoleCatalog.normalizeLegacy()` 兼容三代旧 id（`role_market`/`market`/`analyst-market` → `analyst_technical`；`bull_0` → `debate_bull_0`），只用于账本反序列化；**写入侧只产新 id**。`validate()` 校验图中每个 activity 节点可解析到角色/流程白名单；`GraphTaskBindingContractTest` 双向校验图 task 绑定键 ⇔ DiagnosisModule 注册键（改名只改一侧会在该节点运行时炸，并烧掉前置 LLM 调用）。

角色边界两条铁律：①manager 有质询权与综合职责、**无决策权**（不输出档位/仓位）；②PM 终审**无工具**——证据上游齐备，职责是裁决而非补充取证。观测面：`GET /api/roles`（含 category）。

## Concept model（agent 概念模型）

| 概念 | 落点 |
|---|---|
| **Harness**（怎么跑 + 持有能力池，×1） | freeway 容器 + 既有装配；能力池 = `agent.ability.AbilityRegistry`，守卫调度 = `agent.tool.ToolRuntime`（PermissionEngine 裁决 + ToolLoopGuard 循环守卫，唯一工具出口） |
| **Ability**（领域本事 + 何时用，×N） | 工具型 `agent.ability.Ability`（tools()）+ 分析型 `agent.ability.AnalysisAbility`（analyze()，可被定向追问）。能力池 **32 组**（约 101 个静态工具；分组与工具名以 `/api/tools` 为准）；分析池 7 角色（`AnalystAnalysisAdapter`）。chat 选 **30 组**、经 `deniedTools` 收窄到 **91 个核心工具**（含仍需 HITL 的 `backfill_data`；只读 `get_job_status`、`screen_fundamentals`、`batch_valuations`、`screen_strategy`、`aigu_diagnose` 已由 owner autoAllowHeavy 免审；联网开关走 `/api/settings/web`）。工具面外长尾由 runner 注入的 `tool_search`/`tool_invoke` 按需可达（只读自动放行，写仍走审批）。多策略回测 `/api/backtest/multi` 支持可选 `profileId/profileFingerprint/params`（submit 时 pin 画像快照，逐策略共用同一 pin，每策略成功后一条 historical usage（失败不登记），结果含 profilePin）及 E7 `strategySpecIds`（1–8 个 StrategySpec，逐 plan 固定 specId/baseStrategy/params/pinned 快照，每 plan 成功后一条 historical usage（失败不登记），互斥 strategies/单数 strategySpecId）；特殊归并：pulse/情绪/多股对比并入 diagnosis-history / diagnosis-run / ops-status；`fundamentals` 提供财报/同业/一致预期/公告/事件，指数行情归 `quotes`；`get_signals`/`audit_price_factors` 归 market-data，`get_profile`/`update_profile` 归 profile（对话式画像读写同一份 `UserProfileStore`）；`research-reports` 只存卖方研报元数据；`macro`/`moneyflow` 为市场级；`research` 管 thesis/笔记/催化剂；`brief` 做汇总简报；`research-schedule` 管定时研究；`loop` 管会话级定时任务（loop_create/list/update/delete，写工具默认审批 + alwaysAsk 硬闸），`goal` 另含 goal_auto（后台自动推进，alwaysAsk；预算/连续失败/无进展熔断）与 goal_validate（达成验证器配置，alwaysAsk；默认全局+每目标双关闭，只跑 test/build 预设），`factor-lab` 提供 `factor_create`（WRITE，仅解析/静态校验并存 draft；autoAllow 免审）/`factor_validate`（READ+HEAVY，样本求值报告；autoAllowHeavy 免审）/`factor_get`（READ，maxOutputChars=80000）/`factor_list`（READ）；`factor-run` 提供 `factor_run`（WRITE+HEAVY+alwaysAsk；全市场 ≤6000 codes、日期按 50 批求值）/`factor_run_status`/`factor_run_cancel`/`screen_factor`（READ+HEAVY，自定义画像筛选，coverage=1.0 才排名）；E3 画像存 `factors/profiles/{id}.json`，`/api/factors/profiles` + `/api/screen/factor`；DSL 只在宿主白名单 AST 求值，draft 不参与评分/回测；`subagent` 提供 `task`（同步只读子代理）与 `task_start/task_wait/task_stop`（异步：每会话最多 8 个、并发 2、结果保留 30 分钟、纯内存不跨重启；独立上下文/只读工具面/3 分钟预算，不写父历史，禁止递归委派），`portfolio` 含 `portfolio_risk`，自选/预警合并为 `watchlist_*`。research-manager 选 orchestration+market-data+web-research+mcp-external（DAG 管线态）/另加 quotes+aigu-framework（agent 自由循环态） |
| **Tool**（对模型露出的动作，×M） | `agent.tool.ToolDef` 唯一形状；`LlmClient.chatWithTools` 收 `List<ToolDef>`。D2a 治理元数据：`resourceClass(LIGHT/NETWORK/HEAVY/FINANCIAL)`、`sideEffect(READ/WRITE/TRADE)`、`maxConcurrent/maxOutputChars`（D2a-2 起接入审批：TRADE 永远 ASK、HEAVY 默认 ASK 且 AUTO/记忆不可绕过；用户显式 ALLOW 或 owner 显式 autoAllowHeavy opt-in（只读分析、用户发起诊断/回测、幂等采集等，含 MCP_APPROVAL=allow）可放行；长尾 `tool_invoke` 同走 preflight；D2b-1 接线并发/排队/输出预算：HEAVY 默认并发 1、全局+会话公平 Semaphore、`tool.resource.waitMs`、`RESOURCE_BUSY`；见 `docs/tool-governance.md`） |
| **Agent**（= 选择结果，非容器，M:N） | `agent.ability.AgentSpec`（abilityIds + deniedTools + TaskContract）。实例：`chat`（ChatAgent）、`research-manager`（ResearchManager 经 `registry.resolve(spec, Bindings)` 取工具面）。词表外注：`*Manager`（ResearchManager=管线节点、AccountDbManager=文件连接器）不入 Ability/Tool 词表；"memory" 三义已划界（MemoryStore=长期沉淀 / ChatSessionStore=对话原始流 / DiagnosisMemory=per-ticker 复盘） |

**工具命名约定：** 全部蛇形（`ToolDef.validateName` 强制 `[a-z][a-z0-9_]{1,63}`）。动词前缀对表：`get_` 单对象读 / `list_` 集合读 / `search_` 检索 / `compare_` 多对象横向对比 / `check_` 校验 / `ask_` 问询角色 / `deepen_`·`ensure_`·`resolve_` 数据面专属 / `add_`·`remove_`·`record_`·`settle_`·`submit_` 写操作 / `memory_`·`web_`·`mcp_` 域前缀优先。MCP 上游工具名经 camelCase→snake 转换后加 `mcp_{server}_` 前缀。

**新能力接入：** 实现 `Ability`（id/title/whenToUse/tools）→ 在**所属域模块** `contribute(Ability.class)`（market → DataModule；diagnosis → DiagnosisModule；backtest → BacktestModule；scheduler → SchedulerModule；infra → InfraModule）→ 需要它的 `AgentSpec.abilityIds` 加 id（漏选无报警——能力池只对重复 id 与未知 id fail-fast）。工具调用一律走 `ToolRuntime.dispatch`，不要自己 if/else 分发。两个例外是 runner 的内置工具 `update_notes` 与长尾目录 `tool_search`/`tool_invoke`——由 `AgentRunner` 直接处理（`tool_invoke` 内层仍经 `ToolRuntime.dispatch`，审批策略不被绕过）。

**常见改动入口：**

| 要改什么 | 入口 |
|---|---|
| 工具/能力 | `Ability` 实现 + 所属 Module 的 `contribute` + `AgentSpec.abilityIds`；`/api/tools` 验证 |
| HTTP 路由 | 域 `handler/` + 对应 `*Module` 的 `Route` 注册；`/api/routes` 验证 |
| 诊断图/角色 | `stock-diagnosis.json` + `RoleCatalog` + `PipelineContract` + `GraphTaskBindingContractTest` |
| Prompt | `diagnosis/prompt/*`；保持前缀稳定；身份句只走 `RoleSpec`；改 `KEY.LLM_*` 同步 `PipelineContract` 与消费方 |
| 迁移/版本 | `free-harness-app/src/main/resources/db/migration/`；版本同时改 9 个 `jeno.toml` + 前端 `package.json` |

## Package Map

```text
free-harness-kernel/   DataLayout, AtomicWrite, ConfigFile, LlmProviders, DbActivityGuard, FactorPanelRevision

free-harness-agent/    ability/（Ability/AnalysisAbility/AgentSpec/两池）
                       approval/（ApprovalDecision/Mode/Scope/Request：三态决策 + 会话记忆 + 硬闸）
                       tool/（ToolDef/ToolRuntime/PermissionEngine/PermissionGlob/ToolLoopGuard/ToolErrorKind；preflight 唯一审批判定）
                       runner/（AgentRunner）  prompt/  util/（Texts/CanonicalJson）

free-harness-market/   model/ spi/ client/ http/ adapter/ service/ ability/ store/（含 db/）
                       collector/ minute/ cache/ migration/ indicator/ screener/ handler/
                       bootstrap/ health/ notification/ normalize/

free-harness-infra/    web/（SearchChain/SsrfGuard/DocumentKnowledgeIndex/WebResearchAbility）
                       document/（TextChunker/DocumentChunkStore：分块 + FTS 片段检索）
                       mcp/（McpToolsService/McpClientProvider/McpExternalAbility）
                       memory/（MemoryStore/MemoryAbility/MemoryContextBuilder）

free-harness-strategy/ policy/ adapter/ plugin/ spec/（StrategySpec/StrategyRegistry） + 内置插件包（aigu/aigu2/momentum/value/garp）

free-harness-backtest/ engine/ execution/ portfolio/ report/ plugin/ guard/

free-harness-diagnosis/ role/ analyst/ prompt/ dag/ debate/ node/ store/ ability/ memory/
                        experience/ runner/ report/ search/ manager/

free-harness-app/      app/{diagnosis,backtest,portfolio,ops,chat,goal,profile,web,boot,research,scheduler,tui}/
                       + app 根（AgentApp/AppConfigLoader/ConfigBootstrap/CsrfFilter/FlowExecutor）

free-harness-testkit/  TestDbs（测试临时 SQLite）
```

**包规则（非直观部分）：**

- 技术指标在 `market.indicator`，diagnosis 不依赖 strategy。
- `infra` 只依赖 market 的共享原语；market 反向 import infra 为 0（门禁 3b）。
- app 按域分包，handler 跟随域模块；`app.web` 只放跨域 HTTP 支撑（HandlerSupport/ResponseMapper/SseHub/NotificationFormatter）。
- 迁移 SQL 只在 `free-harness-app/src/main/resources/db/migration/`；框架 MigrationRunner 只跑主库 `market.db`，其余库由各 Store 自带 `ensureTable`。

## API Quick Reference

**运行时真源 = `GET /api/routes`；本节只做入口索引。** 精确参数以 Route 注册为准。**不建 openapi.yaml**（消费者全在仓内；freeway `Route` 无 schema 元信息，手写必与代码漂移）。实现分散在 11 个模块，不按模块分组。

- **行情/数据**：`/api/quote/{code}`、`/api/quotes/batch`、`/api/quote/{code}/kline`、`/api/cn/indicator/{code}/{name}`、`/api/minute/{code}`（+`/coverage`、`/fetch`）、`/api/screen`、`/api/sectors/{trend,acceleration}`、`/api/datafeed`、`/api/margin`、`/api/northbound`、`/api/alerts`（+POST、`/remove`）、`/api/watchlist/{market}`（+POST、`/overview/{market}`）
- **数据运维**：`/api/data/{collect,stats,freshness,coverage,readiness,sources}`、`POST /api/data/backfill`（+`/progress`、DELETE）、`POST /api/data/periods/rebuild`、`POST /api/data/coverage/rebuild`、`/api/data/factors/{code}`（GET/POST）、`/api/data/events/{sync,import,audit}`
- **账户/组合**：`/api/accounts`（+`/{id}`）、`/api/portfolio`（+`POST /execute`——真金白银 interlock：缓存命中 409，只吃本次新鲜 full DAG 结论）、`/api/portfolio/factor-exposure`（当前评分因子暴露/贡献，非 PnL 归因）、`/api/sentiment/{market}`、`/api/pulse/{code}`、`/api/compare`
- **诊断/研究**：`/api/analysis/{code}`（+`/stream` SSE、`/progress`、`/cancel`、`/history`、`/report`）、`/api/analysis/batch/{market}`、`/api/analysis/{stats,health}`、`/api/diagnosis/{search,events}`、`/api/reports`（+`/{name}`）、`/api/dag`、`/api/invalidations`；诊断进度工具 `get_diagnosis_progress`、取消工具 `cancel_diagnosis`（`DiagnosisProgressRegistry` 进程内快照）
- **记忆**：`/api/memory`（+`/{code}`、`POST /{code}/reflect`——DiagnosisMemory 复盘）、`/api/memory/calibration`（诊断 outcome/校准账本）、`/api/memory/stats`（长期记忆 MemoryStore）、`/api/search`
- **评分/回测**：`/api/batch/{run,status,recommendations}`（+DELETE `/api/batch`）、`/api/backtest/{run,latest,jobs,jobs/{id},calibrate,multi,multi/{id}}`、`/api/calibration/proposals`（+`/{id}/decide`）、`/api/admin/factor-panel/{build,status,invalidate,cleanup}`（+`/build/progress`）；`/api/factors` 生命周期管理面（`/{id}/{publish,deprecate,restore,disable,retire}`、DELETE `/{id}/draft`、`/{id}/usage`、`/purge/preview`、`/purge`、`/gc`，ApiAuthFilter，E5c-3）；`/api/strategies` StrategySpec 管理面（GET/POST、`/{id}` GET/PUT/DELETE、POST `/{id}/versions`、`/{id}/publish`、`/{id}/retire`、`/gc/preview`、`/gc`，E6/E8 版本化 DRAFT/PUBLISHED/RETIRED）；单策略回测/`submit_backtest` 可选 `strategySpecId`（`id` 最新 PUBLISHED 或 `id@N`），多策略 `strategySpecIds`
- **工具/系统**：`/api/tools`、`POST /api/tools/invoke`、`/api/tools/mcp/{status,servers,servers/{name},reload}`、`/api/roles`、`/api/routes`、`/api/runtime/{description,build-info}`、`/api/metrics`、`/api/heartbeat/status`、`/api/health/all`
- **对话/画像/事件**：`/api/chat`（+`/stream` SSE、`/history`、`/search`、`/attachment`、`/diagnosis`、`/session/*`、`POST /hitl/respond`（支持 `?stream=1` 的 SSE 恢复）、`GET /hitl/pending`、`GET|POST /approval/mode`、`GET /status`、`POST /stop`、`POST /steer`、`POST|GET|DELETE /queue`）、`/api/program/notices`（GET 列表 + POST /read 已读 + DELETE 清除；会话归属校验）、`/api/goals`（+`POST /update`、DELETE）、`/api/documents`（+`/search`、POST 入库、DELETE）、`/api/export/{chat,diagnosis,portfolio,backtest}`（AdminAuth 附件下载）、`/api/profile`、`/api/events/stream`（SSE）
- **首启/设置**：`/api/boot/{status,start,defer,skip-stock/{code}}`、`/api/setup/*`（LLM/搜索向导）、`/api/settings/{web,tui}`
- **调度**：`/api/scheduler/{status,trigger/{name},research-tasks,research-tasks/{id}}`
- **基础设施/Admin**：`GET /healthz`；`/api/admin/{export,import}-datapack`

## Storage

SQLite 多库 + **三段布局**（`kernel.DataLayout` 单一真源，SQLite 连接串统一 `DataLayout.sqliteUrl`）：**HOME** 固定 `~/.free-harness`（用户级，per-OS-user，不可配置）/ **APP_DIR** 探测（部署=jar 安装根；开发=仓库主根，worktree 解析回主仓库根）/ **DATA_DIR** = `HARNESS_DATA_DIR`（目录本体）或 `<APP_DIR>/data`。旧布局（XDG / 旧 `HARNESS_DATA_DIR` 语义 / 旧 HOME 数据池）由 `kernel.LayoutMigration` 启动时幂等收编。详见 `STORAGE.md`。

- **DATA_DIR 下的市场类数据** — 公共/可再生：`market.db`（kline_*/factor_daily/fin_data/corporate_events/universe/universe_history/data_coverage/documents）、`experiments.db`、`memory/`、`cache/`、`analytics/`。目录必须可写，否则启动失败并提示 `HARNESS_DATA_DIR=<可写目录>` 出路；`boot.json` 记 `dataDir`（兼容读旧 `appDataDir`），与本次解析不一致视为首启重新自举。
- **app 级 `experiments.db`** — backtest_runs（凭据跨重启）+ invalidation_tickets + calibration_proposals（proposed→approved|rejected 一次定型）。
- **app 级 `memory/`** — agent 记忆分片（`memories` SQLite 表为唯一读写/检索真源 + FTS 派生索引；markdown shard 是 write-through 人读导出，改文件不回灌）。
- **用户级 `accounts/{id}.db`** — account_info + account_state + watchlist/holdings/trades；文件即账号，**目录扫描即注册表（`AccountDbManager.storedIds`）**；成交 = trade+holdings+cash 单文件事务。
- **用户级 `sessions/`** — 对话会话（`sess_*.json` + `sess_*.meta.json` sidecar + 账户索引 `.session`）。
- **用户级 `diagnosis/`** — 诊断历史 JSONL 真源 + `search.db`（FTS 派生索引，可重建）。

存量旧布局由启动迁移自动收编（VACUUM INTO 快照 → 逐表复制 → 行数校验 → 旧库 `.bak` 留档），先于目录初始化执行。

**研究时点边界：** `fin_data` 自 2019-12、`factor_daily` 自 2021-05-31、`universe_history` 自 2026-12-03；更早区间不能宣称 PIT 完整或无幸存者偏差（数据边界以 `STORAGE.md` 与代码为准）。

## Conventions

- **Freeway IoC wiring:** `ModuleEx.bind(Binder)` — `b.bind(Iface.class).to(Impl.class)`；`@Inject` constructors。Binding 只有两态：`.to(Class)`（构造注入够用时的首选）与 provider `.to(c -> ...)`（freeway **没有 `.to(instance)`**）。扩展点贡献：实例 `.add(value)` / `.add(id, value)`；类与工厂 `.addDeferred(Class)` / `.addDeferred(id, factory)`（deferred drain 期构造；跨模块聚合用 `Supplier<List<T>>` 惰性读）。经 `.to(Class)` 绑定的构造器一律标 `@Inject`（freeway 选择顺序：@Inject → 无参 → 最多参）。跨模块 hook 排序用 `beforeIfPresent/afterIfPresent`（指向未安装 id 会启动失败）。
- **Freeway 2.0.0 HTTP:** handler 签名是 `HttpExchange`；`ErrorMapper.map(ex) → Optional<ErrorResponse>`（只映射不写响应）；`HealthCheck.check() → HealthResult`；`List<T>`/`Map<String,T>` 消费 contribution（`Extension<T>` 不可注入）；`Container` 不可注入（只经 RuntimeHook/provider 取，hook 交付实例字段）。`DataFeed` 注入 `Supplier<List<SourceAdapter>>` 惰性取适配器。
- **Logging:** SLF4J → JUL；配置在 `free-harness-app/src/main/resources/logging.properties`。Root INFO；`com.jujin.freeway`=WARNING；`com.jujin.harness`=INFO。DEBUG ↔ FINE。
- **Tests:** 默认 hermetic 且显式串行（各模块 `junit-platform.properties` 关闭 parallel；不用 `@ResourceLock`）；本地/CI 干净环境用 `./scripts/test-clean-env.sh`（临时 HOME/XDG、清 HARNESS_*/FREEWAY_*/JENO_*、保留工具链/GITHUB_*）。优先真实集成、不 mock 业务依赖，但**触网/启动子进程的用例必须** `@Tag("live")` + `HARNESS_LIVE` 门控。整容器启动的测试必须设 `harness.home`/`harness.data.dir` 沙箱，否则会写进真实数据目录；测试不得静默跳过（假绿）。
- **Multi-account:** `AccountStore`；账户绑定 investStyle（诊断风格随账户）；**universe（采集域，bootstrap 全市场同步）与 account_watchlist（用户自选）语义分离**——采集/评分/新鲜度吃 universe，诊断面吃账户自选。API `?account=` 缺省 default 账户；chat 用户 id 与 web/TUI 同源（`ChatAgent.DEFAULT_USER_ID`）；诊断入口同样吃 `?account=`——accountId 随 run 进 FlowContext（`KEY.ACCOUNT_ID`），长期记忆按账户召回（缺省账户并集）。
- **Prompt 工程纪律（三条）：**
  1. **前缀稳定性** — system prompt 前缀保持字节级稳定（动态内容一律后置：数据/风格/记忆块放 user 消息或 system 尾部）。前缀漂移打穿上游 prompt 缓存，成本与时延双输。
  2. **优先用代码，不用 prompt** — 确定性行为（拦截、钳制、上限、降级）落在代码层（PermissionEngine / ToolLoopGuard / parseResult 钳制 / 守卫预算），prompt 只负责语气与判断标准。
  3. **prompt 改动门禁** — prompt 与代码同权：改动须过编译 + 相关单测（LLM 桩测试钉住解析契约）；输出格式键（`KEY.LLM_*`）变更属契约变更，须同步 `PipelineContract`/消费方并跑回归。
- **缓存禁令清单（前缀稳定性的可执行细则）——以下动作一律禁止：**
  - 往稳定前缀塞每轮都变的内容（时间戳/随机文案/易变计数器/按当轮 query 检索的记忆块）。
  - 调整既有段拼接顺序——段序是契约（`PromptSections.Section` order 声明化，发布后不改序）。
  - 会话中途增删工具定义（chat 面 tools 数组每轮重建，属缓存友好的稳定集——勿按轮开关工具）。
  - 逐轮可变信息进 system——走 user 消息后缀并去重（"逐轮不等于每轮重复"，参照 `latest_reminder` 日期快照语义）。
  - 快照语义：会话级稳定内容（长期记忆索引）**会话首注入时快照、会话内不刷新**（`ChatSessionStore.memorySnapshot`），动态召回走工具按需取。
  - 段预算：会话前静态可判定的超限 fail-fast（`PromptSections.BudgetExceeded`），运行时动态体量才走降级裁剪。
- **prompt 改动须附缓存率实测：** 涉及 system prompt/工具面的 PR 写明命中率前后对比（`/api/metrics` 的 `llmCacheHitRate`，DeepSeek `prompt_cache_hit_tokens` 口径）；直连官方基准 ≥0.8，显著回落即前缀被改动破坏。
- **Stock identity:** `StockIdentity(code, name, market)` → `StockInfo` (Exchange, Board, area, industry, conceptTags)。`StockInfoIndex`（~6000 CN 股票，5 段式搜索）+ `StockInfoEnricher`（缓存/持久层；concepts 由东财 `ConceptBlocksAdapter` 提供）。`TickerNormalizer` 6 位 A 股归一，`TickerResolver` 中文名/简称→代码。
- **Investor profiles:** 4 profiles (momentum/value/garp/quant)。`InvestStyleProfile` hard-caps max position。
- **LLM clients:** `FastLlmClient`（analysts + debate/risk + trader, 16K）、`DeepLlmClient`（plan/catalyst/observer/neutral, 16K）、`ThinkingLlmClient`（PM final, 32K + reasoning）。重试集中在 `HttpLlmClient`（429/408/5xx 指数退避 + Retry-After + 空/解析失败重试，单次最多 3 发；analyst 节点不各自重试；失败文案"暂不可用"）。Unparseable/truncated LLM output fails loudly；collect/plan/trader/pm failure aborts the run（never persisted/cached）。
- **Tool 返回契约:** 成功返回中文纯文本或 JSON（JSON 首字符 `{`/`[`，字段名英文）；失败返回一句中文原因，不伪造数据；失败经 `ToolErrorKind` 分类（`meta.errorKind`），`ToolRuntime` 只对只读工具的一次性重试（NETWORK/5XX/RATE_LIMIT/UPSTREAM，不重试写/超时/参数错误），`ToolLoopGuard` 第 4 层消费契约错误类别；成功但降级的结果**不得包含「不可用」三字**（`AgentRunner` 会判成失败），用「降级/未配置/走兜底」；列表/检索类结果必须有硬上限并在文案里给总数（上限常量为各 Ability 的单一真源，改上限同步测试）。
  **边界层**：工具可返回 `ToolReply(text, ok, degraded, legacy, meta)`；旧工具字符串自动 legacy 包装。LLM 只消费 `text`；执行账本、`/api/tools/invoke` 与分类消费 `ok/degraded/meta`——非 legacy 用显式状态，legacy 回落文本启发式（degraded 视为成功）。`ToolRuntime` 每次调用打一行 `[tool-call] <tool> status=ok|degraded|failed|legacy elapsed=<ms>ms`，降级另打 `[tool-degraded] <tool> (<ms>): <原因>`（WARN），只读重试打 `[tool-retry]`。循环守卫指纹用 `CanonicalJson`（键序无关），长轮询工具（job/batch/backtest/latest diagnosis 状态）排除。降级率统计：`python3 scripts/tool_degraded_rate.py [--hours 24] [--dir <logs>]`。
- **工具审计 seam（D2c-1）**：`ToolRuntime.setAuditSink(ToolAuditSink)` 每次调用一条 `ToolAuditEvent`（DENIED/APPROVAL_REQUIRED/RESOURCE_BUSY/OK/FAILED/TIMEOUT/CANCELLED，argsFingerprint 不存原文）；默认 NOOP，异常吞掉；D2c-2 起由 `ToolAudit` 落盘 `audit/tools.jsonl`（白名单字段、轮转、fail-open），并暴露 `GET /api/audit/tools`（严格鉴权）。见 `docs/tool-audit.md`。
- **出口策略（D2d-1）**：`EgressPolicy` 对不可信出口（web_fetch/远程 MCP）提供 `network.egress.mode=public|allowlist` 与 `network.egress.allow`（精确/`*.domain`）；先 host 白名单（allowlist 拒绝不触发 DNS），public 模式再走 SsrfGuard；默认 public 不变；可信行情源不受影响。见 `docs/egress.md`。
- **工具审计落盘（D2c-2）**：`ToolAudit` 写 `audit/tools.jsonl`（仅白名单字段、0600、按 `audit.tool.maxBytes|keepFiles` 轮转、写失败 fail-open）；`GET /api/audit/tools` 支持 sessionId/tool/status/since/until/limit；`snapshot()` 计数经 `/api/metrics` 的 `toolAudit` 节点暴露（recorded/writeFailures/byStatus/byTool/fileBytes/rotatedFiles）。
- **后台任务配额/指标（D2b-2）**：`BackgroundTaskQuota`（按 kind 单飞+最小提交间隔，默认 1/5s，系统属性 `background.<kind>.concurrency|minIntervalMs`）上层限流；回测/补数提交接入，拒绝保持既有返回语义；`BackgroundTaskMetrics` 与 `ToolRuntime.snapshot()` 经 `/api/metrics` 的 `backgroundTasks`/`toolResource` 暴露（旧键不变）。见 `docs/background-task-quota.md`。
- **通知唯一出口 = `WebhookClient`**（企微 + Slack 双通道）：market/diagnosis 只发布 `NotificationEvent`，由 `EventStreamModule` 统一格式化发送；降级巡检直接调 `WebhookClient`。结构门禁第 7 项禁止绕过直连。
- **No secrets in code.** All API keys and URLs via env vars or `~/.free-harness/config.toml` / `config.json`。
- **分支与 PR：合并即删** — 一个 PR 一个分支；合并后本地 `git branch -d`，远端由仓库的「Automatically delete head branches」自动清理。worker 用完的 worktree 立刻 `git worktree remove`，不要跨任务复用（`target/` 会累积到几百 MB）。
- **Frontend:** Vue 3 Composable API + TypeScript（naive-ui / lightweight-charts / pinia / vue-router）。stores：market / account / diagnosis / ui / notification / boot；路由以 `router/index.ts` 为准（含 `/setup` 准备页）；个股诊断不是独立路由——HomeView 内嵌 `DiagnosisPanel.vue`。测试：vitest 5 + @vue/test-utils（`src/**/*.spec.ts`；纯逻辑 + jsdom 组件测试）；CI frontend job 含 `npm test`。
- **Frontend agent 化 + Chat 体验面:** 动作域按钮经 `POST /api/tools/invoke` 走 ToolRuntime（按钮 = agent 工具的 UI 投影，用户点击=授权、DENY 规则仍拦）；渲染域（图表/列表/SSE）保留 REST；client 在 `api/tools.ts`，组件 `NToolInvoke`。对话走 `POST /api/chat/stream` SSE（SAEP 事件信封，见 `docs/chat-events.md`）（工具调用经 `AgentRunner.toolObserver` 实时出轨迹卡；result 复用 POST 同形状；停止按钮调 `POST /api/chat/stop`，TUI `/stop`；运行中输入框保持可用，回车/`💬 插话` 调 `POST /api/chat/steer` 把补充送进当前 run，零持久化，见 `docs/chat-steer.md`；`⏳ 排队` 调 `POST /api/chat/queue`，当前 run 结束后由后台虚拟线程执行一条，轮询状态后刷新，见 `docs/chat-queue.md`；当前会话目标在消息区下方显示 `🎯` 目标条（推进/暂停/继续/清除），由模型 `goal_*` 工具或 `/api/goals` 维护，见 `docs/goal.md`；上传文档/网页片段进知识库，模型用 `search_documents` 检索并标来源，见 `docs/rag.md`；多模态输入支持 📷 拍照/相册、粘贴/拖拽图片与 🎤 浏览器语音转文字，上传图片统一缩放到最长边 1600 并转 JPEG/PNG，见 `docs/multimodal.md`）；多会话 + 历史恢复 + 编辑重发（服务端 truncate）+ 附件（📎/粘贴/拖拽；文档抽文本、图片走多模态 content parts，附件内容不落历史只随轮注入）。多轮历史按 `ChatHistoryPolicy` 分层回放（最近 FULL 工具全文/之后摘要/更早仅结论，总预算 8K 字符，见 `docs/chat-history.md`）。`/settings` 设置页五 Tab：模型与联网（LLM/搜索热生效）、对话与界面（外观主题/强调色、快捷键表、本地偏好 + TUI 轨迹）、账户管理、数据导出（对话/诊断/组合/回测）、系统信息（构建/healthz/MCP/调试链接），见 `docs/settings.md`；`/setup` 仍只负责首启准备。Web 主题 = 暗/亮/跟随系统 + 蓝/青/紫/琥珀，localStorage `fh-theme`/`fh-accent`，图表同步明暗，见 `docs/themes.md`。TUI `/notices` 查看/已读/清除程序通知（子代理/Loop/Goal 自动推进终态经收件箱发布；状态行 >0 显示未读数）。全局快捷键：`?` 帮助、`g h/c/a/b/x/e/s` 导航、`t` 切明暗、`⌘/Ctrl K` 聚焦诊股、`⌘/Ctrl Shift F` 搜索消息，见 `docs/keyboard-shortcuts.md`。

## Operations

**运行时护栏（不变量）**

- LLM 全局闸门 `LLM_MAX_CONCURRENCY`(4) + 退避；`DIAGNOSIS_TIMEOUT_MINUTES`(25) 整跑预算；SSE 断连 → `ctx.stop()` 中止；AgentRunner 循环外强制收尾轮：优先用剩余墙钟，至少保留 150s（传输层 120s + 余量）；收尾超时记 `WRAPUP_TIMEOUT`（对话面专门文案），收尾失败/超时/异常期间取消优先记 `CANCELLED`，已产出非空收尾正文不因迟到取消丢弃。
- collect/plan/trader/pm 失败或 stop → run 抛错不落缓存；pm-loop 兜底失败仍落账（`status=failed`），但 `findCached`/`existsToday`/`loadToday` 一律排除，不冒充当日完成；诊断入口 `DiagnosisInFlight` 同 (market,code,style,mode) 409；组合回测 `BacktestGuard` single-flight + 开跑 `resetRunCaches()`。
- 维护窗口 `MaintenanceGuard`（DataPack 导入）：进入时拒绝新工作单元、排空在途（30s 上限，`maintenance.drain.timeout.ms` 可覆盖）；导入走「临时目录解压 → `integrity_check`（file: URI 只读）→ 两级关池 → ATOMIC_MOVE 替换 → 失败自动回滚」。lease 覆盖：诊断 / 组合成交 / 批量评分 / 回测 job+同步端点 / 调度任务（定时+手动）+ 启动自愈；维护中 503 或 skipped-maintenance。**两级关池**：可恢复池（AppDatabases/账号库，失败中止可恢复）→ 主 market.db 池（freeway Database close **不可逆**，最后关；关成功即承诺换库，导入响应带 `restartRequired`——重启生效，此后 market.db 访问 fail-fast）。
- 诊断读取契约：`DiagnosisScope{FORMAL, ALL}`——`loadLatest`/`loadRecent` **默认 FORMAL**（排除 `orchestration=pm-loop`）；只有 `/history?scope=all` 显式请求才返回 quick，且响应保留 orchestration 供 UI 标记。
- HITL 续跑沿用初始 chat run 的剩余轮次/墙钟；批准批次执行耗时也计入墙钟（最多回拨到 deadline 前 30s），链式挂起把各段已用预算累加，不因每次审批重置 8 轮 / 15 分钟。
- CN 日线唯一写入方 = DataCollector（read-through 亦委托之），口径切换单事务；评分/回测价格口径一致性由 `KlineAdjustConsistencyTest` 钉死（QFQ ≤ raw）。
- 调度：per-task 互斥（定时与手动 trigger 共用，撞车 409/skipped）；**30s 墙钟 tick** 判定（`过点 && 今天没跑过`；休眠/挂起后醒来首拍即补跑）；状态文件原子写；心跳 tick 5 分钟（独立线程，节拍判定在 `HeartbeatClock`）。
- 复权不变量：HFQ=raw×factor(t)/factor(t₀)；QFQ asOf=raw(t)×f(t)/f(asOf)（t≤asOf，未来除权事件被锚抵消）；周/月线仅由日线派生（回补周一/月首 + 范围删旧自愈）。
- 回测 PIT/缓存不变量：面板 v9、评分缓存 v19；每次回测 `resetRunCaches` 清 FactorCache/FactorEngine 分红缓存/SectorHeat 缓存；score/panel 缓存键含 calibration、universe（含名称/ST）、分类+瞬时数据指纹（sectors/news/fundflow/industryHistory）与 dataRevision；panel marker 校验 calibration/universe/size/sha；停牌按当日 exact bar（成交量>0）判定；Exit 卖出全部持仓（含零股）；成交量合约=股（Canonical.toShares），DefaultBroker 标准 10% 参与率部分成交；主板 ST ±5%/创业板科创板 ST±20%/北交所±30%；历史印花税标准模式按日期切换；新股无涨跌幅豁免无可靠上市日数据时保守关闭；标定/调度/多策略结果附 UniverseCoverage，MultiBacktest 面板预热按策略 publishLagDays 分组（scoringDates=distinct union、panelTasks=跨lag总任务）；PIT BatchResult 严格抛错；score cache 整文件校验且保留诊断字段。
- 长任务运维：`setsid` + 写 `~/.free-harness/logs/`——app 进程退出会带走同组子进程，`/tmp` 可能被系统重启清空。

**安全/一致性**

- `CsrfFilter` 对 `/api/**` 写方法校验 `Origin`/`Referer` 与 `Host` 同源（loopback 允许端口不同，兼容 Vite 代理）；无浏览器头的 curl/TUI 放行。
- HITL（审批 v2，`docs/approval-v2.md`）：批级挂起（本批有 ASK 即零执行）→ 逐卡决策齐备后原子续跑；决策 `approve/reject/skip` + 备注/记住/参数修正；`ChatHitlStore.decide` 原子记录（重复提交幂等，同批只续跑一次），`resume` 校验 `sessionId` 归属。会话模式 `ask/auto/readonly`；`ToolDef.alwaysAsk`（删除/重资源）硬闸不受 AUTO 与记忆影响；「总是允许」只在本会话、按工具 + 完整参数指纹匹配、上限 100，不落盘。审批挂起态完整落盘（`suspension`/可持久化 `run`/`decisions`，0600），重启后按 code 重建数据快照直接续跑（>8M 字符或旧格式降级为元数据恢复）。审批卡支持参数编辑（TUI `e` / Web JSON 编辑），提交 `modifiedArgs` 按键覆盖（未给出键保留，`null` 清空）。审批生命周期另写 `audit/approvals.jsonl`（`batch_open`/`decision`/`batch_complete`；参数只存指纹，写失败 fail-open）。整组 `/api/chat/**` 由全局 `ApiAuthFilter` 统一保护：仅 loopback 或 `HARNESS_ADMIN_TOKEN`；`userId/accountId` 只做会话归属，不作为身份凭证。
- 会话运行准入（`docs/chat-session-runs.md`）：`ChatSessionRuns` 每会话单飞（同会话并发 chat 返回 `BUSY`/409）；有未决审批时拒绝新输入；`GET /api/chat/status` 暴露 busy/pendingHitl/removable，`POST /api/chat/stop` 通过 `AgentRunner` 取消信号 + 线程 interrupt 中断 LLM/工具；`clearSession` 占用时 409。
- 运行中插话（`docs/chat-steer.md`）：`POST /api/chat/steer` 写 `ActiveRun` 邮箱（单 run 5 条 / 单条 2000 字符），`AgentRunner` 在第 2 轮起注入 `[用户实时补充]`；零持久化、不新起 run、停止清空邮箱。
- 会话排队（`docs/chat-queue.md`）：`ChatQueue` 每会话保存一条待执行消息；当前 run 的 finally claim 后在虚拟线程执行（无 SSE，结果写历史），客户端轮询状态后刷新；`POST /api/chat/stop` 同时取消当前 run 与队列；不跨重启。
- 会话目标（`docs/goal.md`）：`GoalStore` 单会话单槽（`sessions/goals/{sid}.json`），`GoalAbility` 提供 `goal_get/create/update/clear`；system 尾部注入当前目标，前端目标条可暂停/继续/清除；v1 不自动调度、不跑预算/验证器。
- 文档 RAG（`docs/rag.md`）：`DocumentChunkStore` 把网页/上传文档拆成片段（FTS5 + CJK LIKE 兜底），owner 隔离；`search_documents` 返回来源/标题/片段号；词法检索，不依赖 embedding。
- 会话历史持久化（`docs/history-persistence.md`）：会话主文件 `AtomicWrite.writeForce`（fsync）；`ChatRunJournal` 把流式增量/工具摘要写 `sessions/runs/{sid}/{runId}.jsonl`，崩溃后恢复为「⚠️ 上次运行中断」部分回答并补 end:recovered；运行中不扫描，清空会话删除日志。
- 多模态输入（`docs/multimodal.md`）：图片上传时规范化（像素保护/最长边 1600/JPEG-PNG/GIF-WebP 转换），Web 支持拍照、缩略图、浏览器语音转文字；图片不上历史，深度诊断 DAG 暂不消费图片；音频文件 ASR/视频/OCR 未做。附件读取用 NOFOLLOW 单次原子打开 + fileKey/size 校验 + 20MB 流式上限（缩小同用户 TOCTOU 窗口；见 `docs/file-secret-boundary.md`）。
- `memory_write` 走审批（会注入后续 system prompt）；`memory_search` 只读免审。MCP 外部工具审批走 `MCP_APPROVAL`（ask|allow，缺省 ask）；allow 也覆盖 HEAVY 写工具，>100 工具代理的内层调用仍走真实工具 preflight/守卫/审计。
- 用户权限规则 `permissions.json`（`docs/permissions.md`）：工具级 + 参数级（顶层 `field` + glob，只允许 DENY/ASK）；priority<100，热重载；参数级 ALLOW 拒绝（配置不能放宽权限）。
- 策略 id：插件 id 精确优先，未知 id fail-fast（不再静默回落 VALUE）；评分缓存文件名带 `ScoringProfile` 权重指纹，legacy 无指纹缓存不再复用。
- 长尾目录（`tool_search`/`tool_invoke`）尊重 `AgentSpec.deniedTools`，被排除工具不会经目录复活。
- CI 产物一致性：`build-info.json` 源码哈希 + 逻辑 chunk 集合（不比较跨平台 chunk 哈希）；`check-structure.sh` 加 `set -e`；前后端版本单源（9 个 `jeno.toml` + 前端 `package.json`）。
- `POST /api/scheduler/trigger/*` 与 `POST /api/tools/invoke` 同受全局 `ApiAuthFilter` 保护；SSRF 拒绝 ULA/文档段/组播；附件 docx 解压上限 20MB、PDF 200 页。
- 账户/组合等全部 `/api/*` 路由由全局 `ApiAuthFilter` 统一鉴权（loopback 免 token，非 loopback 需 Bearer；A10）；handler 不再手写 require。

网络鉴权：HTTP 默认只绑 `127.0.0.1`（loopback 信任本机 OS 用户，免 token）；显式改 `freeway.http.server.host` 到非 loopback 必须配置 `HARNESS_ADMIN_TOKEN`（env/-D/config.json），否则启动 fail-fast 并关闭容器；全局 `ApiAuthFilter`（先于 api-not-found/csrf）要求非 loopback 访问全部 `/api/**` 带 `Authorization: Bearer <token>`，`/healthz` 与静态前端放行。反代在 loopback 转发远程流量时按本机对待，这种部署需在反代层鉴权。

**数据源与补数**

- 源恶化直补脚本驻 `scripts/`：`backfill_cn_kline_sina*.py`（新浪→sqlite NONE 口径，只补 `trade_date > db_max`；重叠区价格 0.1% 零容忍 + 逐股量纲探测）与 `backfill_cn_index_sina.py`（指数，量纲 /100）。统一经 `scripts/harness_layout.py` 解析库路径（与 Java `kernel.DataLayout` 同口径：HOME 固定 `~/.free-harness`；DATA_DIR = `HARNESS_DATA_DIR` 或 `<APP_DIR>/data`；旧 `store/sqlite/*.db` 仅只读回退并告警）。**不要写死路径。** 补完必须 `POST /api/data/periods/rebuild` 重建周/月线（异步，GET 轮询）。
- 新浪 money 接口有惩罚窗口：burst 并发（≥3 worker）后 ~10 分钟全返回空 json，慢速（1req/2s）可绕过；尾部 empty 大半是停牌/退市股，需 `sina最新<=db_max` 甄别。
- **第二锚点降级（自动）**：腾讯熔断（`isBlocked`）或返回空时，`SinaKLineClient` raw 增量自动补齐有基准的代码——经 `AnchorValidator` 重叠区校验（OHLC 0.1% + 量纲）通过才写 NONE，校验不过留待主源（宁缺勿污染）；`-Dcollect.sinaFallback=false` 关闭。量纲按板块：主板/创业板 新浪按股→手（/100），**科创板 688 新浪与腾讯同为股（不要 /100）**。实时报价：`QuoteService` 腾讯→`SinaQuoteClient`→本地 PE/PB 补齐；估值分位/股息率走 `get_valuation_history`（`ValuationService`：本地财报 TTM×前复权价，送转摊薄校正；股息率合并本地 `corporate_events` + 东财分红明细，同日去重，12 个月窗口只计已除权现金分红）。
- 920xxx（北交所）：日线采集与周/月线派生已全量覆盖（新浪 `bj` 前缀 + rebuild 实测可派生 92 前缀）；主源限流时增量走第二锚点自动降级 + 慢补脚本 + 源恶化 webhook 告警前置。新日期无 factor_daily 行时 QFQ 读取降级（factor=1），由 `forceSyncFromRatio`/`syncFromEvents` 自愈。

**研究/策略边界**

- `universe_history(trade_date, code, name, is_st)` 前向快照：启动自举/盘前/收盘采集后写入；同日覆盖，幂等。`StockInfoIndex.allCnCodes(asOf)/getIdentity(code, asOf)` 历史非 live 使用最近快照成员/名称/ST（含当时退市股），serial/custom/batch/panel 统一同一 asOf 宇宙；无快照覆盖时回退当前索引并 WARN 非 PIT（`universeCoverage` 为 NONE/PARTIAL，不宣称 COVERED）。`universeFingerprint(asOf)` 含 code|name|st 与来源，用于 panel/score cache 失效。
- `BacktestResult.universeCoverage` 暴露 COVERED/PARTIAL/NONE/UNKNOWN 与首末快照；`COVERED` 不宣称候选集无偏；无快照历史区间仍属非 PIT fallback。
- `AiguEngine` 是唯一决策引擎；`AiguPolicy.production` / `research` 是 `aigu` / `aigu2` 两个 preset，插件 id 与 `strategyId` 不变。`AiguStrategy` / `Aigu2Strategy` 只剩薄适配（`@Deprecated`），不再各自维护决策逻辑；旧 `aigu.*` / `aigu2.*` 配置键继续生效。策略优化只在 policy 层做消融，不再复制引擎。
- 价值策略标定（`GateRules`）：三层门 = 质量门 `valueQualityPass`（ROE>0 / 净利 YoY 跌幅>30% 两次拒 / opCFps÷eps≥0.3 / 资产负债比≤10）+ 入场评分门 + 走势门；入场门之上叠**资产类别门** `valueClassPass`（便宜度≥60 / 股息率≥1% / PS强度≤65 / ROE强度≥15）。旋钮 `-Dvalue.entryValueMin` 等 + `-Dvalue.class{On,Cheap,Div,PsMax,Roe}`；类别门开启后入池收窄，批量评分可能跌穿 `MIN_BATCH_COVERAGE=400` 回退逐股串行。细节与标定结论见 `docs/strategy-design.md`。

## Supplemental Documentation

**规范与设计（改代码前先看）**

- `README.md` / `CHANGELOG.md` / `STORAGE.md` / `LESSONS.md` / `SECURITY.md` / `TASTE.md`
- `docs/configuration.md` — 全量配置、默认值与 provider 解析
- `docs/naming-conventions.md` — 命名/后缀/包规则
- `docs/first-run.md` — 首启准备页、预置自选、后台补数编排
- `docs/data-layer-v2.md` / `docs/data-layer-v3.md` / `docs/data-router-design.md`
- `docs/strategy-design.md` / `docs/strategy-plugin.md` / `docs/screen-strategy.md` / `docs/factor-panel-design.md`
- `docs/factor-dsl.md` — 因子 DSL v1：语法/字段/函数/校验与 factor_create/validate 工具合同（设计稿）
- `docs/factor-screen.md` — E3 自定义画像 CRUD/HTTP/筛选与 BatchScoreEngine 接入
- `docs/dsl-lifecycle.md` — DSL 生命周期基座：身份/版本/状态机/引用/废弃/清理（设计稿）
- `docs/agent-autonomy-design.md` / `docs/memory-design.md` / `docs/frontend-agent-design.md`
- `docs/approval-v2.md` — 工具审批 v2：批挂起/三态决策/会话模式与记忆/硬闸，含 solon-ai 对标
- `docs/chat-session-runs.md` — 会话运行准入：单飞/状态/停止/删除保护（P0 Infra）
- `docs/tool-boundary.md` — 工具边界：错误分类/只读重试/canonical 指纹/长轮询排除（P0/P1 Infra）
- `docs/permissions.md` — permissions.json 工具级/参数级权限规则（只收紧）
- `docs/chat-history.md` — 多轮历史分层回放（FULL/DIGEST/FINAL + sidecar 全文/预算）
- `docs/chat-steer.md` — 运行中插话：邮箱/推理边界注入/上限/API/竞态
- `docs/chat-queue.md` — 运行中排队：单会话一条/后台执行/轮询状态/停止取消
- `docs/goal.md` — 会话目标：单槽状态机/工具/注入/API/UI/边界
- `docs/rag.md` — 文档 RAG：分块/FTS 片段检索/来源引用/owner 隔离/边界
- `docs/multimodal.md` — 多模态输入：图片规范化/拍照/语音转文字/边界
- `docs/history-persistence.md` — 会话历史 fsync / 运行旁路日志 / 崩溃恢复 / 边界
- `docs/chat-events.md` — 对话流 SAEP 信封 / 事件表 / TUI 与后续 ACP 适配
- `docs/chat-infra.md` — Chat Infra 接缝：EventSink / ChatSessionRepository / 后续 coordinator
- `docs/infra-refactor-roadmap.md` — 吸收 solon-ai 与 Infra 重构的 Track/Slice 总路线
- `docs/chat-run-coordinator.md` — Phase 4 运行控制：准入/队列/插话/停止从 ChatAgent 抽出
- `docs/goal-v2.md` — 目标自动推进：GoalAutoState/预算/停滞熔断/goal_auto
- `docs/subagent.md` — 只读子代理：task 工具 / 独立工具循环 / READONLY 边界
- `docs/program-scheduler.md` — ProgramScheduler 接缝：任务模型 / tick 语义 / 取消与中断边界
- `docs/program-inbox.md` — 程序通知收件箱：模型/存储/HTTP/鉴权/C7a 边界
- `docs/account-boundary.md` — 账户/会话边界矩阵：单用户多投资账户，不是多租户
- `docs/file-secret-boundary.md` — 文件/密钥边界：附件 symlink、ZIP Slip、MCP 响应、审计/日志脱敏
- `docs/chat-loop.md` — 会话定时任务：LoopTask / loop_* 工具 / LoopService / 边界
- `docs/known-debt.md` — 已知工程债务（2026-12-25 复核：market.db 事务排他竞争 1 条未决；KD-01～KD-10 已清）
- `docs/tui-status-bar.md` — TUI 命令后状态行：在线/账号/会话/审批/排队
- `docs/settings.md` — 设置页五 Tab / 热生效端点 / 本地偏好 / 鉴权
- `docs/themes.md` — 主题模式/强调色/图表同步/边界
- `docs/export.md` — 数据导出：对话/诊断/组合/回测 / 鉴权 / CSV 约定 / 边界
- `docs/analytics-export.md` — DuckDB 分析层：market.db → Parquet 分区 + manifest / DuckDB 查询 / 原子发布 / 边界
- `docs/analytics-benchmark.md` — 分析层真实库性能基准与 P1 优化复测
- `docs/analytics-coverage.md` — 分析层读取覆盖矩阵与剩余 SQLite 读取面收尾结论
- `docs/analytics-automation-plan.md` — 分析层自动化与依赖方案（讨论稿；Python 导出自动化 + Java 移植备选）
- `docs/keyboard-shortcuts.md` — 全局快捷键：键位/ chord /忽略输入框/边界
- `docs/message-search.md` — 跨会话消息搜索：范围/API/UI/线性扫描/边界
- `docs/ops-api.md` — 运维接口（curl/脚本）与典型操作
- `docs/aigu-framework.md` / `docs/aigu-theory-standard.md` / `docs/aigu-pattern-standard.md`
- `free-harness-app/src/main/resources/db/migration/` — SQL 迁移（V1 账本清理 / V2 存储所有权收尾；框架 MigrationRunner 只跑主库 `market.db`，其余库由各 Store `ensureTable`）
- `docs/architecture-audit-2026-12-23.md` — 全仓模块架构审计、已修项与按触发条件的剩余项

**历史审计与研究记录（按需）**

- `docs/factor-alpha-research.md` / `docs/alt-data-coverage.md`
- `docs/backtest-panel-performance.md` / `docs/aigu-ablation-2026-12-03.md`
