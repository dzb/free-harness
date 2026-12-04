# Freeway Harness

**AI-powered A-share stock analysis platform with LLM diagnosis, quantitative strategies, and portfolio backtesting.** Stack: Java 25+ (Freeway IoC), Vue 3 + Vite 8 + TS frontend。入口为 Web 前端与 TUI 终端客户端；脚本化走 HTTP API。

> 本文件只描述**现状**。版本变更史见 [CHANGELOG.md](CHANGELOG.md)，数据布局细则见 [STORAGE.md](STORAGE.md)。构建工具 = **jeno 0.3.5**；运行于 **freeway 2.0.2**（jeno 仓库 `https://dzb.github.io/freeway/`。2.0.0 的适配面：HttpContext→HttpExchange、Row asXxx 访问器、JsonUtils.toJson、FlowEngine.run、Contribution.addDeferred、ErrorMapper/HealthResult 契约、EventBus 频道词汇 publishEvent/subscribeEvent、StaticResourceMount.withRouteFallback；2.0.1–2.0.2 详见 freeway CHANGELOG）。

## Project

- **Owner:** `com.jujin8.freeway:free-harness-parent:0.1.8` (jeno multi-module)
- **Backend entry:** `free-harness-app/.../AgentApp.main()` — IoC container with `AppModule` + `DbModule` + `DataModule` + `DiagnosisModule`（诊断编排）+ `BacktestModule`（评分/回测）+ `PortfolioModule`（账户/组合）+ `OpsModule`（工具面/检索/运维）+ `SchedulerModule` + `FlowModule` + `HttpModule`
- **Frontend entry:** `free-harness-frontend/` — Vue 3 + Vite 8 + naive-ui + Pinia + vue-router
- **Config:** `~/.free-harness/config.toml`（优先）或 `config.json`（经 `AppConfigLoader` 装配，`HARNESS_DATA_DIR` 可重定向）

## Config

```bash
# LLM（诊断必需其一；其余可选）
LLM_API_KEY | DEEPSEEK_API_KEY   # LLM key（DEEPSEEK→LLM 自动补全）
LLM_BASE_URL                     # default https://api.deepseek.com/v1
LLM_FAST_MODEL | LLM_DEEP_MODEL  # default deepseek-v4-flash / deepseek-v4-pro
LLM_FAST_TEMPERATURE             # analyst/debate 采样温度 (0.4)
LLM_FAST_MAX_TOKENS              # fast 模型输出上限含 reasoning (16384)
LLM_THINKING_MAX_TOKENS          # PM 决策输出上限 (32768)
LLM_MAX_CONCURRENCY              # 进程级并发闸门 (4)
DIAGNOSIS_DEBATE_ROUNDS          # bull/bear 辩论轮数 0-4 (0 = 跳过辩论)
DIAGNOSIS_TIMEOUT_MINUTES        # 整跑预算 (25)
NOTIFY_WEBHOOK_URL               # 企业微信通知（WebhookClient）
SLACK_WEBHOOK_URL                # Slack Incoming Webhook（可选；与企微双通道，未配置跳过）
HITHINK_FINANCE_API_KEY          # 同花顺官方源（2s 限流）
MCP_APPROVAL                     # MCP 外部工具审批语义 (ask|allow)

# 数据目录（见 Storage）
HARNESS_DATA_DIR                 # 用户级数据根（default ~/.free-harness）
HARNESS_APP_DIR                  # app 级数据目录强制覆盖（压过启动自检）
```

**Config provider = app entry point.** `AppConfigLoader`（`AgentApp.main` 经 `.config(...)` 接入）是唯一 provider：产出完整 `AppConfig`——合并 `~/.free-harness/config.toml`（优先）或 `config.json`（嵌套键摊平 + UPPER_SNAKE 别名）、框架级联（profiles → `FREEWAY_*` env → CLI）与 api-key 补全，再加**最低优先级 AppDefaultsProvider tier**（`freeway.db.*`/端口兜底——2026-11-19 F2 起**不再写全局系统属性**，JVM 零泄漏）。所有层经 `@Symbol`/注入消费容器配置，**没有任何层 import 配置类**（注：`AppConfigLoader` 引 `freeway.boot.internal.ConfigCascade` 是**唯一登记例外**——2.0.0 无公共 standard-cascade 工厂，check-structure.sh 第 6 项门禁豁免此一处）。解析级联在 `app/ConfigBootstrap`（`sysprop → FREEWAY_` sysprop → env → `FREEWAY_` env → config.toml/config.json`），供 `AppConfigLoader` 与容器装配前的预检门（`AppModule`/`DiagnosisModule`/`AgentApp`）共用。运行时标定旋钮（`value.*`/`aigu.*`/`collect.*`）走 `market.CalibrationSettings` 单一读取面（有意 sysprop-only——`ParameterCalibrationService` 运行期全局改）。

## Commands

```bash
./build.sh                                  # 冷启动：按依赖序 build/test/package，兄弟模块发布到 vendor/
./build.sh --skip-tests                     # 同上但跳过测试（CI/前端一体构建用）
jeno build                                  # workspace 内全模块编译（首次需 jeno init --ws）
jeno test                                   # 全模块测试（hermetic；live 集见下）
cd free-harness-app && jeno package --uber  # 前后端一体 uber jar → target/dist/
cd free-harness-app && jeno run             # 启动后端（[project].main，随机端口 → runtime/http.port）
cd free-harness-market && jeno build        # 单模块编译

dist/bin/free.sh  # TUI 终端客户端（dist/ 即发行目录）
cd free-harness-frontend && npm install && npm run dev  # frontend :3000, proxies /api → discovered backend port
./scripts/build-frontend.sh                # 一键构建前后端一体 jar（dist/bin/free-harness.jar）
./scripts/check-structure.sh              # 结构门禁（检查项见脚本：package=目录/测试类名/依赖方向/旧类名/时区/freeway internal）
python3 scripts/walk_forward.py --start 2024-01-01 --end 2025-12-31 --test-days 120
                                          # 固定配置滚动 OOS 评测（不拟合参数；读 runtime/http.port）
```

**构建模型：** 模块间依赖以 jeno 原生坐标解析——本仓模块写 `vendor:0.1.8`（本地仓库由 `build.sh`
按依赖序发布），freeway 写**绝对 source** `https://dzb.github.io/freeway/@2.0.2`（jeno 0.3.5 起
描述符可携带 absolute native source，框架无需镜像进 vendor）。`vendor/` 与 `jeno.ws.toml` 都是本机
文件、不入库。日常在仓库根跑 `jeno build`/`jeno test` 时，workspace 用兄弟模块的 `target/classes`
代替已发布 jar。
日常在仓库根跑 `jeno build`/`jeno test` 时，workspace 用兄弟模块的 `target/classes` 代替已发布 jar。

**CI（`.github/workflows/ci.yml`）三个 job：**
1. `structure` — `scripts/check-structure.sh` 静态检查（不需编译，秒级；检查项以脚本为准）
2. `backend` — 安装 jeno 0.3.5 → `./build.sh --skip-tests` → `jeno test`（全模块 hermetic）
3. `frontend` — `vue-tsc` + `eslint`（0 error）+ `vite build` + **源码哈希/逻辑 chunk 一致**

live 集（真实行情源 / LLM / 子进程）由 `HARNESS_LIVE=1 jeno test` 开启；未设时自动跳过。
新增触网或启动子进程的测试**必须**贴 `@Tag("live")` 并带 `HARNESS_LIVE` 门控，否则会进 PR 门禁。

## Architecture

