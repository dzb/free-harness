# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

### Build & Run

```bash
# Java backend (Maven multi-module) — compile in dependency order: data → analysis → app
mvn -pl freeway-agent-app exec:java -Dexec.mainClass=com.jujin.agent.app.AgentApp

# Or package and run (uber-jar via maven-shade-plugin → freeway-agent.jar)
mvn -pl freeway-agent-app package -DskipTests
java -jar freeway-agent-app/target/freeway-agent.jar

# CLI module (standalone, no Freeway deps — talks to running server via HTTP)
mvn -pl freeway-agent-cli package -DskipTests
java -jar freeway-agent-cli/target/freeway-agent-cli-*.jar diagnose 600519

# Frontend — install, dev, build
cd freeway-agent-web && npm install
cd freeway-agent-web && npm run dev          # Vite dev server on :3000
cd freeway-agent-web && npm run build        # vue-tsc type-check + Vite build
cd freeway-agent-web && npm run preview      # Preview production build

# Run all tests
mvn test

# Run a single test class
mvn -pl freeway-agent-backend test -Dtest=TencentQuoteClientTest
mvn -pl freeway-agent-backend test -Dtest=MetricsCollectorTest
```

The backend starts on `http://localhost:8080`. The frontend dev server runs on `http://localhost:3000` and proxies `/api` to the backend.

**Test conventions:** Tests are real integration tests that hit live third-party APIs — no Mockito, no stubs. Tests instantiate concrete classes directly (no DI container, except for IoC-dependent tests like MetricsCollectorTest). Tests are primarily in `freeway-agent-backend/src/test/java/com/jujin/agent/data/` for data layer tests, and `freeway-agent-backend/src/test/java/com/jujin/agent/app/` for app-level tests.

