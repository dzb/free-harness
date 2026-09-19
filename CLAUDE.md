# CLAUDE.md

Guidance for working with this repo.

## Build & Run

```bash
mvn -pl free-harness-app exec:java -Dexec.mainClass=com.jujin.harness.app.AgentApp  # start backend
mvn -pl free-harness-app package -DskipTests && java -jar target/free-harness.jar  # uber-jar
mvn -pl free-harness-cli package -DskipTests
java -jar free-harness-cli/target/free-harness-cli-*.jar diagnose 600519  # CLI
cd free-harness-frontend && npm install && npm run dev  # frontend :3000, proxies /api → discovered backend port
./scripts/build-frontend.sh                # 一键构建前后端一体 free-harness.jar（build+拷贝+打包）
mvn test                                           # all tests
mvn -pl free-harness-app test -Dtest=XxxTest  # single test
```

**Tests:** Real integration tests (live APIs, no mocks/stubs). Located in `src/test/java/com/jujin/harness/{data,app,profile}/`.

**Logging:** SLF4J → JUL (java.util.logging), configured by `free-harness-app/src/main/resources/logging.properties` (root INFO; `com.jujin.freeway`=WARNING; `com.jujin.harness`=INFO). Levels come from that file (or a custom one via `-Djava.util.logging.config.file`), using JUL names — DEBUG=FINE. Enable file logging (with rotation) via `-Dfreeway.log.file=...`. See `docs/configuration.md` for the full logging surface.

## Required Config

```bash
# LLM (optional, set any of these)
LLM_API_KEY | DEEPSEEK_API_KEY  # required for diagnosis
LLM_BASE_URL                     # default https://api.deepseek.com/v1
LLM_FAST_MODEL | LLM_DEEP_MODEL  # default deepseek-v4-flash / deepseek-v4-pro
LLM_FAST_TEMPERATURE             # analyst/debate sampling temperature (default 0.4)
LLM_FAST_MAX_TOKENS              # fast-model output cap incl. reasoning (16384)
LLM_THINKING_MAX_TOKENS          # PM decision output cap (32768)
DIAGNOSIS_DEBATE_ROUNDS          # bull/bear debate rounds, 1-4 (default 2)
NOTIFY_WEBHOOK_URL               # 企业微信通知
```

**Config provider = app entry point.** `AgentConfigLoader` (`app/AgentConfigLoader.java`, wired at `AgentApp.main` via `.config(...)`) is the sole provider: it produces a complete `AppConfig` — merging `~/.free-harness/config.json` (nested keys flattened + UPPER_SNAKE aliased), the framework cascade (application.* → profiles → `FREEWAY_*` env → CLI), and api-key completion (`FREEWAY_` prefix + `DEEPSEEK→LLM` fallback). Every layer then **consumes config via `@Value`/injection** from the container — no layer imports a config class. Resolution cascade lives in `app/ConfigBootstrap.java` (`sysprop → FREEWAY_sysprop → env → FREEWAY_env → config.json`), used by `AgentConfigLoader` and by pre-container bind-time gates (`AppModule`/`AnalysisModule`/`AgentApp`). The old `ConfigStore` and `Config` (app) have been removed.

**JDK 25+**

## Architecture Overview

Maven modules under `com.jujin.harness.*` (parent: `com.jujin8.freeway:freeway-parent:1.5.1`), data layer is a single unified module:

| Module | Java LOC | Role |
|---|---|---|
| `free-harness-data` | 5,385 | Unified data layer (四合一: POJO/SPI + HTTP clients + storage + adapters + orchestration) |
| `free-harness-strategy` | 2,875 | Quantitative scoring: BatchScoreEngine, FactorEngine, StrategyDef, recommendations |
| `free-harness-analyst` | 7,486 | LLM diagnosis engine: AnalyseGraph, 8 analysts, debates, memory |
| `free-harness-backtest` | 2,597 | Portfolio backtesting: engine, trading strategies, weight calibration |
| `free-harness-app` (umbrella) | 6,535 | HTTP handlers, chat, profile, AnalysisModule, AgentApp.main() |
| `free-harness-cli` | 1,431 | Standalone picocli CLI — talks to backend via HTTP (pure JDK HttpClient) |