| Module | Role |
|---|---|
| `free-harness-kernel` | 第 0 层共享内核：DataLayout（数据布局/SQLite 连接串单一真源）+ AtomicWrite（temp+rename 原子写）。纯 JDK 零依赖，谁都可依赖、它不依赖任何人 |
| `free-harness-agent` | Agent 框架（域无关）：Ability/AnalysisAbility SPI + AgentSpec + 两能力池，ToolDef/ToolRuntime（PermissionEngine + ToolLoopGuard 守卫调度） |
| `free-harness-market` | 行情数据层：POJO/值类型 + HTTP 客户端 + SourceAdapter 采集 + SQLite 存储（store/collector/cache/migration）+ 市场域能力（quotes/portfolio/data-router…） |
| `free-harness-strategy` | Quantitative scoring (BatchScoreEngine, FactorEngine, ScoringProfile) + built-in strategy plugins (momentum/value/garp/aigu/aigu2, self-contained params) + strategy-agnostic runtime (`ScoringSignalProvider`, `TradingStrategy`+capabilities, `StrategyProvider`, `BacktestAssembly`, `ExitRule`, `KLineMarketDataAccess`) |
| `free-harness-diagnosis` | LLM diagnosis engine: 7 role analysts, debates, DAG (35 nodes — light runs 23; full runs 26 at default debate rounds 0, 31 at 2) |
| `free-harness-infra` | 非行情基础设施：web 检索（SearchChain/SsrfGuard/DocumentKnowledgeIndex）+ MCP 外部工具 + 长期记忆（MemoryStore/MemoryAbility）。域无关，只用 market 的共享原语 |
| `free-harness-backtest` | Portfolio backtesting engine + plugin host (`StrategyPlugin`/`StrategyPluginRegistry`/`BacktestAssembly`) |
| `free-harness-app` | HTTP handlers + chat/TUI + AgentApp.main() — umbrella module |

**app 层模块拆分（2026-11-19 S1）**：AppModule（错误映射/健康/静态前端/metrics）+ ChatModule（对话装配+/api/chat）+ ProfileModule（画像装配+/api/profile）+ EventStreamModule（SseHub+/api/events/stream+EventBus→SSE/Webhook 桥）+ Diagnosis/Backtest/Portfolio/Ops/Scheduler 各域模块——AgentApp 显式全装。**通知 = 受依赖方向约束的共享契约（不是 market 域对象）**：`NotificationEvent` 驻 `market.notification`（低层事件契约，market/diagnosis 只发布事件）；`WebhookClient` 驻 `infra.notification`（发送基础设施）；webhook 文本映射统一在 EventStreamModule 消费事件后发送。market→infra 反向依赖由结构门禁 3b 钉死。FlowDriver 执行器（DAG 并行 + MDC 传播 + stop 生命周期）2026-11-19 S3-2 起**驻 AppModule**（执行基础设施归 app 层；FlowDriver@default 全容器只允许一个贡献者——两个都贡献即启动失败，FlowDriverWiringTest 钉死）。

**Dependency chain:** `kernel ← agent ← market ← infra ← diagnosis/strategy/backtest ← app`；`market ← strategy` · `market ← diagnosis`（技术指标工具在 `market.indicator`，diagnosis 不依赖 strategy） · `market+backtest ← strategy`（内置插件驻留 strategy 模块） · `all ← app`（`BatchDiagnosisService` 等跨域编排服务驻留 app/diagnosis）。策略插件经 `@SubModule(BuiltinStrategyModule)` **声明式注册**（2026-11-19 S4 复验：2.0.0 子模块 contribute 排空正常，SubModuleContributionTest 钉最小对、AbilityRegistryDiagnosticTest 钉真实对 5 插件）；1.5.7 曾不排空才手工 bind，已回归。代价与契约：`StrategyPluginRegistry` 必须注入 `Supplier<List<StrategyPlugin>>` 惰性读（deferred drain 期急切 `List<T>` 被拒——freeway「仍发布中」守卫），插件空表检查在 `backtest.plugins.check` RuntimeHook.start（drain 后）。模块层：`kernel`（共享内核）← `agent`（域无关框架）← `market` ← `infra` ← `strategy`/`diagnosis`/`backtest` ← `app`（`infra` 承载 web/mcp/memory；market 反向引用 infra 为 0，无环）。

**Data layer:** 统一 HTTP 门面 = `com.jujin.harness.market.http.HttpClientFacade`（单例、无状态；重试仅 IOException、charset per-request、超时挂 HttpRequest、限流由客户端调用；`RequestOptions` 提供 per-request 重试/编码覆盖）。两套采集模式 — (a) 直接客户端 (own HTTP/TCP)，(b) `SourceAdapter` SPI → `DataFeed` → parallel collect + failover chain + health-aware routing。`DataModule` 注册 17 个 adapter（`HiThinkSignalAdapter` = 同花顺官方龙虎榜+异动, cred 8 压过东财；`HiThinkQuoteAdapter`/`HiThinkKLineAdapter` = CN 行情/日线替补, 需 `HITHINK_FINANCE_API_KEY`, 2s 限流）。CN 日线 = **raw 原始价 + 复权因子表**（`factor=qfq/raw`，与腾讯/同花顺官方 forward 一致；详见 `docs/data-layer-v2.md`）：`DataCollector`/`DataBackfillService` 写入 NONE 口径 + 每日因子；读取侧 `KLineStore.query(..., adjust)` 本地计算复权价（口径自控），消费方显式 QFQ（评分/回测/诊断/图表）；`corporate_events` 开放事件表支持任意事件源（hithink/手动 POST `/api/data/factors/{code}`）经事件法生成因子；周/月线 100% 由日线派生（`POST /api/data/periods/rebuild` 重建）。全部源限流：腾讯 500ms+熔断、Baidu 500ms、东财 1s、hithink 2s，`ratelimit.*` 可配置。东财 `push2.*` 子域间歇被 CDN 拦——所有东财客户端走 `EmRateLimiter`(1s)；板块采集 `SectorDerivedService` 用腾讯行情 API（qt.gtimg.cn）从成分股价反推兜底。`TradingCalendar` 启动时经 `HiThinkCalendarSync` 同步官方交易日历 CN 休市覆盖层（含周末补班，静态表 2022-2027 兜底）。

**Diagnosis 两条执行策略：**
- **PM 编排**（`PmLoopDiagnosis`）— **不跑 DAG**：一次工具循环里 PM 自己决定查什么数据、问哪几个分析师（`ask_analyst` 有次数上限），直接给结论。用于对话诊股（"分析下 X"）。产出 `orchestration=pm-loop`，落诊断账本但**带编排标记**——`existsToday`/`loadToday` 只认 DAG 条目，quick 结果不进批量跳过/当日回显/复盘序列（2026-11-18 审计 P0-2 收口：落账但不冒充正式记录；落账带指纹，同日同配置去重）。无投资计划/仓位，缺失效条件 → `degraded`。**禁止用于回测/批量**（必须逐日可复现）。
- **DAG**（`DiagnosisGraph`）— 23/26-31 节点固定图，用于正式诊断（`/api/analysis/{code}`、自选股每日自动诊断、回测对照）。用户说"深度诊断/完整诊断/出报告/投资计划"时从对话升级到这条路。

