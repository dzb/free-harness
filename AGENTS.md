# Freeway Harness

**AI-powered multi-market (CN/US/HK) stock analysis platform with LLM diagnosis, quantitative strategies, and portfolio backtesting.** Stack: Java 25+ (Freeway IoC), Vue 3 + Vite 8 + TS frontend.

## Project

- **Owner:** `com.jujin8.freeway:free-harness-parent:0.1.3` (Maven multi-module)
- **Backend entry:** `free-harness-app/.../AgentApp.main()` — IoC container with `AppModule` + `DbModule` + `DataModule` + `AnalysisModule` + `SchedulerModule` + `FlowModule` + `HttpModule`
- **CLI entry:** `free-harness-cli/.../Fa.java` (picocli, 32 subcommands, talks to backend via HTTP)
- **Frontend entry:** `free-harness-frontend/` — Vue 3 + Vite 8 + naive-ui + Pinia + vue-router
- **Config:** `~/.free-harness/config.json` (loaded by `AgentConfigLoader`)

## Commands

```bash
mvn install -DskipTests                      # build everything
mvn test                                     # all tests (live API, no mocks)
mvn -pl free-harness-app test -Dtest=XxxTest  # single test
mvn -pl free-harness-app exec:java -Dexec.mainClass=com.jujin.harness.app.AgentApp  # run backend (random port → ~/.free-harness/runtime/http.port)
mvn -pl free-harness-app package -DskipTests && java -jar target/free-harness.jar
mvn -pl free-harness-cli package -DskipTests
java -jar free-harness-cli/target/free-harness-cli-*.jar diagnose 600519  # CLI diagnosis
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
| `free-harness-cli` | Picocli CLI, 32 subcommands, pure JDK HttpClient |

**Dependency chain:** `data ← strategy` · `data ← analyst`（技术指标工具在 `data.indicator`，analyst 不依赖 strategy） · `data+backtest ← strategy`（内置插件驻留 strategy 模块，backtest 不依赖 strategy） · `all ← app`（`BatchDiagnosisService` 等跨域编排服务驻留 app/analysis）。策略插件经 `b.contribute(StrategyPlugin.class)` 注册，`BuiltinStrategyModule`（strategy 内）由 `AnalysisModule` install。

**Data layer:** 统一 HTTP 门面 = `com.jujin.harness.data.http.AgentHttpClient`（单例、无状态；重试仅 IOException、charset per-request、超时挂 HttpRequest、限流由客户端调用；`RequestOptions` 提供 per-request 重试/编码覆盖）。两套采集模式 — (a) 直接客户端 (own HTTP/TCP)，(b) `SourceAdapter` SPI → `DataFeed` → parallel collect + failover chain + health-aware routing。20 adapters registered in `DataModule`（`TickFlowKLineAdapter` commented out, needs API key; `Mootdx` removed — TDX public servers 半废空返回; `FuyaoClient` removed — source 403/404, concepts 由东财 `ConceptBlocksAdapter` 接管; `HiThinkSignalAdapter` = 同花顺官方龙虎榜+异动, cred 8 压过东财; `HiThinkQuoteAdapter`/`HiThinkKLineAdapter` = CN 行情/日线替补; 需 `HITHINK_FINANCE_API_KEY`/`hithink.apiKey`, 2s 限流）。CN 日线 = **raw 原始价 + 复权因子表**（V2，见 `docs/data-layer-v2.md`）：`DataCollector`/`DataBackfillService` 用腾讯 day(raw) 写入 NONE 口径，切换时用存量 qfq 比值生成每日因子（`factor=qfq/raw`，与腾讯/同花顺官方 forward 实测 100% 一致）；读取侧 `KlineStore.query(..., adjust)` 本地计算复权价（口径自控），消费方显式 QFQ（评分/回测/诊断/图表）；`corporate_events` 开放事件表支持任意事件源（hithink/手动 POST `/api/data/factors/{code}`）经事件法生成因子；存量 QFQ 双轨直读过渡。腾讯封禁时对无基准代码回退 Baidu（前复权标 QFQ）；周/月线 100% 由日线派生。全部源限流：腾讯 500ms+熔断、Baidu 500ms、东财 1s、hithink 2s，`ratelimit.*` 可配置。`TradingCalendar` 启动时经 `HiThinkCalendarSync` 用官方交易日历同步 CN 休市覆盖层（含周末补班，静态表 2022-2027 兜底）。

**Diagnosis:** DAG from `stock-diagnosis.json` (35 graph nodes; executed: light 23, full 26 at default debate rounds 0 / 31 at 2). 2 modes: light (23 nodes — collect → 7 analysts (low-weight roles pruned per style) → quality_gate → manager → assumptions → observer → plan → trader → completeness → pm) and full (26 nodes at default: adds catalyst + 2 risk rounds; debate rounds 1-4 add bull/bear pairs + the neutral referee). Observer runs in BOTH modes (too valuable to drop in light). Each risk round is ONE call producing all three stances (aggressive/conservative/neutral), not three calls. Mode is `light` or `full`; any other value runs full. 7 role analysts (`AnalystRegistry`) + `DebateBullBear` + `DebateNeutral` + `DebateRisk` + `CatalystHunter` + `Observer`. The per-node key contract lives in `dag/PipelineContract` — mode-aware and the single source of truth for what each node writes; `CompletenessGate` measures a run against its own mode's expectations. Debate rounds are configurable (`DIAGNOSIS_DEBATE_ROUNDS`, 0–4, **default 0 = bull/bear debate and neutral referee skipped**; the graph defines 4 gated rounds, mode_gate_1 routes rounds=0 straight to the observer). Observer runs in every mode/round config; risk rounds are fixed at 2 (`PipelineContract.RISK_ROUNDS`).

**Config provider:** `AgentConfigLoader` → `ConfigBootstrap` cascade: sysprop → `FREEWAY_` sysprop → env → `FREEWAY_` env → `~/.free-harness/config.json`. All layers consume via `@Value`/injection.

## Conventions

- **Freeway IoC wiring:** `ModuleEx.bind(Binder)` — `b.bind(Iface.class).to(Impl.class)`, `b.contribute(Route.class).add(Route.get(...))`, `b.contribute(RuntimeHook.class).add(...)`. `@Inject` constructors, `.to(Xxx.class)` only (no lambdas).
- **Logging:** SLF4F → JUL (java.util.logging). Config file at `free-harness-app/src/main/resources/logging.properties`. Root INFO; `com.jujin.freeway`=WARNING; `com.jujin.harness`=INFO. DEBUG ↔ FINE.
- **Tests:** Real integration tests (live APIs, no mocks/stubs). Spread across modules: `free-harness-app` (`app/`, `profile/`), `free-harness-analyst`, `free-harness-backtest`, `free-harness-strategy`, `free-harness-data`.
- **Stock identity:** `StockIdentity(code, name, market)` → `StockInfo` (Exchange, Board, area, industry, conceptTags). `TickerNormalizer` canonizes CN/US/HK codes.
- **Investor profiles:** 4 profiles (momentum/value/garp/quant). `InvestStyleProfile` hard-caps max position.
- **LLM clients:** `FastLlmClient` (analysts + debate/risk + trader, default 16K output tokens), `DeepLlmClient` (plan/catalyst/observer/neutral, 16K), `ThinkingLlmClient` (PM final, 32K + reasoning). Shared process-wide concurrency gate + 429/5xx backoff via `LLM_MAX_CONCURRENCY` (default 4). Configurable via `LLM_API_KEY` (fallback `DEEPSEEK_API_KEY`), `LLM_BASE_URL`, `LLM_FAST_MODEL`, `LLM_DEEP_MODEL`. Unparseable/truncated LLM output fails loudly; collect/plan/trader/pm failure aborts the run (never persisted/cached).
- **No secrets in code.** All API keys and URLs via env vars or `~/.free-harness/config.json`.
- **Frontend:** Vue 3 Composable API + TypeScript. 4 Pinia stores (market, diagnosis, ui, notification). 6 routed views (Home/Chat/Backtest/Batch/Sector/Settings, lazy-loaded). 6 components. Dev server proxies `/api` → discovered backend port (`runtime/http.port`).

## Notes

<!-- Quick scratchpad — add ephemeral findings here without editing the rest. -->

- **审计修复驻留的运行时护栏**（2026-09）：LLM 全局闸门 `LLM_MAX_CONCURRENCY`(4)+429/5xx 退避、`DIAGNOSIS_TIMEOUT_MINUTES`(25) 整跑预算、SSE 断连→`ctx.stop()` 中止（`ClientGoneException`）；collect/plan/trader/pm 失败或 stop → run 抛错不落缓存；诊断入口 `DiagnosisInFlight` 同 (market,code,style,mode) 409；组合回测 `BacktestGuard` 进程级 single-flight + 引擎开跑 `resetRunCaches()`；CN 日线唯一写入方=DataCollector（DataService read-through 亦委托之），口径切换单事务（`KlineStore.transactional`）；周/月线仅由日线派生且派生窗口回补周一/月首+范围删旧自愈，存量修复走 `POST /api/data/periods/rebuild`；调度任务 per-task 互斥 + fixed-delay 每日墙钟重排；HFQ=raw×factor(t)/factor(t₀)；限流器冷却等待全部锁外。

- **Freeway 1.5.6-SNAPSHOT API 映射**（1.5.2 → 1.5.6）：`AppBuilder` 删除、`ModuleNode` 移入 `ioc.internal` —— `FreewayApp` 自身即 builder（`create(...).name(..).config(..).autoDiscovery(..).start()`，单次使用），`Freeway.create`/`Container.of` 只收模块列表。**ordering 引用改为严格校验**：boot 对 `RuntimeHook` 调 `Extension.validateOrdering()`，`before/after` 指向未安装的 id 直接启动失败，跨层引用必须用 `beforeIfPresent/afterIfPresent`（本项目 `DataModule↔AppModule` 的 `app.events`/`data.warmup` 即是）。`DbConfigKeys`/`HttpConfigKeys` 收纳为 `DbModule.ConfigKeys`/`HttpModule.ConfigKeys`，新增 `SchemaMode`（`freeway.db.schema.mode`=auto|validate|off，默认 auto，等价旧 `schema.auto=true`）。`AppConfig` 新增 `keys()`（boot 的 `UnknownKeysHook` 据此对无人读取的 `freeway.*` 键告警，模块经 `KnownKeys` 申报词表）；`Contribution.add(Class)` 现在会触发 `@PostConstruct`（本项目无 `@PostConstruct`，无影响）。其余为内部重构：`HttpUtils`→`HttpHeaders`、`BinUtils`→`Bytes`、`MethodHandleUtils`→`ReflectiveHandles`、`LazyHandler/LazyEndpoint`→`Resolvable*`、`Sql` 支持标量子查询、`RequestBody` 限额构造化。消费侧无编译断点。

- **Freeway 1.5.2-SNAPSHOT API 映射**（相对 1.5.1）：`ConfigLoader` 接口与 `AppConfig.snapshot()` 已删——自定义配置源实现 `AppConfig`（`profiles()`/`providers()`/`close()`），读值统一走 `SymbolSource.resolve`；自定义层挂 `SymbolProvider` 并申报 `order()`（框架层 CLI=0 / sysprops=5 / env=10 / files=20，app 补全层 15、config.json 层 30）。`FreewayApp.of` → `create`；`Binder.install` 删，子模块用 `@SubModule` 注解；`ErrorHandlers.defaultHandler()` → `ErrorHandler.defaults()`；flow `Graph/Node` 访问器去 get 前缀（`nodes()/task()/id()/type()/title()/metaAsString()`）；`JsonObject.getObject` 对"存在但非对象"抛异常（先 `get()` 再 `instanceof` 判断）。env 层只映射 `FREEWAY_` 前缀进 `freeway.*` 命名空间，应用 UPPER_SNAKE 键的裸 env 仅 API key 补全类（经 `ConfigBootstrap`）可达。