**Dependency chain:** `data ← strategy` · `data ← analyst` (量价工具在 `data.indicator`，analyst 不依赖 strategy) · `data+strategy ← backtest` · `all ← app(umbrella)`

**Module wiring** (`AgentApp.main()`): `AppModule` + `DataModule` + `AnalysisModule` + `FlowModule` + `HttpModule`.

### Working in a sub-module

```bash
mvn -pl free-harness-data compile           # data module alone
mvn -pl free-harness-strategy test          # scoring tests only
mvn -pl free-harness-app test               # full integration tests
mvn install -DskipTests                      # build everything
```

### Freeway IoC Patterns

`ModuleEx.bind(Binder)` — three operations:
- `b.bind(Iface.class).to(Impl.class)` — service binding
- `b.contribute(Route.class).add(Route.get("/path", handler))` — HTTP routes
- `b.contribute(RuntimeHook.class).add(...)` — startup/shutdown hooks

**Conventions:** `@Inject` constructors, `.to(Xxx.class)` only (no lambdas), `@Inject("name")` for qualified bindings. `List<T>` and `Map<String, T>` are injectable (`Extension<T>` is framework-internal, not injectable). FlowDriver uses virtual threads for DAG parallelism.

### Package Map

```text
free-harness-data/src/main/java/com/jujin/harness/data/
├── *.java        POJO/值类型门面 (Market, StockIdentity, KLineBar, GlobalQuote, DataUtils…)
│                  + 编排 (DataModule, DataFeed, RateLimitApplier) + WebhookClient
├── model/        DataTopic/DataItem/DataCategory
├── spi/          SourceAdapter/DataSpec
├── client/       15 个数据源客户端 + 4 限流器 (Tencent/Sina/Baidu/EastMoney/TickFlow/HiThink…)
├── http/         统一 HTTP 门面 (AgentHttpClient + RequestOptions)
├── adapter/      20 个 SourceAdapter (fallback 优先级注册)
├── service/      业务服务 (DataService, StockInfoIndex, QuoteService, SectorRSService…)
├── db/           采集/回填/派生 (DataCollector, DataBackfillService, PeriodKlineDeriver) + KlineStore/JSONL 缓存
├── indicator/    技术指标工具 (TechnicalSummary, VolumeProfileEngine, CounterStrikeDetector…)
├── store/        LocalDataStore/DataSession
├── screener/     StockScreener 实现
├── handler/      DataHandlers (HTTP 路由)
└── bootstrap/    MarketDataBootstrapService

free-harness-analyst/src/main/java/com/jujin/harness/analyst/
├── *.java        引擎门面 (AnalyseGraph, DiagnosisResult, AnalystRegistry, LlmClient…)
├── dag/          DAG 内部 (DagNode, NodeOutput, KEY, PipelineContract, CompletenessGate, DiagnosisInterceptor)
├── store/        DiagnosisStoreV2
├── memory/       DiagnosisMemory, MemoryFileIO
├── prompt/       DiagnosisPrompts, ReportGenerator, MarketLabels, SearchRouter, TokenCounter
├── analyst/      8 分析师 + CatalystHunter/AssumptionExtractor/Tools
├── debate/       BullBearDebate, NeutralDebate, Observer, RiskDebate, DebateSummarizer
└── manager/      ResearchManager

free-harness-app/src/main/java/com/jujin/harness/
├── app/          AgentApp, AgentConfigLoader, ConfigBootstrap, ApiVersioning, MetricsCollector
├── analysis/     AnalysisModule + BatchDiagnosisService + PortfolioService + ~14 handler 组
├── chat/         ChatAgent, IntentClassifier, ChatMemory, ChatHandlers
├── profile/      ProfileGuidanceAgent, StyleMatcher, StyleBasedStockPicker, UserProfileStore
├── scheduler/    SchedulerModule (6 cron-like 任务)
└── tools/        ReindexQfqRunner (运维工具)
```