**DAG 细节：** DAG from `stock-diagnosis.json` (35 graph nodes; executed: light 23, full 26 at default debate rounds 0 / 31 at 2)。2 modes: light (23 nodes — collect → 7 analysts (low-weight roles pruned per style) → quality_gate → manager → assumptions → observer → plan → trader → completeness → pm) and full (26 nodes at default: adds catalyst + 2 risk rounds; debate rounds 1-4 add bull/bear pairs + the neutral referee)。Observer 在所有模式/轮数配置下都跑。Each risk round is ONE call producing all three stances, not three calls. Mode is `light` or `full`; any other value runs full。7 role analysts（`AnalystRegistry`）：Market(技术) / Fundamentals(基本面) / Sentiment(情绪) / News(新闻) / Policy(政策) / Lockup(解禁) / HotMoney(游资)，另有 CatalystHunter/AssumptionExtractor 辅助节点。Per-node key contract 在 `dag/PipelineContract`——mode-aware，各节点写什么键的唯一真源；`CompletenessGate` 按 run 自身模式的期望度量完整性。`DIAGNOSIS_DEBATE_ROUNDS`(0–4, default 0 = bull/bear 辩论与 neutral referee 跳过)；risk rounds 固定 2（`PipelineContract.RISK_ROUNDS`）。`DIAGNOSIS_MODE=agent` 走自由循环（TaskContract 约束，opt-in）。

**诊断角色命名（2026-11-17 整体设计：RoleCatalog 是唯一 id 真源）**：

命名三条规则：
1. **一个 id 三个派生** — DAG 节点 id = Ability id = ask_analyst 参数 = ctx 键前缀（`id_summary`）；
   TaskHandler 绑定键 = `@id`（同一串，只差引用符）。
2. **类别前缀只给多成员类别** — `analyst_*`(7) / `debate_*`(8) / `risk_*`(2)；单成员角色与流程
   节点用裸名（`pm`/`manager`/`observer`/`catalyst`/`assumptions`/`plan`/`trader`/`collect`/
   `quality_gate`/`completeness`/`neutral_debate`）——前缀是为同类别辨识，单成员加前缀是噪声。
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

**RoleSpec（角色行为面，2026-11-17）**：`diagnosis/prompt/RoleSpec` 是身份句的**唯一入口**——
`opening()`（角色，读 `RoleCatalog.Role.identity`）/ `openingOf(identity, market)`（非角色：辩论
双方/中立裁判/复核员）/ `openingZh(中文身份)`（复盘/心跳/复核）。身份句模板统一为
`You are a/an {IDENTITY} covering {MARKET} stocks.`，风格差异归 body/lens 而非身份句。三条钉子
（`RoleSpecTest`）：每个角色渲染后恰好含 identity 一次、模板必须带 identity+market 占位、**反回归
源码扫描**（`"You are a/an/the"` 与 `"你是"` 只允许出现在 RoleSpec 与其测试）。

**market → technical 语义修正**：原 id `market` 在金融语境指"大盘/行情"，实际职责是技术面分析——
`analyst_technical` 精确，类名同步 `AnalystTechnical`。

**历史兼容**：`RoleCatalog.normalizeLegacy()` 别名表覆盖三代旧 id（`role_market`/`market`/
`analyst-market` → `analyst_technical`；`bull_0` → `debate_bull_0`），由 `DiagnosisMemory` 与
`AnalystReport` 构造（账本反序列化）消费——**写入侧只产新 id**。`validate()` 现校验图中每个 activity 节点可解析到角色/流程白名单；
`GraphTaskBindingContractTest` 双向校验 图 task 绑定键 ⇔ DiagnosisModule 注册键（改名只改一侧会
在该节点运行时炸且已烧掉前置 LLM 调用——full DAG 实测 15 分钟损失）。

角色边界两条铁律：①manager 有质询权与综合职责、**无决策权**（不输出档位/仓位）；②PM 终审
**无工具**——证据上游齐备，职责是裁决而非补充取证。观测面：`GET /api/roles`（含 category）。

## Concept model（agent 概念模型）

| 概念 | 落点 |
|---|---|
| **Harness**（怎么跑 + 持有能力池，×1） | freeway 容器+既有装配；能力池=`agent.ability.AbilityRegistry`，守卫调度=`agent.tool.ToolRuntime`（PermissionEngine 裁决 + ToolLoopGuard 循环守卫，唯一工具出口） |
| **Ability**（领域本事 + 何时用，×N） | 工具型 `agent.ability.Ability`（tools()，进 LLM 工具面）+ **分析型 `agent.ability.AnalysisAbility`**（analyze()，可被定向追问）。工具池 23 组（70 余个静态工具）：quotes/market-data/data-router/portfolio/invalidation/screen/aigu-framework/diagnosis-run/batch-analyze/diagnosis-history/orchestration/backtest/memory/web-research/mcp-external/ops-status、profile、fundamentals（pulse/情绪/多股对比/调度状态已作为组件并入 diagnosis-history、diagnosis-run、ops-status；audit_price_factors 归位 market-data，get_profile 独立成 profile；fundamentals 提供财报/同业财务对比/一致预期/公告（含投资者关系纪要过滤）/事件读取（指数行情归 quotes）；research-reports 提供卖方研报元数据（不存全文）；macro 提供宏观核心序列（CPI/PPI/PMI/GDP/M2，市场级）；moneyflow 提供两融余额/融资净买入与北向成交额（北向日净流入已停止披露，不伪造方向）；get_signals 归市场数据；research 提供 thesis 账本、研究笔记与催化剂日历；brief 提供自选/诊断/thesis/笔记汇总简报；research-schedule 提供定时研究任务（创建/暂停/改名/删除/查看/试跑）；portfolio 增 portfolio_risk，自选语境与价格预警合并为 watchlist_*）；分析池：7 个角色分析师（`AnalystAnalysisAdapter`）。chat 选 20 组、经 `deniedTools` 收窄到 58 个核心工具（联网开关走 `/api/settings/web`）；工具面外的长尾能力由 runner 注入的 `tool_search`/`tool_invoke` 按需可达（只读自动放行，写仍走审批），其余由 UI/TUI 或专门 Agent 使用；research-manager 选 orchestration+market-data+web-research+mcp-external（DAG 管线态）/另加 quotes+aigu-framework（agent 自由循环态） |
| **Tool**（对模型露出的动作，×M） | `agent.tool.ToolDef` 唯一形状；`LlmClient.chatWithTools` 收 `List<ToolDef>` |

**工具命名约定（轮次 7 成文）**：全部蛇形（`ToolDef.validateName` 强制 `[a-z][a-z0-9_]{1,63}`）。
动词前缀对表：`get_` 单对象读 / `list_` 集合读 / `search_` 检索 / `compare_` 多对象横向对比 / `check_` 校验 / `ask_` 问询角色 /
`deepen_`·`ensure_`·`resolve_` 数据面专属 / `add_`·`remove_`·`record_`·`settle_`·`submit_` 写操作 /
`memory_`·`web_`·`mcp_` 域前缀优先。MCP 上游工具名经 camelCase→snake 转换后加 `mcp_{server}_` 前缀。
| **Agent**（= 选择结果，非容器，M:N） | `agent.ability.AgentSpec`（abilityIds + deniedTools + TaskContract）。实例：`chat`（ChatAgent）、`research-manager`（ResearchManager 经 `registry.resolve(spec, Bindings)` 取工具面）。词表外注：`*Manager`（ResearchManager=管线节点、AccountDbManager=文件连接器）不入 Ability/Tool 词表；"memory" 三义已划界（MemoryStore=长期沉淀 / ChatSessionStore=对话原始流 / DiagnosisMemory=per-ticker 复盘） |