**Logging:** SLF4J over Logback (via Freeway's `freeway-boot` dependency). Logback is configured via `logback.xml` on the classpath. Default level is INFO; set `-Dlog.level=DEBUG` for debug logging.

## Required Config

LLM diagnosis is optional. Set these env vars (or `-D` flags) to enable it:
- `LLM_API_KEY` (required)
- `LLM_BASE_URL` (defaults to `https://api.deepseek.com/v1`)
- `LLM_FAST_MODEL` (defaults to `deepseek-v4-flash`)
- `LLM_DEEP_MODEL` (defaults to `deepseek-v4-pro`)

The API is OpenAI-compatible, so any provider with that interface works (OpenAI, DeepSeek, local LLM proxy, etc.).

API key resolution chain: `sysprop → env → ~/.freeway-agent/config.json`, with `DEEPSEEK_API_KEY` as a fallback env-var name at each level. See `ConfigStore`.

**JDK:** This project requires **JDK 25+** (set in the parent POM's `maven.compiler.source/target`).

## Architecture

This is an **AI-powered multi-market stock analysis agent** (A-share, US, HK) built on the [Freeway](https://github.com/dzb/freeway) framework — a custom Java IoC/HTTP framework.

### Maven Modules (dependency order — compile in this sequence)

| Module | Role | Depends on |
|---|---|---|
| `freeway-agent-data` | Market data layer: quote clients (CN/US/HK), K-line store, screeners, indicators, adapters | freeway-ioc, freeway-http, freeway-commons |
| `freeway-agent-analysis` | LLM-powered multi-step stock diagnosis pipeline, backtesting, portfolio | freeway-agent-data, freeway-flow |
| `freeway-agent-app` | Entry point; assembles modules, loads config, starts the Freeway HTTP server | freeway-agent-data, freeway-agent-analysis, freeway-boot |
| `freeway-agent-cli` | Standalone picocli CLI (20+ subcommands) — talks to a running server via HTTP | None (pure JDK `java.net.http`) |

All modules use the root package `com.jujin.agent.*`. The parent POM is `com.jujin8.freeway:freeway-parent:1.2.2-SNAPSHOT`.

### Freeway Framework Patterns

The project uses Freeway's **ModuleEx** pattern for IoC wiring. Each module implements `ModuleEx.bind(Binder)`:
- `b.bind(Iface.class).to(Impl.class)` — service binding
- `b.contribute(Route.class).add(Route.get("/path", handler))` — HTTP route registration
- `b.contribute(RuntimeHook.class).add(...)` — startup/shutdown hooks
- `b.contribute(SourceAdapter.class).add(...)` — data source adapter registration (see DataFeed)

`FreewayApp.run(args, modules)` bootstraps the IoC container with the given modules and starts the embedded HTTP server.

**IoC conventions:** Prefer `@Inject` on constructors with `.to(Xxx.class)` bindings. The container auto-resolves constructor parameters. Use qualified injection (`@Inject("appDir") Path`) for named bindings. The only remaining `c ->` lambdas are `LlmClient` (fast/deep) which need env-var resolution at construction time. `List<Foo>` and `Extension<Foo>` are injectable — prefer `List` when only iteration is needed (see `DataFeed`).

**Module wiring:** `AgentApp.main()` instantiates two modules — `DataModule` (all data routes + adapters + DB + alerts) and `AnalysisModule` (diagnosis + memory + backtest + portfolio routes). There is no `QuoteModule` or `GlobalQuoteModule`; these were consolidated.

### Observability & Metrics

**MetricsCollector** (`app.MetricsCollector`) — centralized metrics aggregation via EventBus. Subscribes to `MetricEvent` (sealed interface with 8 event types) and exposes aggregated statistics via `/api/metrics`.

**Event-driven metrics** — business logic publishes events, MetricsCollector subscribes:
- `MetricEvent.CacheHit/CacheMiss` — published by `LocalDataStore` on cache lookups
- `MetricEvent.AdapterLatency` — published by data adapters on fetch completion
- `MetricEvent.DiagnosisStarted/Success/Failure` — published by `AnalyseGraph` on diagnosis lifecycle
- `MetricEvent.DataCollectionComplete` — published by `DataCollector` on batch completion
- `MetricEvent.LlmTokenUsage` — (reserved for LLM client integration)

**Thread-safe aggregation**: Uses `ConcurrentHashMap`, `AtomicLong`, `LongAdder` for lock-free counters. `LatencyStats` inner class tracks min/max/avg per adapter.

**Metrics endpoint** (`GET /api/metrics`) returns JSON with:
- `uptime` / `startTime` — system uptime
- `cache.hitRate` / `cache.byType` — cache performance by type (session/persistent/search)
- `adapters` — per-adapter latency stats (count/avg/min/max)
- `diagnosis` — total/success/failed counts, success rate, last duration
- `llm.tokensUsed` / `llm.estimatedCost` — LLM usage tracking
- `dataCollection` — last collection time/stock count/duration

**Zero coupling**: Business code only calls `eventBus.publish(new MetricEvent.XXX(...))`. No direct dependency on MetricsCollector.

**DiagnosticContext** (`app.DiagnosticContext`) — structured logging via MDC (Mapped Diagnostic Context). Sets thread-local context (code/market/diagId) that appears in all log statements, enabling full-chain tracing of a single diagnosis across 24 DAG nodes.

**Usage**:
```java
DiagnosticContext.set("600519", "CN");
try {
    LOG.info("Starting diagnosis");  // Logs with [code=600519 market=CN diagId=a1b2c3d4]
    // ... diagnosis logic
} finally {
    DiagnosticContext.clear();  // Must clear to avoid ThreadLocal leak
}
```

**Log format**: Freeway's JULConsoleFormatter includes MDC automatically:
```
15:30:45.123 INFO  [code=600519 market=CN diagId=a1b2c3d4] AnalyseGraph - Starting diagnosis
```

**File logging**: Enable with `-Dfreeway.log.file=~/.freeway-agent/logs/agent.log`. Supports time+size dual rotation with GZIP compression.

**Integration points**: `AnalyseGraph.runGraph()` (diagnosis), `DataCollector.collectAll()` (data collection).

### Market Model

`Market` enum: `CN`, `US`, `HK`. `Market.detect(raw)` auto-detects from ticker format.

`TickerNormalizer` canonizes codes across markets:
- CN: `SH600519` / `688017.SH` → `600519`
- US: `AAPL` / `aapl` / `BABA.N` → `AAPL`
- HK: `0700.HK` / `HK00700` → `00700`

Also provides `toYahoo()`, `toSinaPrefix()`, `toTencent()` for external API symbol conversion.

`GlobalQuote` is the unified multi-market quote record. Nullable fields for market-specific data (PE, PB, 52w range, market cap, etc.). Uses the **Builder pattern** for incremental construction — each data source (Sina, Tencent, Yahoo) populates the fields it has, and `build()` produces the final record.

### Stock Identity Model

The system uses a layered stock identity model:

- **`StockIdentity`** — lightweight pipeline identifier: `record(String code, String name, Market market)`. The canonical "pointer" to a stock; replaces `(String code, Market market)` parameter pairs across the entire codebase. Factory: `StockIdentity.of(code, market)` or `StockIdentity.of(code, name, market)`.

- **`StockInfo`** — full reference data: `record(StockIdentity identity, Exchange exchange, Board board, String area, String industry, List<String> conceptTags)`. Tier-1 fields (exchange/board/area) populated at startup from East Money. Tier-2 fields (industry/conceptTags) lazy-loaded via FuyaoClient by `StockInfoEnricher`.

- **`Exchange`** / **`Board`** — enums with `detect(code)` that delegate market classification to `Market.detect()`, then specialize by CN code prefix (e.g., `688→STAR`, `6→SSE`).

- **`StockInfoIndex`** — stock catalog (~300 lines). Answers "which stocks exist" and "how to find them." Loads all ~6000 CN stocks from East Money batch API (`fields=f12,f14,f15`) at startup, derives exchange/board, persists to `stocks.jsonl`. Provides 5-phase search (exact code → prefix → substring → pinyin → TickerResolver) returning `List<StockIdentity>`. `getCore(StockIdentity)` returns Tier-1 `StockInfo`; `getIdentity(code)` returns resolved `StockIdentity`.

- **`StockInfoEnricher`** — lazy enrichment engine. Fetches industry + concept tags from FuyaoClient (同花顺) on demand, caches in-memory (TTL 5 min) and persists to `stock_info.jsonl` (separate from `stocks.jsonl` so index rebuilds don't lose enrichment). `FuyaoDataAdapter` shares the enricher cache via `peekCache()`/`putCache()` to avoid duplicate API calls within a diagnosis.

- **`DataService`** — assembly point. Combines `StockInfoIndex` (core fields) + `StockInfoEnricher` (enrichment) into complete `StockInfo`. All public methods accept `StockIdentity`.

## Data Layer (`freeway-agent-data`)

### Two-tier architecture

The data layer has **two coexisting patterns**:

1. **Legacy direct clients** — `TencentQuoteClient`, `MootdxClient`, `BaiduKLineClient`, `UsQuoteClient`, `UsKLineClient`, `HkQuoteClient`, `HkKLineClient`, `NewsClient`, `FundFlowClient`, `FundamentalsClient`, `XueqiuClient`, `CailianPressClient`, `SignalDataClient`. Each owns its own HTTP client (or TCP socket), parses responses, and returns domain objects. These still work independently and are used directly by some routes.

2. **Adapter + DataFeed architecture** — the newer pattern. Each data source implements `SourceAdapter` (SPI interface in `spi/`), declaring which `DataTopic`(s) and `Market`(s) it serves. `DataFeed` receives `List<SourceAdapter>` via constructor injection (ordered by contribution priority). Runs all matching adapters in parallel via `collect()`, merges results through `TopicNormalizer` (dedup by credibility), and returns unified `DataItem` records. `fetch()` provides failover-chain semantics (first non-empty adapter wins).

**Key model types:**
- `DataCategory` — enum: `MARKET`, `FUNDAMENTALS`, `NEWS`, `SENTIMENT`, `FLOW`, `POLICY`, `CONTEXT`
- `DataTopic` — enum: `QUOTE`, `KLINE`, `WEEKLY_KLINE`, `MONTHLY_KLINE`, `NEWS`, `FINANCIALS`, `SENTIMENT`, `FUND_FLOW`, `SIGNALS`, `INDUSTRY`
- `DataItem` — record: `category`, `subCategory`, `source`, `credibility` (1–10), `timestamp`, `content`

**15 registered adapters** (in `DataModule`, fallback-priority order):

| # | Adapter | Topics | Markets |
|---|---------|--------|---------|
| 1 | tencent-quote | QUOTE | CN/US/HK |
| 2 | sina-quote | QUOTE | US |
| 3 | db-kline | KLINE | CN |
| 4 | sina-kline | KLINE/WEEKLY/MONTHLY | US |
| 5 | yahoo-kline | KLINE | HK |
| 6 | mootdx-kline | KLINE/WEEKLY/MONTHLY | CN |
| 7 | cailian-news | NEWS | CN |
| 8 | news-cache | NEWS | CN/US/HK |
| 9 | fundamentals-cache | FINANCIALS | CN/US/HK |
| 10 | eastmoney-news | NEWS | CN/US/HK |
| 11 | xueqiu-sentiment | SENTIMENT | CN |
| 12 | guba-sentiment | SENTIMENT | CN |
| 13 | eastmoney-fundamentals | FINANCIALS | CN/US/HK |
| 14 | eastmoney-fundflow | FUND_FLOW | CN |
| 15 | eastmoney-signals | SIGNALS, INDUSTRY | CN |

### Direct data clients (legacy pattern)

**A-share data sources:**
- **TencentQuoteClient** — real-time quotes via `http://qt.gtimg.cn/q=...` (GBK-encoded, batch)
- **MootdxClient** — K-line via raw TCP to TDX servers (binary protocol, port 7709, variable-length price encoding)
- **BaiduKLineClient** — K-line with pre-computed MA5/MA10/MA20 via Baidu Finance API

**US stock data sources:**
- **UsQuoteClient** — Sina (`gb_AAPL`, 36 fields) primary, Tencent (`usAAPL`, 71 fields) fallback
- **UsKLineClient** — Sina Finance daily K-line API (back to 1984)

**HK stock data sources:**
- **HkQuoteClient** — Tencent (`r_hk00700`, 78 fields) primary, Sina (`rt_hk00700`, 25 fields) fallback
- **HkKLineClient** — Yahoo Finance chart API (v8, zero crumb) for HK (and US as secondary)

**Additional data sources (all markets):**
- **FundamentalsClient** — multi-market fundamentals via East Money datacenter. CN: `RPT_LICO_FN_CPD`, US: `RPT_USF10_FN_GMAININDICATOR`, HK: `RPT_HKF10_FN_GMAININDICATOR`. Returns revenue, netProfit, roe, eps, debtRatio, etc.
- **XueqiuClient** — stock discussion posts from Xueqiu (雪球) public API, zero auth, used for CN sentiment (credibility 7)
- **CailianPressClient** — breaking financial news from Cailian Press (cls.cn), zero auth, highest credibility (9) CN news source
- **SignalDataClient** — five East Money free data sources: dragon tiger board (龙虎榜), consensus EPS (分析师一致预期), concept blocks (概念板块), industry ranking (申万行业), hot stocks (强势股)
- **NewsClient** — multi-market financial news (East Money JSONP for CN, Yahoo Finance RSS for US/HK). Returns up to 10 `NewsArticle` records.
- **FundFlowClient** — A-share capital flow from East Money push2: main force net inflow/outflow (超大单/大单/中单/小单) and northbound capital flow (沪股通/深股通)

**Static helper convention:** Every data client has private `bd(String)` (BigDecimal parser), `lng(String)` (long parser), and `nvl(T, T)` (null→default) helpers. These are copied per-class, not shared — follow this pattern when adding new clients. Shared utilities live in `DataUtils`: `bd(String[], int)`, `field(String[], int)`, `intParam()`, `formatKlineBars()`, `escapeJson()`.

### Persistence

**KLineStore** — custom fixed-record binary format at `~/.freeway-agent/market/kline/{MARKET}/{CODE}.bin` (one file per stock per market). V2 format: 56 bytes/record, little-endian. Supports `Period.DAILY` (`{code}.bin`), `Period.WEEKLY` (`{code}_W.bin`), and `Period.MONTHLY` (`{code}_M.bin`) via suffix convention. Auto-migrates V1 (44-byte) records. Multi-market: `CN/`, `US/`, `HK/` subdirectories.

**DataCollector** incrementally fetches K-line via mootdx and upserts only bars newer than the latest stored date. Runs on startup (via `RuntimeHook`) and on `POST /api/data/collect`.

**Cache infrastructure** — three date-keyed JSONL caches for point-in-time backtest replay, all at `~/.freeway-agent/market/`:
- `FundamentalsCache` — `market/fundamentals/{code}.jsonl`
- `NewsCache` — `market/news/{code}.jsonl`
- `FundFlowCache` — `market/fundflow/{code}.jsonl`

All return data filtered by `asOfDate` for backtest replay.

### Technical Indicators & Risk

**Technical indicators** (`indicator.IndicatorCalc`): Pure Java — MA, EMA, MACD, RSI, KDJ, Bollinger Bands. Works with any K-line source.

`indicator.TechnicalSummary`: Pre-computes all indicators from bars into a structured record, then formats a Chinese prompt context (`toPromptContext()`) for the market analyst. Also computes `WeeklySummary` from daily bars (weekly aggregation with trend detection and MA alignment for multi-timeframe resonance). Eliminates LLM computing indicators from raw OHLCV — saves tokens and guarantees arithmetic precision.

`indicator.RiskMetrics`: Quantitative risk metrics computed from price history — annualVolatility, VaR95, VaR99, maxDrawdown, sharpeRatio, avgDailyReturn, positiveDays. Injected into the diagnosis context by `AnalyseGraph`.

### Screener, Alerts & Events

`StockScreener` is a pluggable interface. The single implementation `MaGoldenCrossScreener` detects MA golden crosses using Baidu's pre-computed moving averages. `ScoringSignal` is the unified scoring output record (code, screenerName, score 0–100, reason, signalDate).

`AlertService` — simple price alert system persisted to `~/.freeway-agent/alerts.json`. Two directions ("above"/"below"). Checked during scheduled data collection. Notifications published via EventBus + `WebhookClient` (企业微信机器人 format; reads `NOTIFY_WEBHOOK_URL` from sysprop/env).

`AgentEvent` — sealed interface for EventBus SSE notifications: `DataCollectStarted/Progress/Done/Failed`, `DiagnosisStarted/Done/Failed`, `FreshnessAlert`.

## Diagnosis Engine (`freeway-agent-analysis`)

### DAG structure (three modes)

`AnalyseGraph` defines the diagnosis DAG via `Graph.create("stock-diagnosis", spec -> ...)` with `FlowDriver`/`FlowEngine` evaluating it. `FlowContext` carries `ticker`, `market`, `quote`, `klines`, `analystReports`, `thesis`, and the final `DiagnosisResult` between nodes.

There are **three diagnosis modes** (`?mode=light|medium|full`):

**Full mode** (`diagnose(code, market)`, ~23 nodes, ~5 min):
```
Collect → [7 analysts in PARALLEL] → QualityGate → Manager
  → Bull0→Bear0→Bull1→Bear1→Bull2→Bear2 (3 debate rounds)
  → Plan → Trader
  → RiskDebate (N rounds: aggressive→conservative→neutral each)
  → PM → End
```

**Medium mode** (`diagnoseMedium`, ~12 nodes, ~3 min): analysts → qualityGate → manager → 1 debate round → PM

**Light mode** (`diagnoseLight`, ~8 nodes, ~2 min): analysts → qualityGate → manager → PM (no debates)

`diagnoseWithDate(code, market, backtestDate)` runs historical point-in-time diagnosis for backtesting.

### Analyst nodes (all in `analyst/` package, implementing `Analyst` interface)

1. **Collect** — snapshot quote + K-line (Baidu for CN, Sina for US, Yahoo for HK; extended to 250 days default)
2. **MarketAnalyst** (技术) — pre-computed `TechnicalSummary` + `WeeklySummary` (multi-timeframe) + last 10 OHLCV bars. Pure Java computation with retry logic.
3. **FundamentalsAnalyst** (基本面) — reads `DataItem` FUNDAMENTALS + CONTEXT categories. Implements contrarian investment logic.
4. **SentimentAnalyst** (情绪) — `DataItem` NEWS+SENTIMENT + `searchNews` tool. Tags credibility, deduplicates items by source.
5. **NewsAnalyst** (新闻) — `DataItem` NEWS + `searchNews` tool.
6. **PolicyAnalyst** (政策) — `DataItem` NEWS+CONTEXT + `searchNews` + `searchRegulation` tools. A-share only.
7. **LockupAnalyst** (解禁) — `DataItem` NEWS + `searchNews` + `checkLockup` tools. A-share only.
8. **HotMoneyAnalyst** (游资) — `DataItem` FLOW+NEWS+CONTEXT + `searchNews` tool. A-share only.

All analysts receive **per-role memory injection** via `memory.getAnalystContextForPrompt(code, role)` — the previous diagnosis report for that specific role with actual outcomes, so analysts can maintain consistency or correct past errors.

### Quality gate

`QualityGate` runs after all analysts complete and before the manager. Checks: minimum report length (200 chars), failure markers (like "无法获取"), assigns A–F grades per report. If ≥4 reports fail, the pipeline skips LLM review and returns early.

### Manager, Debate & Strategy (extracted to sub-packages)

**ResearchManager** (`manager/`): synthesizes the 7 analyst reports + quality gate results into an investment thesis using `deepLlm`. Has tools (`searchNews`, `getFundFlow`) with up to 3 rounds of LLM tool-calling.

**BullBearDebate** (`debate/`): multi-round adversarial debate. Each round: bull argues for, bear argues against. Configurable rounds (default 3).

**RiskDebate** (`debate/`): multi-round three-way risk debate. Each round: aggressive (larger position, earlier entry, wider stop) → conservative (smaller position, confirmation entry, tighter stop) → neutral (balanced). Configurable rounds via `DIAGNOSIS_RISK_ROUNDS` (default 2). Injected into PM context to influence final sizing.

**DebateSummarizer** (`debate/`): compresses debate transcripts for PM consumption.

**Plan node** (`makePlan()`): generates a structured investment plan with entry range, stop loss, targets, and time horizon using `deepLlm`.

**Trader node** (`trade()`): converts the plan into executable trading strategy with market-specific constraints (T+1/price limits for A-share, T+0 for US/HK).

### PM (final decision)

The Portfolio Manager node (`pm`) receives: all analyst reports, manager thesis, debate summaries, risk debate output, plan, trader strategy, past context (up to 3 same-ticker + 3 cross-ticker past decisions), and confidence calibration stats. Produces the final BUY/HOLD/SELL decision with position sizing, confidence, and reasoning.

### LLM Client

`LlmClient` is a minimal OpenAI-compatible client (no SDK dependency). It sends `chat/completions` requests with `response_format: json_object` and extracts JSON from markdown code blocks if the model wraps them. Also supports **function calling** via `Tool`/`ToolCall`/`ToolExecutor` records — `chatWithTools()` sends tool definitions, the LLM may respond with tool calls, and the client executes them via the provided executor and returns the final response.

Prompts are owned by each role class (`MarketAnalyst.prompt()`, etc.); `MarketLabels` provides shared `marketLabel()`/`currencyLabel()` helpers.

### Data types

`DiagnosisResult` is a record with nested `Decision` enum and `AnalystReport` record — the API returns it directly as JSON.

`DiagnosisEvent` is a record emitted as the DAG progresses (`node`, `status`, `label`, `message`, `progress`, `extra`). The `/api/analysis/{code}/stream` endpoints send these as Server-Sent Events. `AnalyseGraph.diagnose(code, market, listener)` accepts a `DiagnosisEvent.Listener` callback.

`NodeEmitter.NODE_PROGRESS` maps 23+ DAG nodes to 0–100 progress values for SSE streaming.

### Memory & Reflection System (记忆与反思)

`DiagnosisMemory` implements a Phase-A/Phase-B deferred reflection loop over stock diagnoses, with per-role analyst memory and confidence calibration.

**Phase A (store):** After `diagnose()` completes, `markPending(ticker, market, result)` stores the decision, 7 analyst reports (serialized as JSON), and the full reasoning to `~/.freeway-agent/market/memory/{TICKER}.json` with `pending: true`.

**Phase B (resolve):** Before the next diagnosis of the same stock, `getPending(code).ifPresent(pending -> resolvePending(...))` fetches the decision-date price via `fetchPriceAtDate(code, market, decisionDate)`, computes raw + alpha return (market benchmark: SPY/US, 000300/CN, HSI/HK; gracefully degrades to 0), generates a structured LLM reflection with self-assessment against prior reflections, and stores the resolved entry.

**Past context injection:** `getPastContextFull(code)` provides up to 3 same-ticker + 3 cross-ticker past decisions to the PM's `finalDecide()`.

**Per-role analyst memory:** `getAnalystContextForPrompt(code, role)` returns the previous diagnosis report for that specific analyst role with the actual outcome. Injected into each analyst node's context.

**Confidence calibration:** `accuracyStats(ticker)` computes historical win rate and calibration error. `getCalibrationContext(code)` injects the stats into the PM prompt.

**Reflection self-assessment:** When generating a new reflection, `getLastReflection(code)` retrieves the previous resolved reflection for continuity analysis.

**Auto batch reflection:** A `RuntimeHook` named `"auto.reflect"` in `AnalysisModule.java` runs daily at 06:00, calling `resolveAllPending()`.

**DiagnosisStore** — JSONL append-only history at `~/.freeway-agent/analysis/history.jsonl`. Separate from memory; used for the history API and trend comparison.

**DiagnosisCheckpoint** — saves/restores `FlowContext` to `~/.freeway-agent/market/checkpoint/{code}_{market}.json` so interrupted diagnoses can resume from the last completed node.

### Backtest, Portfolio & Reporting

**BacktestService** — runs point-in-time historical diagnosis via `diagnoseWithDate()`. Uses the cache infrastructure (FundamentalsCache, NewsCache) for date-filtered data. Forward return check over 5 trading days. Returns totalRuns, wins, losses, winRate, avgReturn, and per-stock results.

**PortfolioService** — virtual portfolio with cash, holdings, and trade history. A-share transaction cost model (印花税, 佣金, 过户费). Persisted to `~/.freeway-agent/portfolio.json`.

**ReportGenerator** — `toHtml()` generates standalone HTML reports from `DiagnosisResult`.

**TokenCounter** — estimates LLM context token count (CJK chars vs ASCII vs digits, weighted scaling).

## CLI Module (`freeway-agent-cli`)

A standalone picocli (4.7.6) CLI with 20+ subcommands. No Freeway framework dependencies — uses JDK `java.net.http.HttpClient` to talk to a running server. Configurable via `FA_API_URL` env var (default `http://localhost:8080/api`).

Key subcommands: `fa diagnose|diag`, `fa quote|q`, `fa kline|k`, `fa indicator|i`, `fa search|s`, `fa watchlist|w`, `fa portfolio|pf`, `fa overview`, `fa screen`, `fa backtest|b`, `fa compare`, `fa sentiment`, `fa alerts`, `fa collect`, `fa pulse`, `fa dag`, `fa datafeed|df`, `fa status`, `fa metrics`, `fa memory|mem`, `fa history|hist`, `fa rerun`.

## Frontend (`freeway-agent-web`)

Vue 3 + TypeScript + Vite. Key dependencies: **Naive UI** (component library), **lightweight-charts** (K-line chart), **Pinia** (state management).

The entire UI lives in a **single `App.vue` component** (~789 lines) — there is no Vue Router. UI sections are shown/hidden via `v-if` bound to `store.activeMarket` and `store.diagnosis`. The two-column grid layout: data table (left) / K-line chart + indicators + diagnosis (right). Includes a diagnostic progress timeline (grouped by phase with expand/collapse), reflection/memory panel, technical indicator table, and chart overlays.

- `market.ts` Pinia store: the **only store**. Manages `activeMarket`, per-market watchlists, and all API calls. API calls use relative paths (`/api/...`) — Vite proxies `/api` to `localhost:8080` in dev; production needs its own reverse proxy.
- `KLineChart.vue`: renders candlestick + volume chart via lightweight-charts. Dark theme (`#1a1a2e` background). Accepts any `{date, open, high, low, close, volume}` array — market-agnostic. Supports MA/Bollinger overlays.
- `App.vue`: market tabs (A股/美股/港股), dynamic `NDataTable` columns per market (PE/PB for CN, market cap/52w for US/HK), diagnosis section with SSE streaming progress, memory/reflection cards.

## API Endpoints

### A-share
| Method | Path | Description |
|---|---|---|
| GET | `/api/quote/:code` | Real-time quote snapshot |
| GET | `/api/quotes/batch?codes=a,b,c` | Batch quotes |
| GET | `/api/quote/:code/kline?days=60` | K-line from local store |
| GET | `/api/cn/indicator/:code/:name` | Tech indicator (macd/rsi/kdj/boll/ma) |
| GET | `/api/screen` | Screener signals (MA golden cross) |
| GET | `/api/analysis/:code` | Full LLM diagnosis (JSON) |
| GET | `/api/analysis/:code/stream` | SSE streaming diagnosis with progress events |
| GET | `/api/analysis/health` | Diagnosis engine health status |
| POST | `/api/data/collect` | Trigger K-line data collection |
| GET | `/api/data/stats` | Store row count + path |
| GET | `/api/data/freshness` | K-line freshness check per stock |

### US Stocks
| Method | Path | Description |
|---|---|---|
| GET | `/api/us/quote/:ticker` | Single US quote (Sina→Tencent) |
| GET | `/api/us/quotes/batch?tickers=a,b` | Batch US quotes |
| GET | `/api/us/kline/:ticker?num=120` | Daily K-line from Sina |
| GET | `/api/us/indicator/:ticker/:name` | Tech indicator (macd/rsi/kdj/boll/ma) |
| GET | `/api/us/analysis/:ticker` | Full LLM diagnosis (JSON) |
| GET | `/api/us/analysis/:ticker/stream` | SSE streaming diagnosis with progress events |

### HK Stocks
| Method | Path | Description |
|---|---|---|
| GET | `/api/hk/quote/:code` | Single HK quote (Tencent→Sina) |
| GET | `/api/hk/quotes/batch?codes=a,b` | Batch HK quotes |
| GET | `/api/hk/kline/:code?range=6mo` | Daily K-line from Yahoo |
| GET | `/api/hk/indicator/:code/:name` | Tech indicator (macd/rsi/kdj/boll/ma) |
| GET | `/api/hk/analysis/:code` | Full LLM diagnosis (JSON) |
| GET | `/api/hk/analysis/:code/stream` | SSE streaming diagnosis with progress events |

### Watchlist, Search & Events
| Method | Path | Description |
|---|---|---|
| GET | `/api/watchlist/{market}` | Get watchlist for market |
| POST | `/api/watchlist/{market}?stocks=...` | Update watchlist |
| GET | `/api/watchlist/overview/{market}` | Watchlist with live quotes + last diagnosis decisions |
| GET | `/api/search?q=...&limit=8` | Stock name/code/pinyin search |
| GET | `/api/events/stream` | SSE event stream (collection/diagnosis progress) |

### Diagnosis History, Rerun & Batch
| Method | Path | Description |
|---|---|---|
| GET | `/api/analysis/{code}/history?limit=15` | Diagnosis history for a stock |
| GET | `/api/analysis/history` | History range query |
| GET | `/api/analysis/{code}/trend` | Trend comparison vs prior diagnosis |
| GET | `/api/analysis/{code}/report` | Standalone HTML report |
| POST | `/api/analysis/{code}/rerun` | Re-run diagnosis for a stock |
| GET | `/api/analysis/batch/{market}` | Batch diagnosis over watchlist |
| GET | `/api/compare?codes=...` | Multi-stock comparison |
| GET | `/api/analysis/stats` | Analysis statistics |
| GET | `/api/analysis/latest` | Latest diagnosis results |

### Backtest & Portfolio
| Method | Path | Description |
|---|---|---|
| GET | `/api/backtest/{code}` | Single-stock point-in-time backtest |
| GET | `/api/backtest/batch/{market}` | Batch backtest over watchlist |
| GET | `/api/backtest/batch/{market}/csv` | Batch backtest CSV export |
| GET | `/api/portfolio` | Virtual portfolio state |
| POST | `/api/portfolio/execute` | Execute trade based on diagnosis signal |

### Sentiment, Pulse & Alerts
| Method | Path | Description |
|---|---|---|
| GET | `/api/sentiment/{market}` | Market sentiment thermometer (bullish/bearish/neutral) |
| GET | `/api/pulse/{code}` | Quick market pulse (live quote + last diagnosis) |
| GET | `/api/alerts` | List price alerts |
| POST | `/api/alerts` | Add price alert (params: code, target, direction) |
| GET | `/api/alerts/remove` | Remove price alert |

### Memory
| Method | Path | Description |
|---|---|---|
| GET | `/api/memory` | List all memory entries |
| GET | `/api/memory/{code}` | View a single memory entry |
| POST | `/api/memory/{code}/reflect` | Manually trigger reflection |
| DELETE | `/api/memory/{code}` | Delete a memory entry |

### System
| Method | Path | Description |
|---|---|---|
| GET | `/healthz` | Health check |
| GET | `/api/health/all` | Full health check (all subsystems) |
| GET | `/api/metrics` | System metrics (cache hit rates, diagnosis stats, adapter latency, LLM usage, data collection) |
| GET | `/api/dag` | DAG topology viewer |
| GET | `/api/datafeed` | DataFeed adapter status |

## Supplemental Documentation

`STORAGE.md` — full data model: directory layout under `~/.freeway-agent/`, K-line binary format (V2: 56 bytes/record, little-endian, field layout), memory JSON schema, cache JSONL formats, file lifecycle (creation/settlement/snapshot/rotation/deletion), and reflection prompt structure.