### Data Layer

**Unified HTTP facade:** all clients go through the concrete `com.jujin.harness.data.http.AgentHttpClient` (single shared `HttpClient`, retry only on IOException, charset per-request via `RequestOptions`, read-timeout on `HttpRequest`, rate-limiters invoked by clients). `WebhookClient` (POST notify) is the only non-facade transport.

**Two fetch patterns:** (a) direct clients; (b) `SourceAdapter` SPI → `DataFeed` → `TopicNormalizer` dedup by credibility.

DataFeed features:
- **Parallel collect**: runs ALL matching adapters concurrently, merges by credibility
- **Failover chain**: `fetch()` tries adapters in priority order, returns first hit
- **Health-aware routing**: adapters disabled after 3 consecutive failures, auto-recovered every 5 minutes
- See `dataFeed.adapterHealth()` via `/api/datafeed?detail=adapters`

Key types: `DataCategory` (7), `DataTopic` (11), `DataItem` (credibility 1-10).

**20 adapters** (fallback priority, registered in `DataModule`):
`TencentQuoteAdapter` → `SinaQuoteAdapter` → `DbKLineAdapter` → (`TickFlowKLineAdapter` commented out — needs API key) → `SinaKLineAdapter` → `YahooKLineAdapter` → `BaiduKLineAdapter` → `CailianPressNewsAdapter` → `NewsCacheAdapter` → `FundamentalsCacheAdapter` → `EastMoneyNewsAdapter` → `GubaSentimentAdapter` → `EastMoneyFundamentalsAdapter` → `FundFlowAdapter` → `VolumePriceFundFlowAdapter` → `ConceptBlocksAdapter` (东财概念板块, 替代已废 Fuyao) → `SignalDataAdapter` → `HiThinkSignalAdapter` (同花顺官方龙虎榜+异动, cred 8) → `HiThinkQuoteAdapter` (CN 行情替补) → `HiThinkKLineAdapter` (CN 日线读取替补) → `CninfoAnnouncementAdapter`

Removed: `XueqiuSentimentAdapter` (API permanently closed), `FuyaoDataAdapter`/`FuyaoClient` (source 403/404), `Infoway*` (replaced by EastMoney), `SinaFinancialClient`/`fin.SinaFundamentalsAdapter` (未接线死代码), `MootdxClient`/`MootdxKLineAdapter` (TDX public servers 半废空返回).

**Direct clients:** `TencentQuoteClient`, `TencentKLineClient`, `BaiduKLineClient`, `UsQuoteClient`, `UsKLineClient`, `HkQuoteClient`, `HkKLineClient`, `NewsClient`, `FundFlowClient`, `FundamentalsClient`, `CailianPressClient`, `SignalDataClient`, `HiThinkClient` (同花顺官方, 需 `HITHINK_FINANCE_API_KEY`/`hithink.apiKey`), `CninfoClient`, `TickFlowClient`.

**Rate limiting (per-source, `ratelimit.*` configurable):** Tencent 500ms + jitter + circuit breaker (302/501 → 30s/120s/600s staged cooldown, `isBlocked()` lets callers skip), Baidu 500ms, EastMoney 1s, HiThink 2s (官方配额对突发敏感). TencentQuoteClient also honors the Tencent breaker. `HiThinkCalendarSync` 启动时同步官方交易日历到 `TradingCalendar` CN 覆盖层。

