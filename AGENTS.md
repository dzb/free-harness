# Freeway Harness

**AI-powered A-share stock analysis platform with LLM diagnosis, quantitative strategies, and portfolio backtesting.** Stack: Java 25+ (Freeway IoC), Vue 3 + Vite 8 + TS frontend.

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
- **Stock identity:** `StockIdentity(code, name, market)` → `StockInfo` (Exchange, Board, area, industry, conceptTags). `TickerNormalizer` canonizes A-share (6-digit) codes; 港股/美股已移除。
- **Investor profiles:** 4 profiles (momentum/value/garp/quant). `InvestStyleProfile` hard-caps max position.
- **LLM clients:** `FastLlmClient` (analysts + debate/risk + trader, default 16K output tokens), `DeepLlmClient` (plan/catalyst/observer/neutral, 16K), `ThinkingLlmClient` (PM final, 32K + reasoning). Shared process-wide concurrency gate + 429/5xx backoff via `LLM_MAX_CONCURRENCY` (default 4). Configurable via `LLM_API_KEY` (fallback `DEEPSEEK_API_KEY`), `LLM_BASE_URL`, `LLM_FAST_MODEL`, `LLM_DEEP_MODEL`. Unparseable/truncated LLM output fails loudly; collect/plan/trader/pm failure aborts the run (never persisted/cached).
- **No secrets in code.** All API keys and URLs via env vars or `~/.free-harness/config.json`.
- **Frontend:** Vue 3 Composable API + TypeScript. 4 Pinia stores (market, diagnosis, ui, notification). 6 routed views (Home/Chat/Backtest/Batch/Sector/Settings, lazy-loaded). 6 components. Dev server proxies `/api` → discovered backend port (`runtime/http.port`).

## Notes

<!-- Quick scratchpad — add ephemeral findings here without editing the rest. -->

- **只保留 A 股（2026-10-31 多市场移除）**：`Market` 枚举只剩 `CN`（`detect` 恒 CN，新增 `Market.parse` 对旧数据 "US"/"HK" 降级 CN 而不抛）；`TickerNormalizer` 只做 6 位 A 股归一（非 6 位一律空串＝无效代码），`Exchange`/`Board` 删 `NYSE/NASDAQ/HKEX`、`HK_MAIN/US_MAIN` 且对非 A 股代码返回 `UNKNOWN`（不再猜交易所）。**删除的类型**：`HkQuoteClient`/`HkKLineClient`/`UsQuoteClient`/`UsKLineClient`、`YahooKLineAdapter`、`SinaQuoteAdapter`(US)、`SinaKLineAdapter`(US)、`AnalysisMarketHandlers`（美股/港股诊断路由），`TickerNormalizer.toSourceUs/toYahoo` 与 `TencentQuoteClient.parseGlobal`、`NewsClient` 的 Yahoo RSS 通道一并删除；**下架的接口**：全部 `/api/us/*`、`/api/hk/*`（行情/批量/K线/指标/自选/诊断 SSE）。`DataCollector.collectAllMarkets{,Force}` 只剩 CN 全量；前端去掉市场切换与美股/港股列、`Market` 类型收成 `'CN'`（localStorage 里的旧 `US/HK` 回落 CN）。**迁移要点**：持久化里残留的 `market:"US"/"HK"`（诊断/记忆/自选）由 `Market.parse` 兜底读成 CN，`data_coverage`/`kline_*` 的 US/HK 行已删（`kline_daily` 50,581 行、10 只自选，删前备份 `store/sqlite/freeway.db.bak-us-removal`）。

- **2026-10-30 补数（本周轮）**：源状态再次恶化且已实测确认 —— 腾讯 fqkline 返回 501 WAF 页（curl 直连）、百度 `hit risk` 403、东财 push2his 一开始通、按频率一封（4 连发即 `000`）；应用内 `DataCollector` 对已有 raw 基准的代码只等腾讯恢复（`fallbackToBaidu` 主动跳过），于是当日 `scope=all&force=1` 全市场 0 收。只有新浪 money 存活，两个新脚本直写库：`scripts/backfill_cn_kline_sina_week.py [TARGET] [PACING] [LIMIT]`（全市场逐股 1.2s；重叠区价格 0.1% 零容忍 + **逐股量纲**手/股探测；只补 `db_max` 之后；写完刷新 `data_coverage` 的 DAILY 行，应用据此判定落后，不写则 `/api/data/*` 与启动补采全瞎）与 `scripts/backfill_cn_index_sina.py`（`kline_index` 5 个基准指数，量纲 /100：新浪给股、库内是手；`IndexKLineCollector` 只走腾讯，源挂时同样补不动）。补完必须 `POST /api/data/periods/rebuild?market=CN`（5533 码约 4.5 分钟），否则周/月线停在旧日期；本次结果 5523/5533 码到 2026-10-30，剩余 10 只是停牌/退市（新浪最新 == 库内最新，非失败）。**两个已知缺口**：① 920xxx（北交所）331 只里只有 3 只有周/月线 —— `PeriodsRebuildService`+`PeriodKlineDeriver` 对 92 前缀无效，属既有缺口；② 新日期无 `factor_daily` 行，QFQ 读取按原样降级（factor=1），窗口内除权的股票会有 1-2% 偏差，等腾讯/事件同步恢复后由 `forceSyncFromRatio`/`syncFromEvents` 自愈。**运维坑**：长任务必须 `setsid` 并写 `~/.free-harness/logs/`——app 进程退出会带走同组子进程，`/tmp` 也可能被系统重启清空（本次 23:28 机器重启过一次）。