新能力接入：实现 `Ability`（id/title/whenToUse/tools）→ DataModule contribute → 需要它的 AgentSpec 加 id（漏选无报警——能力池只对重复 id 与未知 id fail-fast）。工具调用一律走 `ToolRuntime.dispatch`，不要自己 if/else 分发。两个例外是 runner 的内置工具 `update_notes` 与长尾目录 `tool_search`/`tool_invoke`——它们由 `AgentRunner` 直接处理（`tool_invoke` 的内层调用仍经 `ToolRuntime.dispatch`，审批策略不被绕过）。

## Package Map

```text
free-harness-agent/src/main/java/com/jujin/harness/agent/
├── ability/      Ability SPI + AgentSpec + AnalysisAbility + 两能力池（AbilityRegistry/AnalysisAbilityRegistry）
└── tool/         ToolDef（唯一工具形状）/ToolRuntime（守卫调度出口）/PermissionEngine/ToolLoopGuard

free-harness-market/src/main/java/com/jujin/harness/market/
├── *.java        POJO/值类型门面 (Market, StockIdentity, TickerNormalizer/Resolver, KLineBar,
│                 StockQuote, TradingCalendar…) + 编排 (DataModule, DataFeed)
│                 （DataLayout/AtomicWrite 已迁 free-harness-kernel——S3-3）
├── model/        Market/StockIdentity 等 + DataTopic/DataItem/DataCategory + DataRequest（数据请求规格）
├── spi/          SourceAdapter/RateLimitedException
├── client/       数据源客户端 + 限流器 (Tencent/Sina/Baidu/EastMoney/HiThink/TickFlow/Cninfo…)
├── http/         统一 HTTP 门面 (HttpClientFacade + RequestOptions)
├── adapter/      17 个 SourceAdapter（fallback 优先级注册）
├── service/      业务服务 (AlertService, StockInfoIndex, QuoteService, MarketDataFacade 消费端门面,
│                 DataAvailabilityRouter——路由决策表单一真源 decide/decideAll/ensure——data-router-design.md,
│                 DataReadinessService, SectorDerivedService)
├── ability/      市场域能力 (QuotesAbility, MarketDataAbility, DataRouterAbility,
│                 PortfolioAbility, InvalidationAbility)——Ability SPI 在 agent 模块
├── store/        本地持久真源：SQLite 表门面 (KLineStore/AccountStore/FundamentalsStore/AdjustmentFactorStore/
│                 CorporateEventStore/BacktestRunRepository/InvalidationLedger/PermissionRuleStore…)
│                 + store/db/ 库连接 (AppDatabases, AccountDbManager, DbWriteGate)
│                 + 本地文件库 (CachedDataReader/DataFetchSnapshot)
├── collector/    采集写入编排 (DataCollector, DataBackfillService, IndexKLineCollector, SectorCollector,
│                 各 SyncService, PeriodKLineDeriver/PeriodsRebuildService)
├── cache/        JSONL 可再生缓存基类与实现 (JsonlCacheBase, NewsCache, SectorCache, FundFlowCache…)
├── migration/    启动迁移 (DatabaseSplitMigration, RegistryAbsorbMigration)
├── indicator/    技术指标工具 (TechnicalSummary, VolumeProfileEngine…)
├── screener/     StockScreener 实现
├── handler/      HTTP 路由按域分文件 (QuoteHandlers/DataOpsHandlers/FactorEventHandlers/
│                 SectorHandlers/WatchlistHandlers)
└── bootstrap/    MarketDataBootstrapService/FirstBootInitializer

free-harness-infra/src/main/java/com/jujin/harness/infra/
├── InfraModule        装配（IoC binding + Ability 贡献 + MCP 子进程 shutdown）
├── web/               检索沉淀 (WebToolsService, SearchChain, SsrfGuard, DocumentKnowledgeIndex,
│                      WebFetchService, DeepSeek/DuckDuckGo backend, WebResearchAbility)
├── mcp/               外部工具 (McpToolsService, McpClientProvider, McpServerConfig, McpExternalAbility)
└── memory/            长期记忆 (MemoryStore, MemoryAbility, MemoryTypes, MemoryContextBuilder
                       ——principal 身份域 / 四因子混合排序 / hits 召回强化——memory-design.md)

free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/
├── *.java        引擎门面 (DiagnosisGraph, DiagnosisResult, LlmClient/HttpLlmClient, PmLoopDiagnosis…)
├── dag/          DAG 内部 (PipelineContract, CompletenessGate, DiagnosisInterceptor, DiagnosisKeys)
├── role/         RoleCatalog（角色 id 唯一真源）+ AnalystRegistry + Analyst SPI
├── analyst/      7 分析师 (AnalystTechnical/Fundamentals/Sentiment/News/Policy/Lockup/HotMoney)
│                 + AnalystBase 模板 + AnalystAnalysisAdapter（分析型能力适配） + AnalystSearchTools
├── node/         CatalystHunter/AssumptionExtractor（辅助节点）
├── store/        JsonlDiagnosisStore, DiagnosisSearchIndex, DiagnosisSummaryFormatter
├── ability/      ResearchOrchestrationAbility（编排工具面） + DiagnosisHistoryAbility（历史查询）
├── memory/       DiagnosisMemory（per-ticker 诊股复盘）
├── experience/   ExperienceLoop（经验闭环 C1/C2：矛盾复盘/票据巡检）+ AgentHeartbeat/
│                 HeartbeatClock（心跳 §7：四相节拍/StateDigest/no-op 空转/行动白名单）
├── runner/       LlmTurnChat（TurnChat 端口适配）+ LlmReviewPolicy（复核裁定，fail-open）
├── prompt/       DiagnosisPrompts, RoleSpec, StyleDirectives, PmOutputContract, MarketLabels, TokenEstimator
├── report/       ReportGenerator
├── search/       SearchRouter
├── debate/       DebateBullBear, DebateNeutral, DebateRisk, BiasHunter（观察员节点）
└── manager/      ResearchManager

free-harness-app/src/main/java/com/jujin/harness/
├── app/          AgentApp, AppConfigLoader, ConfigBootstrap, MetricsCollector
├── app/diagnosis/  DiagnosisModule（诊断编排/LLM）+ DiagnosisRunService/DiagnosisInFlight/
│                   BatchDiagnosisService + handler/（Diagnosis/BatchDiagnosis/DiagnosisTrend/
│                   Report/Compare）
├── app/backtest/   BacktestModule（评分/回测/标定）+ BacktestRunService/ParameterCalibrationService/
│                   BacktestAbility + handler/（Backtest/BatchScoring）
├── app/portfolio/  PortfolioModule（账户/组合）+ AccountTradingService + handler/（Portfolio/Account）
├── app/ops/        OpsModule（工具面/检索/运维）+ DataPackService + handler/（Ops/Memory/Search/System/Tool）
├── app/boot/       BootModule（首启引导：/api/boot/* 三端点 + 预置自选 seed）+ BootstrapService——docs/first-run.md
├── app/web/        HandlerSupport/ResponseMapper——跨域 HTTP 支撑（requireLlm/心跳/事件映射）
├── app/chat/     ChatAgent, IntentClassifier, ChatMessage/MessageBlock, ChatSessionStore,
│                 ChatBlockStore（工具结果 sidecar）, ChatHitlStore,
│                 SessionConsolidator（记忆线 M2：会话收尾巩固 L1 提炼/L2 升格——memory-design.md）
│                 + handler/ChatHandlers（对话路由）
├── app/profile/  ProfileGuidanceAgent, StyleMatcher, StyleBasedStockPicker, UserProfileStore
├── app/scheduler/ SchedulerModule（8 个每日任务 + 心跳 5 分钟 tick + 自定义研究任务：只读 brief，固定预算/结果出口）+ SchedulerAdmin
├── app/tui/      TuiMain（JLine 3 终端客户端）
```