**Persistence:**
- **KLineStore**: H2 database (`~/.free-harness/store/h2/fundamentals.mv.db`), tables `kline_daily/weekly/monthly`, PK `(market, code, trade_date)`, `adjust` column (NONE/QFQ). **V2: CN 日线 = raw 原始价 + 复权因子表**（`adjustment_factors` 每日因子 `factor=qfq/raw`，与腾讯/同花顺官方 forward 实测 100% 一致；`corporate_events` 开放事件表 + `/api/data/factors/{code}` 手动触发事件法生成因子）。`DataCollector`/`DataBackfillService` 用腾讯 day(raw) 写 NONE，切换时存量 qfq 比值生成因子；`KlineStore.query(..., adjust)` 本地计算复权价（双轨：存量 QFQ 直读）；消费方显式 QFQ。腾讯熔断回退 Baidu（前复权标 QFQ）；周/月线 100% 由日线派生（含 US/HK）。**混口径会告警**；MERGE 幂等；`(market, trade_date)` 复合索引。
- **Diagnosis history**: `diagnosis/history/{market}_{code}.jsonl` (per-stock, append-only)
- **Diagnosis index**: `diagnosis/index/{market}_{style}.jsonl` (per-style, cross-stock queries)
- **Memory/Reflection**: `diagnosis/memory/{code}_{style}.json`
- **Checkpoint**: `diagnosis/checkpoint/{code}_{market}.json` (24h TTL auto-cleanup)
- **JSONL caches**: `market/{news,fundflow,consensus,announcements}/{code}.jsonl` (serialized writes, atomic rewrite via tmp+rename, dedup append)
- **Sector snapshots**: `market/sectors/{source}_{type}.jsonl` (date-keyed upsert, one line per date)
- **Watchlist**: `store/watchlist/{market}.json` (atomic write)
- All caches filterable by `asOfDate`. See `STORAGE.md`.

**HTTP client note:** East Money `push2.*` subdomain is intermittently blocked by CDN — all EastMoney clients (FundFlowClient, FundamentalsClient, NewsClient, SignalDataClient) go through `EmRateLimiter` (1s). For sector collection, `SectorDerivedService` uses the reliable Tencent quote API (`qt.gtimg.cn`) as a fallback to derive sector performance from component stock prices.

### Stock Identity Model

`StockIdentity(code, name, market)` → canonical pointer. `StockInfo` adds `Exchange`, `Board`, `area`, `industry`, `conceptTags`. `StockInfoIndex` (~6000 CN stocks, 5-phase search). `StockInfoEnricher` (cache/persist layer; online source 已废, concepts 由东财 `ConceptBlocksAdapter` 提供). `DataService` assembly point. `TickerNormalizer` canonizes codes across CN/US/HK. `GlobalQuote` (builder).

### Diagnosis Engine

DAG defined in `graphs/stock-diagnosis.json` (35 graph nodes; executed: light 23, full 26 at default debate rounds 0 / 31 at 2), loaded via `GraphSpec.fromText()`. Two modes (`mode` is `light` or `full`; anything else runs full):
- **light** (23 nodes): collect → 7 analysts (low-weight roles pruned per style) → qualityGate → manager → assumptions → observer → plan → trader → completenessGate → PM
- **full** (26 nodes at default): adds catalyst + 2 risk-debate rounds (one call per round, all three stances). Bull/bear debate rounds are configurable (`DIAGNOSIS_DEBATE_ROUNDS`, 0-4, **default 0 = debate and neutral referee fully skipped** — no debate, nothing to referee); each round is gated on `debate_rounds` in the graph, rounds>=1 route through the referee
- **observer** runs in EVERY mode/round config (after neutralDebate when debate on, after assumptions in light / debate-off full)

**7 analysts:** Market(技术), Fundamentals(基本面), Sentiment(情绪), News(新闻), Policy(政策, CN), Lockup(解禁, CN), HotMoney(游资, CN), plus CatalystHunter/AssumptionExtractor helpers.

LLM retries/backoff are centralized in `LlmClientDefault` (429/408/5xx exponential +
Retry-After + empty/parse retry; max 3 sends per call). Analyst nodes no longer retry
per-role (audit 2.3: stacked retries multiplied worst-case cost).
- Fail message uses "暂不可用" (not "重试后仍失败" — retry is now real)