- **CN日线源故障与直补脚本**（2026-10-14/15）：腾讯/百度/东财历史K线（push2his）相继不可用（腾讯501、百度403风控、东财时通时堵），仅**新浪 money.finance.sina.com.cn** 存活。应用内三条补数路径全堵：collect 链（腾讯+百度）双死；backfill 新鲜度路径被 `hasQfqBasis` 守卫挡住（Sina 只补无 QFQ 基准的码）；backfill 深源路径仅 `needsDeepen` 走同花顺。直补脚本驻留 `scripts/backfill_cn_kline_sina{,_pass2,_pass5}.py`（新浪→sqlite NONE 口径，只补 `trade_date > db_max` 的缺失日期）。**三个坑**：① 库内 volume 是**混合单位**（部分股票按股、部分按手，如 600519 按手 vs 001201 按股）——必须逐股重叠区探测量纲，固定 /100 假设会误杀 1104 只价格完全正确的股票；② 新浪 money 接口有**惩罚窗口**——burst 并发（≥3 worker 或 ~3req/s 持续）后约 10 分钟内对所有请求返回空 json，慢速（1req/2s）即可绕过，勿重试硬闯；③ 尾部的 `empty` 大半是**停牌/退市股**（新浪本身无新数据），需 `sina最新<=db_max` 甄别而非当真失败。补完日线后必须 `POST /api/data/periods/rebuild` 重建周/月线（异步，GET 同一路径轮询 `{"running":...}`）。

- **审计修复驻留的运行时护栏**（2026-09）：LLM 全局闸门 `LLM_MAX_CONCURRENCY`(4)+429/5xx 退避、`DIAGNOSIS_TIMEOUT_MINUTES`(25) 整跑预算、SSE 断连→`ctx.stop()` 中止（`ClientGoneException`）；collect/plan/trader/pm 失败或 stop → run 抛错不落缓存；诊断入口 `DiagnosisInFlight` 同 (market,code,style,mode) 409；组合回测 `BacktestGuard` 进程级 single-flight + 引擎开跑 `resetRunCaches()`；CN 日线唯一写入方=DataCollector（DataService read-through 亦委托之），口径切换单事务（`KlineStore.transactional`）；周/月线仅由日线派生且派生窗口回补周一/月首+范围删旧自愈，存量修复走 `POST /api/data/periods/rebuild`；调度任务 per-task 互斥 + fixed-delay 每日墙钟重排；HFQ=raw×factor(t)/factor(t₀)；限流器冷却等待全部锁外。