## API Quick Reference

路由分驻 7 个模块 handler 组（DataModule / DiagnosisModule / BacktestModule / PortfolioModule / OpsModule / AppModule / SchedulerModule）——精确参数以 grep `Route.get/post/delete` 为准。

**契约真源 = 本节速查（人读）+ Route 注册（机器精确）**。**不建 openapi.yaml**（2026-11-12 评估关闭）：API 消费者全在仓内（Vue 前端手写 fetch / TUI / 脚本），无跨边界契约需求；freeway `Route` record 无 schema 元信息（自动生成不可能，手写必与代码漂移——失真契约比没有更危险）。若未来对外开放 API 或需要生成前端 TS 类型，届时基于真需求再评估。

- **行情/数据（DataModule）**：`GET /api/quote/{code}`、`/api/quotes/batch`、`/api/quote/{code}/kline`、`/api/cn/indicator/{code}/{name}`、`/api/screen`、`/api/sectors/{trend,acceleration}`、`/api/datafeed`、`/api/alerts`（+POST、`/api/alerts/remove`）、`/api/watchlist/{market}`、`/api/watchlist/overview/{market}`
- **数据运维（DataModule）**：`/api/data/{collect,stats,freshness,coverage,readiness}`、`POST /api/data/backfill`（+progress、DELETE）、`POST /api/data/periods/rebuild`、`POST /api/data/factors/{code}`、`/api/data/events/{sync,import,audit}`
- **账户与工具面（DataModule；scheduler 两路在 SchedulerModule）**：`/api/accounts`（+`/{id}`）、`/api/tools`（观测能力池/工具面）、`/api/tools/mcp/{servers,status,reload}`、`POST /api/tools/invoke`（前端按钮 = 工具投影）；`/api/scheduler/{status,trigger/{name}}`（SchedulerModule）
- **诊断（DiagnosisModule）**：`GET /api/analysis/{code}`、`/{code}/stream`（SSE）、`/{code}/history`、`/{code}/report`；批量 `/api/analysis/batch/{market}`；`/api/diagnosis/search`（FTS）
- **批量评分与回测（DiagnosisModule）**：`/api/batch/{run,status,recommendations}`；`POST /api/backtest/run`、`GET /api/backtest/latest`、`/api/backtest/jobs`（+`/{id}` 凭据跨重启）、`/api/backtest/calibrate`（列表与提交）、`GET /api/calibration/proposals[?status=]` + `POST .../{id}/decide`（标定提案审批）
- **组合与记忆（DiagnosisModule）**：`/api/portfolio`（+`POST /api/portfolio/execute`——真金白银 interlock：缓存命中一律 409 拒绝执行，成交只吃本次新鲜计算的 full DAG 结论，用旧结论须显式 rerun 刷新，审计 2026-11-18 A3 确认为有意设计）、`/api/memory`（+`/{code}`、`/{code}/reflect`）、`/api/invalidations`、`/api/compare`、`/api/pulse/{code}`、`/api/sentiment/{market}`、`/api/search`、`/api/dag`、`/api/analysis/stats|health`、`/api/health/all`、`/api/heartbeat/status`（心跳观测面）、`/api/memory/stats`（长期记忆观测面——`/api/memory` 家族是 DiagnosisMemory 诊股复盘）
- **对话与画像（AppModule）**：`POST /api/chat`、`GET /api/chat/stream`（对话 SSE：start→tool×N 实时→result，形状与 POST 同）、`GET /api/chat/history`（`?sessionId=` 附消息流；响应含 current）、`POST /api/chat/attachment`（附件上传）、`POST /api/chat/session/{new,switch,rename,truncate}`（多会话生命周期/编辑重发截断）、`/api/chat/session`（DELETE）、`POST /api/chat/hitl/respond`（审批恢复）、`/api/profile`（GET/PUT）、`GET /api/metrics`、`GET /api/events/stream`（SSE）、`/api/admin/{export,import}-datapack`、`GET /api/runtime/description`、`GET /api/routes`（路由身份清单）、`GET /api/roles`（诊断角色目录）
- 基础设施：`GET /healthz`（HealthFilter 聚合各 HealthCheck）

## Storage

SQLite 多库 + **两层所有权**（app 级 `HARNESS_APP_DIR` 机器共享 / 用户级 `HARNESS_DATA_DIR` per-OS-user，缺省 `~/.free-harness`；所有路径经 `kernel.DataLayout` 单一真源（2026-11-19 S3-3 起驻 free-harness-kernel，第 0 层共享内核），SQLite 连接串单一口径 `DataLayout.sqliteUrl`）：

- **app 级 `<install>/data/market.db`**（启动自检一次定死，按顺序命中即停：`HARNESS_APP_DIR` 显式设置 → 部署态安装目录有 `market.db` → 部署态用户池 `$HARNESS_DATA_DIR/data` 有 `market.db` → 首启（两处都无库）安装目录可写则用它、否则用户池；开发态恒 `$HARNESS_DATA_DIR/data`。选中的目录必须可写，否则启动失败并给出 `chown` / `HARNESS_APP_DIR` 两条出路；`boot.json` 记 `appDataDir`，与本次解析不一致视为首启重新自举） — 公共/可再生：kline_*/factor_daily/fin_data/corporate_events/universe/universe_history/data_coverage/documents（~1.9GB，不按 OS 用户复制）
- **app 级 `experiments.db`** — agent 级实验闭环：backtest_runs（回测 job 历史，凭据跨重启）+ invalidation_tickets（假设验证账本）+ calibration_proposals（标定提案账本：proposed→approved|rejected 一次定型，agent 有实验权无产线权）
- **app 级 `memory/`** — agent 记忆分片（markdown shard 真源 + FTS）
- **用户级 `accounts/{id}.db`** — 每账号全态：account_info（元数据）+ account_state（现金）+ watchlist/holdings/trades。文件即账号，**目录扫描即注册表（`AccountDbManager.storedIds`）**；成交=trade+holdings+cash 单文件事务
- **用户级 `sessions/`** — 对话会话落盘（sess_*.json + {userId}.session）
- **用户级 `diagnosis/`** — 诊断历史 JSONL（真源）+ `search.db`（FTS 派生索引，可重建）

存量部署的旧布局由启动迁移自动收编（VACUUM INTO 快照 → 逐表复制 → 行数校验 → 旧库留档 `.bak` 系后缀），无需手工干预；迁移先于目录初始化执行。

## Conventions