**Debate:** BullBearDebate (3 rounds, fixed by the graph), NeutralDebate (referee), Observer (meta-review), RiskDebate (3-way, 2 rounds).

**PM** receives everything → BUY/HOLD/SELL + position% + confidence%. Position hard-capped at `investStyle.maxPositionPct()`.

**3 LlmClient** impls (all in one file): `FastLlmClient` (analysts + debate/risk + trader, default 16K tokens), `DeepLlmClient` (plan/catalyst/observer/neutral, 16K), `ThinkingLlmClient` (PM final, 32K + reasoning). Shared gate `LLM_MAX_CONCURRENCY` (default 4) + 429/5xx backoff; unparseable/truncated output fails loudly (collect/plan/trader/pm failure aborts run, never cached).

**InvestStyleProfile** — 4 profiles (momentum/value/garp/quant).

**Memory/Reflection:** Phase A store → Phase B resolve. Auto-reflect 06:00 daily. `lastReflections` persisted to disk for restart-surviving continuity.

### Chat Agent & Profile System

- **Chat** (`chat/`): `ChatAgent`, `IntentClassifier`, `ChatMemory`, `ChatHandlers`
- **Profile** (`profile/`): `ProfileGuidanceAgent`, `ProfileStore`, `StyleMatcher`, `StockPicker`

### CLI

picocli CLI (`Fa.java`) — 30+ subcommands: `diagnose|d|diag`, `quote|q`, `kline|k`, `indicator|i`, `search|s`, `watchlist|w`, `portfolio|pf`, `overview`, `screen`, `backtest|b`, `compare`, `sentiment`, `alerts`, `collect`, `pulse`, `dag`, `datafeed|df`, `status`, `metrics`, `memory|mem`, `history|hist`, `rerun`, `sector`, `trend`, `report`, `batch`, `latest`, `health-all`, `stats`, `recent`, `profile`, `data`, **`calibrate|cal`**, **`weights`**.

Key new commands:
- `fa b --strategy momentum --from 2025-10 --to 2026-07 --topN 5` — strategy backtest
- `fa cal --strategy value --steps 2` — weight calibration (grid search + auto-save)
- `fa weights` — show current effective weights
- `fa weights --reset momentum` — reset to built-in defaults

### Frontend

Vue 3 + TS + Vite 8. Dependencies: naive-ui ^2.44, lightweight-charts ^5.2, pinia ^3.0, vue-router ^4.6, vue-tsc ^3.3.

**Vue Router** (lazy-loaded views) — `router/index.ts` with 7 routes: Home, Diagnosis, Chat, Backtest, Batch, Sector, Settings.

**Pinia stores** split into 4 files:
- `stores/market.ts` — quote snapshots, kline data, watchlist
- `stores/diagnosis.ts` — diagnosis state, event stream, history
- `stores/ui.ts` — theme (light/dark), layout state
- `stores/notification.ts` — toast/notification stack (`connectEvents()` via SSE)

**Views** (`views/`): `HomeView.vue`, `ChatView.vue`, `BacktestView.vue`, `BatchView.vue`, `SectorView.vue`, `SettingsView.vue` (independent Naive UI config panel + localStorage). 个股诊断不是独立路由 — 由 HomeView 内嵌 `DiagnosisPanel.vue` 呈现。

**Components** (`components/`): `layout/AppHeader.vue`, `KLineChart.vue`, `DiagnosisPanel.vue`, `ChatView.vue`, `SectorPanel.vue`.

**App.vue** — lightweight shell: `NConfigProvider` wrapping `AppHeader` + `<router-view>` with `keep-alive` support.

Dev server (`vite.config.ts`) proxies `/api` → discovered backend port (`runtime/http.port`).

## API Endpoints Quick Reference

Routes in 3 modules — grep `Route.get/post/delete` for exact params:

**DataModule** — market data, all markets:
- `GET /api/quote/{code}` — CN quote, `GET /api/quotes/batch` — CN batch
- `GET /api/quote/{code}/kline` — CN K-line
- `GET /api/cn/indicator/{code}/{name}` — CN technical indicator
- `GET /api/screen` — stock screener
- `POST /api/data/collect` — trigger data collection, `GET /api/data/stats` — stats, `GET /api/data/freshness` — freshness
- `GET /api/sectors/trend`, `GET /api/sectors/acceleration` — sector analysis
- `GET /api/alerts`, `POST /api/alerts`, `GET /api/alerts/remove` — alert CRUD
- `GET /api/watchlist/{market}`, `POST /api/watchlist/{market}` — watchlist
- `POST /api/data/backfill`, `GET /api/data/backfill/progress`, `DELETE /api/data/backfill` — backfill
- US: `/api/us/quote/{ticker}`, `/api/us/quotes/batch`, `/api/us/kline/{ticker}`, `/api/us/indicator/{ticker}/{name}`, `/api/us/watchlist`
- HK: `/api/hk/quote/{code}`, `/api/hk/quotes/batch`, `/api/hk/kline/{code}`, `/api/hk/indicator/{code}/{name}`, `/api/hk/watchlist`

**AnalysisModule** — diagnosis, strategy, backtest:
- Diagnosis: `GET /api/analysis/{code}`, `/api/analysis/{code}/stream`, `/api/analysis/{code}/latest`, `/api/analysis/{code}/history`, `/api/analysis/{code}/trend`, `/api/analysis/{code}/report`, `POST /api/analysis/{code}/rerun`
- US: `/api/us/analysis/{ticker}` (+ `/stream`)
- HK: `/api/hk/analysis/{code}` (+ `/stream`)
- Batch: `POST /api/batch/run`, `GET /api/batch/status`, `GET /api/batch/scores`, `GET /api/batch/recommendations`, `DELETE /api/batch`
- Batch diagnosis: `GET /api/analysis/batch/{market}`, `POST /api/analysis/batch/status`
- Compare: `GET /api/compare`
- Memory: `GET /api/memory`, `GET /api/memory/{code}`, `DELETE /api/memory/{code}`, `POST /api/memory/{code}/reflect`
- System: `GET /api/analysis/stats`, `/api/analysis/latest`, `/api/analysis/health`, `/api/health/all`, `/api/dag`, `/api/datafeed`, `/api/search`, `/api/sentiment/{market}`, `/api/pulse/{code}`, `/api/watchlist/overview/{market}`, `/api/portfolio`
- Backtest (single): `GET /api/backtest/{code}`, batch: `GET /api/backtest/batch/{market}`, `/api/backtest/batch/{market}/csv`
- **Strategy backtest & calibration (new in v0.0.11):**
  - `POST /api/backtest/run?strategy=momentum&topN=5&start=...&end=...&timing5=75&timing3=60&timing1=45`
  - `GET /api/backtest/latest` — latest backtest result
  - `POST /api/batch/calibrate?strategy=value&steps=2&trainStart=...&trainEnd=...&testStart=...&testEnd=...` — weight calibration
  - `GET /api/batch/weights` — current effective weights (builtin/calibrated/effective)
  - `POST /api/batch/weights/reset?strategy=momentum` — reset to defaults
- Portfolio: `POST /api/portfolio/execute`

**AppModule** — user & chat:
- `GET /api/profile`, `POST /api/profile/guidance/start`, `POST /api/profile/guidance/answer`, `POST /api/profile/guidance/confirm`
- `POST /api/chat`, `GET /api/chat/history`, `DELETE /api/chat/session`
- `GET /api/metrics`, `GET /api/events/stream` (SSE)

Infrastructure: `GET /healthz`.

## Supplemental Documentation

`STORAGE.md` — full data model: directory layout, SQLite kline schema, cache JSONL formats, file lifecycle.
`docs/strategy-design.md` — strategy & backtest architecture: three strategies, factor system, calibration flow.
`docs/configuration.md` — full config reference: every config key (LLM/diagnosis/HTTP/CLI), defaults, and how the app-as-provider resolution works.