- **Freeway 1.5.7-SNAPSHOT API 映射**（1.5.6 → 1.5.7，2026-10-30）：**唯一编译断点**是 `boot.internal.ConfigLoaderImpl` 改名 `ConfigCascade`（包内纯静态工具，`ConfigCascade.load(loader, args)`）——本项目只此一处，改完即绿。其余破坏面本项目均未触及，逐一核过：`EventBus` 构造改收能力（装配点用 `EventBus.create(container)`）——本项目只 `@Inject EventBus` 并按类型订阅 `MetricEvent`；`AppStartedEvent`/`AppStoppingEvent` 合并为 `AppLifecycleEvent(Container, AppState)`——本项目不订阅生命周期事件（只用 `RuntimeHook`）；`AccessLogFilter` 删除、改由 `freeway.http.access-log.enabled` 让 `HttpModule` 在 `HttpExchangeEvent` 出口写行——本项目不开访问日志；`Scopes`/`DeferScope`/`ScopedCache.Session` 收敛为 `ScopeSession`、`Defer.within` 收成 `Runnable`/`Supplier` 两载、`PathJoiner` 删除（并入 `PathPattern.join`）、`PathPattern.normalizePath`→`normalize`、`ExchangeMetaDefault`→`ExchangeMetaImpl`、`Node.hasMeta/metaAsBool/metaAsNumber/prevNodes` 与 `NamedTaskHandler` 删除、PlantUML 回调改 `PlantUmlSubject`、`CloudEventStats.framesSent`→`framesQueued`——本项目零引用。**语义变更需知晓**：① 入站请求头名统一小写（`Headers.copyOf` 在 context 边界归一，h2 不再保留 `Traceparent` 式大写）——本项目从不在入站侧按名取头，只有出站 `HttpRequest.Builder.header(...)`，无影响；② 404/405/500 错误体统一 JSON（`{"error": …}`，405 仍带 `Allow`）——CLI `CliSupport.get` 与前端 `ChatView` 都按不透明文本回显，实测 `GET /nonexistent` 得 `{"error":"Not Found"}`，无需改；③ `Sql` 子句改字段化渲染（`limit(5).orderBy("id")` 合法、重复子句构造期拒绝、`ON CONFLICT` 的目标必须先于动作、`doUpdateSet` 只收列名）——本项目全裸 SQL（`db.query/execute`），不用 builder；④ flow 的 join 域校验从 `load()` 移入 `Graph` 构造（不可计数的图建不出来）、`GraphSpec.normalize()` 缓存变真、`beginBranch()` 返回可 `commit()` 的 `Branch`——DAG 走 JSON 图 + `PipelineContract`，图仍正常构建（`DiagnosisGraphWiringTest` 绿）；⑤ **flow 新增事件出口**：`FlowModule` 把 `context.eventBus().publish(topic, payload)` 转发为应用 `EventBus` 的 `flow.<topic>`——本项目节点不发 flow 事件（`eventBus()` 零调用），类型化订阅不受影响；⑥ `JsonObject` 标量 getter 现在委托内置 `Coercer`（`getInt("1.5")` 不再抛、`getBoolean` 认 `yes/on/1`）——语义放宽，第三方 JSON 解析处可能少抛错；⑦ `SymbolSource.resolve(SymbolSpec)` 不再是接口默认方法、`SymbolProvider.TIER_*` 数值未变（CLI=0/sysprops=5/env=10/files=20）——`AgentConfigLoader` 的 15/30 自定义层与 `SymbolSource.of(CoercerDefault, providers…)` 写法照旧。验证：`mvn -o clean install -DskipTests` 六模块全绿；离线测试 202 项全绿（data 66 / backtest 8 / strategy 30 / analyst 31 / app 67）；`java -jar free-harness-app/target/free-harness.jar` 以隔离 `-Duser.home` 启动成功（端口落盘、`/healthz`→`{"status":"ok"}`、`/api/health/all` 与 `/api/metrics` 200、静态 `/` 200、`POST /api/data/factors/600519` 事件数组写入并生成 1675 条因子），启动日志无 `UnknownKeysHook` 的未读 `freeway.*` 键告警。

- **Freeway 1.5.6-SNAPSHOT API 映射**（1.5.2 → 1.5.6）：`AppBuilder` 删除、`ModuleNode` 移入 `ioc.internal` —— `FreewayApp` 自身即 builder（`create(...).name(..).config(..).autoDiscovery(..).start()`，单次使用），`Freeway.create`/`Container.of` 只收模块列表。**ordering 引用改为严格校验**：boot 对 `RuntimeHook` 调 `Extension.validateOrdering()`，`before/after` 指向未安装的 id 直接启动失败，跨层引用必须用 `beforeIfPresent/afterIfPresent`（本项目 `DataModule↔AppModule` 的 `app.events`/`data.warmup` 即是）。`DbConfigKeys`/`HttpConfigKeys` 收纳为 `DbModule.ConfigKeys`/`HttpModule.ConfigKeys`，新增 `SchemaMode`（`freeway.db.schema.mode`=auto|validate|off，默认 auto，等价旧 `schema.auto=true`）。`AppConfig` 新增 `keys()`（boot 的 `UnknownKeysHook` 据此对无人读取的 `freeway.*` 键告警，模块经 `KnownKeys` 申报词表）；`Contribution.add(Class)` 现在会触发 `@PostConstruct`（本项目无 `@PostConstruct`，无影响）。其余为内部重构：`HttpUtils`→`HttpHeaders`、`BinUtils`→`Bytes`、`MethodHandleUtils`→`ReflectiveHandles`、`LazyHandler/LazyEndpoint`→`Resolvable*`、`Sql` 支持标量子查询、`RequestBody` 限额构造化。消费侧无编译断点。

- **Freeway 1.5.2-SNAPSHOT API 映射**（相对 1.5.1）：`ConfigLoader` 接口与 `AppConfig.snapshot()` 已删——自定义配置源实现 `AppConfig`（`profiles()`/`providers()`/`close()`），读值统一走 `SymbolSource.resolve`；自定义层挂 `SymbolProvider` 并申报 `order()`（框架层 CLI=0 / sysprops=5 / env=10 / files=20，app 补全层 15、config.json 层 30）。`FreewayApp.of` → `create`；`Binder.install` 删，子模块用 `@SubModule` 注解；`ErrorHandlers.defaultHandler()` → `ErrorHandler.defaults()`；flow `Graph/Node` 访问器去 get 前缀（`nodes()/task()/id()/type()/title()/metaAsString()`）；`JsonObject.getObject` 对"存在但非对象"抛异常（先 `get()` 再 `instanceof` 判断）。env 层只映射 `FREEWAY_` 前缀进 `freeway.*` 命名空间，应用 UPPER_SNAKE 键的裸 env 仅 API key 补全类（经 `ConfigBootstrap`）可达。