- **Freeway IoC wiring:** `ModuleEx.bind(Binder)` — `b.bind(Iface.class).to(Impl.class)`, `b.contribute(Type).add(...)`。`@Inject` constructors；Binding 只有两态：`.to(Class)`（构造注入够用时的首选）与 provider `.to(c -> ...)`（freeway **没有 `.to(instance)`**）。**扩展点贡献分两态（2.0.0）**：实例 → `.add(value)` / `.add(id, value)`；类与工厂 → `.addDeferred(Class)` / `.addDeferred(id, factory)`（deferred drain 期构造——eager `List<T>` 构造参数此时会被拒，跨模块聚合用 `Supplier<List<T>>` 惰性读，见 DataFeed）。
- **Freeway 2.0.0 HTTP**：handler 签名是 `HttpExchange`（原 HttpContext）；`ErrorMapper.map(ex) → Optional<ErrorResponse>`（mapper 只映射不写响应，服务器统一写出）；`HealthCheck.check() → HealthResult(ok()/unhealthy(detail))`；`DataFeed` 注入 `Supplier<List<SourceAdapter>>` 惰性取适配器。`List<T>`/`Map<String,T>` 消费 contribution（`Extension<T>` 不可注入）；`Container` 不可注入（只经 RuntimeHook/provider 获取，hook 交付落实例字段如 `SchedulerAdmin`）。经 `.to(Class)` 绑定的类构造器一律标 `@Inject`（freeway 构造器选择：@Inject 优先 → 无参 → 最多参，不赌回退）。跨模块 hook 排序用 `beforeIfPresent/afterIfPresent`（严格校验下 before/after 指向未安装 id 会启动失败）。
- **Logging:** SLF4J → JUL。Config file at `free-harness-app/src/main/resources/logging.properties`. Root INFO; `com.jujin.freeway`=WARNING; `com.jujin.harness`=INFO. DEBUG ↔ FINE。
- **Tests:** Real integration tests (live APIs, no mocks/stubs). Spread across modules: `free-harness-app`, `free-harness-diagnosis`, `free-harness-backtest`, `free-harness-strategy`, `free-harness-market`。整容器启动的测试必须设 `harness.data.dir`/`harness.app.dir` 沙箱，否则会写进真实数据目录。
- **Multi-account:** `AccountStore`；账户绑定 investStyle（诊断风格随账户）；**universe（采集域，bootstrap 全市场同步）与 account_watchlist（用户自选）语义分离** — 采集/评分/新鲜度吃 universe，诊断面吃账户自选。API `?account=` 缺省 default 账户。chat 用户 id 与 web/TUI 同源（`ChatAgent.DEFAULT_USER_ID`）。诊断入口同样吃 `?account=`——accountId 随 run 进 FlowContext（`KEY.ACCOUNT_ID`），长期记忆按账户召回（缺省账户并集）。
- **Prompt 工程纪律（三条，对标 cindy）：**
  1. **前缀稳定性** — system prompt 前缀保持字节级稳定（动态内容一律后置：数据/风格/记忆块放 user 消息或 system 尾部）。前缀漂移打穿上游 prompt 缓存，成本与时延双输。
  2. **优先用代码，不用 prompt** — 确定性行为（拦截、钳制、上限、降级）落在代码层（PermissionEngine / ToolLoopGuard / parseResult 钳制 / 守卫预算），prompt 只负责语气与判断标准。prompt 劝阻不可依赖。
  3. **prompt 改动门禁** — prompt 与代码同权：改动须过编译 + 相关单测（LLM 桩测试钉住解析契约），输出格式键（`KEY.LLM_*`）变更属契约变更，须同步 `PipelineContract`/消费方并跑回归。
- **缓存禁令清单（前缀稳定性的可执行细则，cindy §3.1 对标）——以下动作一律禁止：**
  - 往稳定前缀塞每轮都变的内容（时间戳/随机文案/易变计数器/按当轮 query 检索的记忆块）
  - 调整既有段拼接顺序——段序是契约（`PromptSections.Section` order 声明化，发布后不改序）
  - 会话中途增删工具定义（chat 面 tools 数组每轮重建，属缓存友好的稳定集——勿按轮开关工具）
  - 逐轮可变信息进 system——走 user 消息后缀并去重（"逐轮不等于每轮重复"，参照 `latest_reminder` 日期快照语义）
  - 快照语义：会话级稳定内容（长期记忆索引）**会话首注入时快照、会话内不刷新**（`ChatSessionStore.memorySnapshot`；cindy MEMORY.md 同款），动态召回走工具按需取
  - 段预算：会话前静态可判定的超限 fail-fast（`PromptSections.BudgetExceeded`），运行时动态体量才走降级裁剪
- **prompt 改动须附缓存率实测**（cindy §3.4 对标）：涉及 system prompt/工具面的 PR 写明命中率前后对比（`/api/metrics` 的 `llmCacheHitRate`，DeepSeek `prompt_cache_hit_tokens` 口径）；直连官方基准 ≥0.8，显著回落即前缀被改动破坏。
- **Stock identity:** `StockIdentity(code, name, market)` → `StockInfo` (Exchange, Board, area, industry, conceptTags)。`StockInfoIndex`（~6000 CN 股票，5 段式搜索）+ `StockInfoEnricher`（缓存/持久层；concepts 由东财 `ConceptBlocksAdapter` 提供）。`TickerNormalizer` 6 位 A 股归一，`TickerResolver` 中文名/简称→代码。
- **Investor profiles:** 4 profiles (momentum/value/garp/quant). `InvestStyleProfile` hard-caps max position.
- **LLM clients:** `FastLlmClient` (analysts + debate/risk + trader, 16K), `DeepLlmClient` (plan/catalyst/observer/neutral, 16K), `ThinkingLlmClient` (PM final, 32K + reasoning)。重试集中在 `HttpLlmClient`（429/408/5xx 指数退避 + Retry-After + 空/解析失败重试，单次调用最多 3 发；analyst 节点不各自重试；失败文案"暂不可用"）。Unparseable/truncated LLM output fails loudly; collect/plan/trader/pm failure aborts the run (never persisted/cached)。
- **Tool 返回契约:** 成功返回中文纯文本或 JSON（JSON 首字符 `{`/`[`，字段名英文）；失败返回一句中文原因，
  不伪造数据；成功但降级的结果**不得包含「不可用」三字**（`AgentRunner` 会判成失败），用「降级/未配置/走兜底」；
  列表/检索类结果必须有硬上限并在文案里给总数。当前上限：screen 20 / news 20 / 公告 30 / 财报 12 季 /
  同业财务对比 2–5 只 / 事件研究 1–10 个事件、窗口 ≤20+30 交易日 / 一致预期 20 / 公司事件 50 /
  板块成分 100 / thesis 列表 100 / 研究笔记 50 / 催化剂日历 50 / 研究简报 20 只自选+20 条笔记 /
  数据源健康 30 行；报告导出正文上限 20 万字符。
  **边界层**：工具可返回 `ToolReply(text, ok, degraded, legacy, meta)`；旧工具字符串自动 legacy 包装。
  LLM 只消费 `text`；执行账本、`/api/tools/invoke` 与分类消费 `ok/degraded/meta`——非 legacy 用显式状态，
  legacy 回落文本启发式（degraded 视为成功）。已接入显式状态：get_quote / search_news / get_fund_flow / get_signals。
  `ToolRuntime` 每次调用打一行 `[tool-call] <tool> status=ok|degraded|failed|legacy elapsed=<ms>ms`，
  降级另打 `[tool-degraded] <tool> (<ms>): <原因>`（WARN）。降级率统计：
  `python3 scripts/tool_degraded_rate.py [--hours 24] [--dir <logs>]`（表格输出，legacy 单列不计率）。
- **通知唯一出口 = `WebhookClient`**（企微 + Slack 双通道）：market/diagnosis 只发布 `NotificationEvent`，
  由 `EventStreamModule` 统一格式化发送；降级巡检直接调 `WebhookClient`。结构门禁第 7 项禁止绕过直连。
- **No secrets in code.** All API keys and URLs via env vars or `~/.free-harness/config.toml` / `config.json`.
- **分支与 PR：合并即删（2026-11-24 固化）** — 一个 PR 一个分支；合并后本地 `git branch -d`，
  远端分支由仓库的「Automatically delete head branches」自动清理（已开启）。worker 用完的
  worktree 立刻 `git worktree remove`，不要跨任务复用同一个（`target/` 会累积到几百 MB）。
  背景：2026-11-23 一次性积到 **104 个已合并分支 + 2 个残留 worktree（890MB）**——
  当时每个 PR 顺手删一下就没事，攒起来却要专门做一次清理。
