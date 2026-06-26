# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

### Build & Run

```bash
# Java backend (Maven multi-module)
mvn -pl freeway-agent-app exec:java -Dexec.mainClass=com.jujin.freeway.agent.app.AgentApp

# Or package and run
mvn -pl freeway-agent-app package -DskipTests
java -jar freeway-agent-app/target/freeway-agent-app-*.jar

# Frontend — install, dev, build
cd freeway-agent-web && npm install
cd freeway-agent-web && npm run dev          # Vite dev server on :3000
cd freeway-agent-web && npm run build        # vue-tsc type-check + Vite build
cd freeway-agent-web && npm run preview      # Preview production build

# Run all tests
mvn test

# Run a single test class (tests are in freeway-agent-data; diagnosis has none)
mvn -pl freeway-agent-data test -Dtest=TencentQuoteClientTest
```

The backend starts on `http://localhost:8080`. The frontend dev server runs on `http://localhost:3000` and proxies `/api` to the backend.

**Test conventions:** All tests are real integration tests that hit live third-party APIs — no Mockito, no stubs. Tests instantiate concrete classes directly (no DI container). All tests are in `freeway-agent-data`; there are no tests in `freeway-agent-diagnosis` or `freeway-agent-app`.

**Logging:** SLF4J over Logback (via Freeway's `freeway-boot` dependency). Logback is configured via `logback.xml` on the classpath. Default level is INFO; set `-Dlog.level=DEBUG` for debug logging.

## Required Config

LLM diagnosis is optional. Set these env vars (or `-D` flags) to enable it:
- `LLM_API_KEY` (required)
- `LLM_BASE_URL` (defaults to `https://api.deepseek.com/v1`)
- `LLM_FAST_MODEL` (defaults to `deepseek-v4-flash`)
- `LLM_DEEP_MODEL` (defaults to `deepseek-v4-pro`)

The API is OpenAI-compatible, so any provider with that interface works (OpenAI, DeepSeek, local LLM proxy, etc.).

**JDK:** This project requires **JDK 25+** (set in the parent POM's `maven.compiler.source/target`).

## Architecture

This is an **AI-powered multi-market stock analysis agent** (A-share, US, HK) built on the [Freeway](https://github.com/dzb/freeway) framework — a custom Java IoC/HTTP framework.

### Maven Modules (dependency order — compile in this sequence)

| Module | Role | Depends on |
|---|---|---|
| `freeway-agent-data` | Market data layer: quote clients (CN/US/HK), K-line DB, screeners, indicators | freeway-ioc, freeway-http, freeway-commons, H2 |
| `freeway-agent-diagnosis` | LLM-powered multi-step stock diagnosis pipeline | freeway-agent-data, freeway-flow |
| `freeway-agent-app` | Entry point; assembles modules and starts the Freeway HTTP server | freeway-agent-data, freeway-agent-diagnosis, freeway-boot |

### Freeway Framework Patterns

The project uses Freeway's **Module2** pattern for IoC wiring. Each module implements `Module2.bind(Binder)`:
- `b.bind(Iface.class).to(Impl.class)` — service binding
- `b.contribute(Route.class).add(Route.get("/path", handler))` — HTTP route registration
- `b.contribute(RuntimeHook.class).add(...)` — startup/shutdown hooks

`FreewayApp.run(args, modules)` bootstraps the IoC container with the given modules and starts the embedded HTTP server.

### Market Model

`Market` enum: `CN`, `US`, `HK`. `Market.detect(raw)` auto-detects from ticker format.

`TickerNormalizer` canonizes codes across markets:
- CN: `SH600519` / `688017.SH` → `600519`
- US: `AAPL` / `aapl` / `BABA.N` → `AAPL`
- HK: `0700.HK` / `HK00700` → `00700`

Also provides `toYahoo()`, `toSinaPrefix()`, `toTencent()` for external API symbol conversion.

`GlobalQuote` is the unified multi-market quote record. Nullable fields for market-specific data (PE, PB, 52w range, market cap, etc.). Uses the **Builder pattern** for incremental construction — each data source (Sina, Tencent, Yahoo) populates the fields it has, and `build()` produces the final record.

`TickerResolver` resolves Chinese stock names to codes (e.g., "贵州茅台" → "600519"). Has a seeded `ConcurrentHashMap` of 10 common names and fuzzy substring matching. Names resolved at runtime are cached. Used by `DiagnosisGraph` so the diagnosis endpoint accepts both codes and Chinese names.

### Data Layer (`freeway-agent-data`)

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

**Technical indicators** (`indicator.IndicatorCalc`): Pure Java — MA, EMA, MACD, RSI, KDJ, Bollinger Bands. Works with any K-line source.

**Static helper convention:** Every data client has private `bd(String)` (BigDecimal parser), `lng(String)` (long parser), and `nvl(T, T)` (null→default) helpers. These are copied per-class, not shared — follow this pattern when adding new clients. `NewsClient` uses Freeway's `CoercerDefault` for type-safe conversion (e.g. `LocalDate` → `String`).

`NewsClient` fetches financial news for sentiment analysis. Multi-market: East Money JSONP search API (CN), Yahoo Finance RSS (US/HK). Zero auth required. Returns up to 10 `NewsArticle` records. Used by `DiagnosisGraph`'s sentiment, news, policy, and lockup analyst nodes.

`FundFlowClient` fetches A-share capital flow data from East Money's push2 API: daily main force net inflow/outflow (超大单/大单/中单/小单) and northbound capital flow (沪股通/深股通). Zero auth required. Used by `DiagnosisGraph`'s hot money analyst node.

`QuoteService` is the unified facade for A-shares; `QuoteServiceImpl` delegates to the appropriate client.

`KLineRepository` persists daily K-line to an **H2 file database** at `~/.freeway-agent/stockdb.mv.db` (auto-created). Multi-market schema: `(market, code, trade_date)` PK. Auto-migrates existing single-market DBs.

`DataCollector` incrementally fetches K-line via mootdx and upserts only bars newer than the latest stored date. It runs on startup (via `RuntimeHook`) and on the `POST /api/data/collect` endpoint.

`StockScreener` is a pluggable interface. The single implementation `MaGoldenCrossScreener` detects MA golden crosses using Baidu's pre-computed moving averages.

**Module wiring:**
- `QuoteModule` — A-share routes + DB + screener
- `GlobalQuoteModule` — US/HK quote/K-line/indicator routes
- Both are instantiated in `AgentApp.main()`

### Diagnosis Engine (`freeway-agent-diagnosis`)

`DiagnosisGraph.diagnose(code, market)` runs a **freeway-flow DAG** with 7 analyst roles:

```
Start → Collect → Market → Fundamentals
  → Sentiment → News → Policy → Lockup → HotMoney
  → Manager → Bull → Bear → PM → End
```

The DAG is defined via `Graph.create("stock-diagnosis", spec -> ...)` with `FlowDriver`/`FlowEngine` evaluating it. Each node is a lambda resolved by `resolveTask(String name)`. `FlowContext` carries state between nodes.

1. **Collect** — snapshot quote + 60-day K-line (Baidu for CN, Sina for US, Yahoo for HK)
2. **Market analyst** (技术) — technical analysis from K-line data, using `fastLlm`
3. **Fundamentals analyst** (基本面) — PE/PB/market cap analysis, using `fastLlm`
4. **Sentiment analyst** (情绪) — retail sentiment from news, using `fastLlm` + `NewsClient`
5. **News analyst** (新闻) — financial news classification with source credibility hierarchy, using `fastLlm` + `NewsClient`
6. **Policy analyst** (政策) — five-layer A-share policy framework, using `fastLlm` + `NewsClient`
7. **Lockup watcher** (解禁) — lockup expiry & insider reduction monitoring, using `fastLlm` + `NewsClient`
8. **Hot money tracker** (游资) — capital flow & volume anomaly analysis, using `fastLlm` + `NewsClient`
9. **Research manager** — synthesizes all 7 analyst reports into a thesis, using `deepLlm`
10. **Bull/Bear debate** — two fast LLM calls argue opposite sides of the thesis
11. **Portfolio manager** — final BUY/HOLD/SELL decision, using `deepLlm`

**Known issue:** `AnalystPrompt` has market-aware methods (`marketAnalyst(Market)`, `fundamentalsAnalyst(Market)`) that produce market-specific prompts (US compares to S&P 500, HK considers AH premium, etc.), but `DiagnosisGraph.runAnalyst()` currently uses the CN-only constants `MARKET_ANALYST`/`FUNDAMENTALS_ANALYST`. The `market` variable is available in the flow context — it just needs to be wired through.

`LlmClient` is a minimal OpenAI-compatible client (no SDK dependency). It sends `chat/completions` requests with `response_format: json_object` and extracts JSON from markdown code blocks if the model wraps them. Also supports **function calling** via `Tool`/`ToolCall`/`ToolExecutor` records — `chatWithTools()` sends tool definitions, the LLM may respond with tool calls, and the client executes them via the provided executor and returns the final response. All prompts (in Chinese) are defined in `AnalystPrompt`.

`DiagnosisResult` is a record with nested `Decision` enum and `AnalystReport` record — the API returns it directly as JSON.

**SSE streaming:** `DiagnosisEvent` is a record emitted as the DAG progresses (`node`, `status`, `label`, `message`, `progress`, `extra`). The `/api/diagnosis/{code}/stream` endpoints send these as Server-Sent Events. `DiagnosisGraph.diagnose(code, market, listener)` accepts a `DiagnosisEvent.Listener` callback; the non-stream endpoints call the same method without a listener and return only the final result.

The DAG runs on the **freeway-flow** framework (`Graph`, `FlowDriver`, `FlowEngine`, `FlowContext`). Each node is a lambda resolved by `resolveTask(String name)` from a registry of 11 tasks. The flow spec is defined inline in `DiagnosisGraph`'s constructor via `Graph.create("stock-diagnosis", spec -> ...)`. `FlowContext` carries `ticker`, `market`, `quote`, `klines`, `analystReports`, `thesis`, and the final `DiagnosisResult` between nodes.

### Frontend (`freeway-agent-web`)

Vue 3 + TypeScript + Vite. Key dependencies: **Naive UI** (component library), **lightweight-charts** (K-line chart), **Pinia** (state management).

The entire UI lives in a **single `App.vue` component** (~317 lines) — there is no Vue Router. UI sections are shown/hidden via `v-if` bound to `store.activeMarket` and `store.diagnosis`. The two-column grid layout: data table (left) / K-line chart + indicators + diagnosis (right).

- `market.ts` Pinia store: the **only store**. Manages `activeMarket`, per-market watchlists (10 stocks each, duplicated in both the store and Java code), and all API calls. API calls hardcode `http://localhost:8080/api` — Vite's proxy only applies in dev.
- `KLineChart.vue`: renders candlestick + volume chart via lightweight-charts. Dark theme (`#1a1a2e` background). Accepts any `{date, open, high, low, close, volume}` array — market-agnostic.
- `App.vue`: market tabs (A股/美股/港股), dynamic `NDataTable` columns per market, technical indicator panel for US/HK, diagnosis section. Column definitions differ per market (e.g., PE/PB for CN, market cap/52w for US/HK).
- Vite proxies `/api` to `localhost:8080` (dev only; production needs its own reverse proxy)

### API Endpoints

#### A-share
| Method | Path | Description |
|---|---|---|
| GET | `/api/quote/:code` | Real-time quote snapshot |
| GET | `/api/quotes/batch?codes=a,b,c` | Batch quotes |
| GET | `/api/quote/:code/kline?days=60` | K-line from local DB |
| GET | `/api/screen` | Screener signals (MA golden cross) |
| GET | `/api/diagnosis/:code` | Full LLM diagnosis pipeline (JSON) |
| GET | `/api/diagnosis/:code/stream` | SSE streaming diagnosis with progress events |
| GET | `/api/diagnosis/health` | Diagnosis engine health status |
| POST | `/api/data/collect` | Trigger K-line data collection |
| GET | `/api/data/stats` | DB row count + path |

#### US Stocks
| Method | Path | Description |
|---|---|---|
| GET | `/api/us/quote/:ticker` | Single US quote (Sina→Tencent) |
| GET | `/api/us/quotes/batch?tickers=a,b` | Batch US quotes |
| GET | `/api/us/watchlist` | Pre-configured US top 10 quotes |
| GET | `/api/us/kline/:ticker?num=120` | Daily K-line from Sina |
| GET | `/api/us/indicator/:ticker/:name` | Tech indicator (macd/rsi/kdj/boll/ma) |
| GET | `/api/us/diagnosis/:ticker` | Full LLM diagnosis (JSON) |
| GET | `/api/us/diagnosis/:ticker/stream` | SSE streaming diagnosis with progress events |

#### HK Stocks
| Method | Path | Description |
|---|---|---|
| GET | `/api/hk/quote/:code` | Single HK quote (Tencent→Sina) |
| GET | `/api/hk/quotes/batch?codes=a,b` | Batch HK quotes |
| GET | `/api/hk/watchlist` | Pre-configured HK top 10 quotes |
| GET | `/api/hk/kline/:code?range=6mo` | Daily K-line from Yahoo |
| GET | `/api/hk/indicator/:code/:name` | Tech indicator (macd/rsi/kdj/boll/ma) |
| GET | `/api/hk/diagnosis/:code` | Full LLM diagnosis (JSON) |
| GET | `/api/hk/diagnosis/:code/stream` | SSE streaming diagnosis with progress events |

#### Health
| Method | Path | Description |
|---|---|---|
| GET | `/healthz` | Health check |