- **管理端点鉴权（A16）**：HTTP 默认只绑 `127.0.0.1`（freeway `HttpServerConfig.DEFAULT_HOST`）。
  显式改 `freeway.http.server.host` 时启动打 WARN；配置 `HARNESS_ADMIN_TOKEN` 后，
  **非 loopback** 来源访问 `/api/admin/**`（DataPack 导入导出）与 MCP server 管理端点
  （`/api/tools/mcp/reload|servers*`）必须带 `Authorization: Bearer <token>`，
  loopback 来源免 token（本机 Web UI 不受影响）。反代在 loopback 转发远程流量时按本机对待，
  这种部署需在反代层鉴权。
- **Frontend:** Vue 3 Composable API + TypeScript（naive-ui / lightweight-charts / pinia / vue-router）。5 Pinia stores (market, account, diagnosis, ui, notification)。7 routed views (Home/Chat/Backtest/Batch/Sector/Settings/Agent, lazy-loaded)；个股诊断不是独立路由——HomeView 内嵌 `DiagnosisPanel.vue`。
  单测：vitest 5（`npm test` / `npm run test:coverage`，`src/**/*.spec.ts`，node 环境）——覆盖纯逻辑
  （诊断归一/SSE 解析 / 统一 api 客户端 / store / 阶段顺序）；组件渲染（@vue/test-utils，jsdom 环境）：
  `DiagnosisPanel` / `NApprovalCard` / `NToolTrace` / `SectorPanel` / `ChatPanel` / `AppHeader`。
  CI frontend job 已含 `npm test`。
- **Frontend agent 化（frontend-agent-design.md）**：动作域按钮经 `POST /api/tools/invoke` 走 ToolRuntime（按钮 = agent 工具的 UI 投影，用户点击=授权、DENY 规则仍拦）；渲染域（图表/列表/SSE）保留 REST。`api/agent.ts` client + `NToolInvoke` 组件。
- **Frontend agent 化全景**：F1 会话层（NApprovalCard 审批卡 web HITL 全通 / NToolTrace 轨迹卡 / ChatResponse.ToolTraceResponse）+ F2 AgentView 状态面（/agent 路由：能力池/心跳/任务/记忆/标定提案审批）+ F3 三视图"问 Agent"入口（uiStore.chatDraft 通道）。
- **Chat 体验面（对标 chat-demo）**：对话走 `GET /api/chat/stream` SSE（工具调用经 AgentRunner.toolObserver 实时出轨迹卡；result 复用 POST 同形状）；多会话（header 下拉切换，meta sidecar 落盘归属）+ 历史恢复 + 编辑重发（服务端 truncate 同断真源）+ 附件（📎/粘贴截图/拖拽；文档抽文本注入、图片走多模态 content parts，附件内容不落历史只随轮注入）。

## Operations

**运行时护栏（不变量）：**
- LLM 全局闸门 `LLM_MAX_CONCURRENCY`(4) + 退避；`DIAGNOSIS_TIMEOUT_MINUTES`(25) 整跑预算；SSE 断连→`ctx.stop()` 中止
- collect/plan/trader/pm 失败或 stop → run 抛错不落缓存；pm-loop 的兜底失败仍落账
  （`status=failed`）但 `findCached`/`existsToday`/`loadToday` 一律排除，不冒充当日完成；
  诊断入口 `DiagnosisInFlight` 同 (market,code,style,mode) 409；组合回测 `BacktestGuard` single-flight + 开跑 `resetRunCaches()`
- 维护窗口 `MaintenanceGuard`（DataPack 导入）：进入时拒绝新工作单元、排空在途（30s 上限，
  `maintenance.drain.timeout.ms` 可覆盖）；导入走「临时目录解压 → integrity_check（file: URI 只读——
  sqlite-jdbc 对裸路径 `?mode=ro` 不剥查询串，实证建出字面空文件）→ 两级关池 → ATOMIC_MOVE
  替换 → 失败自动回滚」。lease 覆盖：诊断 / 组合成交 / 批量评分 / 回测 job+同步端点 /
  调度任务（定时+手动）+ 启动自愈，维护中 503 或 skipped-maintenance；**两级关池**：可恢复池
  （AppDatabases/账号库，失败中止可恢复）→ 主 market.db 池（freeway Database close **不可逆**，
  最后关，关成功即承诺换库，导入响应带 `restartRequired`——重启生效，此后 market.db 访问 fail-fast）
- 诊断读取契约：`DiagnosisScope{FORMAL, ALL}`——`loadLatest`/`loadRecent` **默认 FORMAL**
  （排除 `orchestration=pm-loop`）；只有 `/history?scope=all` 显式请求才返回 quick，
  且响应保留 orchestration 供 UI 标记（落账不冒充正式记录）
- CN 日线唯一写入方=DataCollector（read-through 亦委托之），口径切换单事务；两条评分/回测入口的价格口径一致性由 `KlineAdjustConsistencyTest` 钉死（QFQ ≤ raw）
- 调度任务 per-task 互斥（定时与手动 trigger 共用）+ **30s 墙钟 tick 判定**（`过点 && 今天没跑过`；休眠/挂起后醒来首拍即补跑，不再依赖 `ScheduledThreadPoolExecutor` 的 nanoTime 延迟——那是 `CLOCK_MONOTONIC`，休眠期间不前进）；状态文件原子写
- 复权不变量：HFQ=raw×factor(t)/factor(t₀)；周/月线仅由日线派生（回补周一/月首+范围删旧自愈）
- 长任务运维：`setsid` + 写 `~/.free-harness/logs/`——app 进程退出会带走同组子进程，`/tmp` 可能被系统重启清空

**P1 安全/一致性（2026-12-01）：**
- `CsrfFilter` 对 `/api/**` 写方法校验 `Origin`/`Referer` 与 `Host` 同源（loopback 允许端口不同，
  兼容 Vite 代理）；无浏览器头的 curl/TUI 放行。
- HITL：`ChatHitlStore.take` 原子消费，同一 `toolCallId` 只能恢复一次；`resume` 带 `sessionId`
  时校验归属，前端审批卡已回传。
- `memory_write` 走审批（会注入后续 system prompt），`memory_search` 只读免审。
- 策略 id：插件 id 精确优先，未知 id fail-fast（不再静默回落 VALUE）；评分缓存文件名带
  `ScoringProfile` 权重指纹，legacy 无指纹缓存不再迁移复用。
- 长尾目录（`tool_search`/`tool_invoke`）尊重 `AgentSpec.deniedTools`，被排除工具不会经目录复活。
- CI 产物一致性用 `build-info.json` 源码哈希 + 逻辑 chunk 集合（不比较跨平台 chunk 哈希）；
  `check-structure.sh` 加 `set -e`，脚本自身的失败不再静默。
- `POST /api/scheduler/trigger/*` 与 `POST /api/tools/invoke` 同受 `AdminAuth` 保护；
  SSRF 拒绝 ULA/文档段/组播；附件 docx 解压上限 20MB、PDF 200 页。
- 前后端版本单源（0.1.8），`check-structure.sh` 第 8 项校验；假绿测试不再静默跳过。

**批次 B（2026-12-02）：**
- `universe_history(trade_date, code, name, is_st)` 前向快照：启动自举/盘前/收盘采集后写入；
  同日覆盖，幂等。
- 评分读取身份改为 `StockInfoIndex.getIdentity(code, asOf)`：有快照覆盖时按快照名称/成员过滤 ST，
  无覆盖回退当前索引；候选集仍来自当前索引（退市股缺口待补）。
- `BacktestResult.universeCoverage` 暴露 COVERED/PARTIAL/NONE/UNKNOWN 与首末快照，
  `COVERED` 不宣称候选集无偏。
- `scripts/walk_forward.py`：固定配置滚动 OOS 窗口评测，不做参数拟合。

**策略引擎归并（2026-12-03）：**
- `AiguEngine` 是唯一决策引擎；`AiguPolicy.production` / `research` 是 `aigu` / `aigu2`
  两个 preset，插件 id 与 `strategyId` 不变。
- `AiguStrategy` / `Aigu2Strategy` 只剩薄适配（`@Deprecated`），不再各自维护决策逻辑；
  旧 `aigu.*` / `aigu2.*` 配置键继续生效。
- 2025Q1 对照：两 preset 的旧实现与新引擎 metrics/订单/持仓完全一致；后续策略优化只在
  policy 层做消融，不再复制引擎。

**数据源与补数：**
- 源恶化时的直补脚本驻 `scripts/`：`backfill_cn_kline_sina*.py`（新浪→sqlite NONE 口径，只补 `trade_date > db_max`；重叠区价格 0.1% 零容忍 + 逐股量纲手/股探测）与 `backfill_cn_index_sina.py`（指数，量纲 /100）。脚本统一经 `scripts/harness_layout.py` 解析库路径（与 Java `kernel.DataLayout` 同一套语义：`HARNESS_APP_DIR` 强制覆盖 → 部署态「安装目录有库优先，其次用户池，首启安装目录可写则自包含」/ 开发态恒 `$HARNESS_DATA_DIR/data`；脚本恒住仓库内 = 开发态，旧 `store/sqlite/*.db` 仅作只读回退并告警），**不要再写死路径** —— 2026-11-06~08 布局连改三版（`freeway.db`→`harness.db`→`<appDataDir>/market.db`），硬编码的 9 个脚本曾全部失效。补完必须 `POST /api/data/periods/rebuild` 重建周/月线（异步，GET 同路径轮询）
- 新浪 money 接口有惩罚窗口：burst 并发（≥3 worker）后 ~10 分钟全返回空 json，慢速（1req/2s）可绕过；尾部 empty 大半是停牌/退市股，需 `sina最新<=db_max` 甄别
- **第二锚点降级（自动）**：腾讯熔断（`isBlocked`）或返回空时，`SinaKLineClient` raw 增量自动补齐有基准的代码——经 `AnchorValidator` 重叠区校验（OHLC 0.1% + 量纲）通过才写 NONE，校验不过留待主源（宁缺勿污染）；`-Dcollect.sinaFallback=false` 关闭。量纲按板块：主板/创业板 新浪按股→手（/100），**科创板 688 新浪与腾讯同为股（不要 /100）**。实时报价同策略：`QuoteService` 腾讯→`SinaQuoteClient`→本地 PE/PB 补齐；估值分位/股息率走 `get_valuation_history`（`ValuationService`：本地财报 TTM×前复权价，送转摊薄校正）。
- 920xxx（北交所）：日线采集与周/月线派生已全量覆盖（新浪 `bj` 前缀 + rebuild 实测可派生 92 前缀）；主源限流时增量走第二锚点自动降级 + 慢补脚本 + 源恶化 webhook 告警前置。新日期无 factor_daily 行时 QFQ 读取降级（factor=1），由 `forceSyncFromRatio`/`syncFromEvents` 自愈

**价值策略标定（`GateRules`）：**
- 三层门 = 质量门 `valueQualityPass`（ROE>0 / 净利 YoY 跌幅>30% 两次拒 / opCFps÷eps≥0.3 / 资产负债比≤10）+ 入场评分门 + 走势门；入场门之上叠**资产类别门** `valueClassPass`（便宜度≥60 / 股息率≥1% / PS强度≤65 / ROE强度≥15）
- 标定旋钮：`-Dvalue.entryValueMin/-Dvalue.entryFundMin/-Dvalue.valuationMin/-Dvalue.entryPct/-Dvalue.gateDeclineQuarters`（默认 45/40/45/0/16）+ `-Dvalue.class{On,Cheap,Div,PsMax,Roe}`（`classOn=0` 回纯分数口径）
- 标定结论：类别门开启后 2024-2026 区间显著超额（+33pp 级），2023 无边际；每交易日入池收窄到几十只 → 批量评分跌穿 `MIN_BATCH_COVERAGE=400` 回退逐股串行（单轮回测 ~12 分钟）；类别门开启后批量评分的价值池 = 可买清单

## Supplemental Documentation

- `README.md` — 项目简介与快速上手
- `CHANGELOG.md` — 版本变更史（现状文档不写历史）
- `STORAGE.md` — 数据模型全貌：目录布局、SQLite schema、缓存 JSONL 格式、文件生命周期
- `LESSONS.md` — 工程教训：构建/打包陷阱、退出码与管道、进程管理、诊断方法、设计不变量
- `SECURITY.md` — 安全策略/威胁模型/漏洞报告
- `TASTE.md` — 设计与审美偏好：文档/命名、诚实降级、代码结构、协议形状、前端交互、流程
- `AUDIT-2026-11-19-R4.md` — 第三 / 四轮审计合并报告：r3 复核、r4 结构收敛、门禁变化、残留清单
- `docs/data-layer-v2.md` — CN 日线 raw+复权因子 V2 设计
- `docs/data-layer-v3.md` — 事实/派生分层 × 覆盖账本 × 事件驱动因子（现行契约）
- `docs/agent-autonomy-design.md` — agent 自主能力设计（已实施）：复核层 / 长自由循环 /
  经验闭环 / 心跳
- `docs/memory-design.md` — 记忆线设计（M1/M2/M3 已实施）：身份域 principal /
  四因子混合排序 / 会话收尾巩固两级管线
- `docs/strategy-design.md` — 策略与回测架构：策略、因子体系、标定流程
- `docs/strategy-plugin.md` — StrategyPlugin 插件宿主契约（第三方策略接入）
- `docs/configuration.md` — 全量配置参考（LLM/诊断/HTTP/数据目录）、默认值与 provider 解析
- `docs/first-run.md` — 首次启动流程：准备页门禁、预置自选、快速采集、后台补数编排
- `docs/ops-api.md` — 运维接口（无界面入口，给 curl/脚本）：采集/深补/覆盖账本/周期重建/源健康/数据包，含典型操作与限流节奏
- `free-harness-app/src/main/resources/db/migration/` — SQL schema 迁移（V1 账本清理 / V2 存储所有权收尾；框架 MigrationRunner 只在主库 market.db 上跑，其余三库由各 Store 自带 ensureTable）
- `docs/aigu-framework.md` — 艾古量化框架（五公理/基元/R1-R8/过滤/结论），代码入口 `AiguFramework`
- `docs/aigu-ablation-2026-12-03.md` — aigu 消融记录：runner、2025Q1/2025-04 负结果与 breadth 单事件 caveat
- `docs/backtest-panel-performance.md` — 因子面板预热/基本面预载/复权回看窗口与 2022–2024 OOS 结果
- `docs/factor-alpha-research.md` — 横截面因子 IC 与 top-N 组合研究（含基准修正）
- `docs/alt-data-coverage.md` — 资金流/公告/研报/板块历史的覆盖审计与 B 可行性结论
- `docs/factor-panel-design.md` — 因子面板设计（多策略回测/调权复用，稳定因子与门禁快照）
- `docs/aigu-theory-standard.md` / `aigu-pattern-standard.md` — aigu 策略触发链、门禁与回测标定记录
