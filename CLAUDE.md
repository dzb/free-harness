# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & Run

```bash
# Java backend (Maven multi-module)
mvn -pl freeway-agent-app exec:java -Dexec.mainClass=com.jujin.freeway.agent.app.AgentApp

# Or package and run
mvn -pl freeway-agent-app package -DskipTests
java -jar freeway-agent-app/target/freeway-agent-app-*.jar

# Frontend dev server (from freeway-agent-web/)
cd freeway-agent-web && npm run dev

# Run all tests
mvn test

# Run a single test class
mvn -pl freeway-agent-data test -Dtest=TencentQuoteClientTest
```

The backend starts on `http://localhost:8080`. The frontend dev server runs on `http://localhost:3000` and proxies `/api` to the backend.

## Required Config

LLM diagnosis is optional. Set these env vars (or `-D` flags) to enable it:
- `LLM_API_KEY` (required)
- `LLM_BASE_URL` (defaults to `https://api.deepseek.com/v1`)
- `LLM_FAST_MODEL` (defaults to `deepseek-v4-flash`)
- `LLM_DEEP_MODEL` (defaults to `deepseek-v4-pro`)

The API is OpenAI-compatible, so any provider with that interface works (OpenAI, DeepSeek, local LLM proxy, etc.).

## Architecture

This is an **AI-powered multi-market stock analysis agent** (A-share, US, HK) built on the [Freeway](https://github.com/dzb/freeway) framework — a custom Java IoC/HTTP framework.

### Maven Modules (dependency order)

| Module | Role |
|---|---|
| `freeway-agent-data` | Market data layer: quote clients (CN/US/HK), K-line DB, screeners, indicators |
| `freeway-agent-diagnosis` | LLM-powered multi-step stock diagnosis pipeline |
| `freeway-agent-app` | Entry point; assembles modules and starts the Freeway HTTP server |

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

`GlobalQuote` is the unified multi-market quote record. Nullable fields for market-specific data (PE, PB, 52w range, market cap, etc.). Builder pattern for incremental construction from different sources.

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

`QuoteService` is the unified facade for A-shares; `QuoteServiceImpl` delegates to the appropriate client.

`KLineRepository` persists daily K-line to an **H2 file database** at `~/.freeway-agent/stockdb.mv.db` (auto-created). Multi-market schema: `(market, code, trade_date)` PK. Auto-migrates existing single-market DBs.

`DataCollector` incrementally fetches K-line via mootdx and upserts only bars newer than the latest stored date. It runs on startup (via `RuntimeHook`) and on the `POST /api/data/collect` endpoint.

`StockScreener` is a pluggable interface. The single implementation `MaGoldenCrossScreener` detects MA golden crosses using Baidu's pre-computed moving averages.

**Module wiring:**
- `QuoteModule` — A-share routes + DB + screener
- `GlobalQuoteModule` — US/HK quote/K-line/indicator routes
- Both are instantiated in `AgentApp.main()`

### Diagnosis Engine (`freeway-agent-diagnosis`)

`DiagnosisGraph.diagnose(code)` runs a 5-step state machine:
1. **Collect** — snapshot quote + 60-day K-line from Baidu
2. **Analyst reports** — two parallel LLM calls (market/technical + fundamentals), using `fastLlm`
3. **Research manager** — synthesizes analyst reports into a thesis, using `deepLlm`
4. **Bull/Bear debate** — two fast LLM calls argue opposite sides of the thesis
5. **Portfolio manager** — final BUY/HOLD/SELL decision with confidence, using `deepLlm`

`LlmClient` is a minimal OpenAI-compatible client (no SDK dependency). It sends `chat/completions` requests with `response_format: json_object` and extracts JSON from markdown code blocks if the model wraps them. All prompts (in Chinese) are defined in `AnalystPrompt`.

`DiagnosisResult` is a record with nested `Decision` enum and `AnalystReport` record — the API returns it directly as JSON.

### Frontend (`freeway-agent-web`)

Vue 3 + TypeScript + Vite. Key dependencies: **Naive UI** (component library), **lightweight-charts** (K-line chart), **Pinia** (state management).

- `market.ts` Pinia store: market-aware API calls, activeMarket switching, separate watchlists per market
- `KLineChart.vue`: renders candlestick + volume chart from the K-line data (reused across all markets)
- `App.vue`: market tabs (A股/美股/港股), dynamic quote columns per market, technical indicator panel for US/HK, diagnosis with market fallback
- Vite proxies `/api` to `localhost:8080`

### API Endpoints

#### A-share
| Method | Path | Description |
|---|---|---|
| GET | `/api/quote/:code` | Real-time quote snapshot |
| GET | `/api/quotes/batch?codes=a,b,c` | Batch quotes |
| GET | `/api/quote/:code/kline?days=60` | K-line from local DB |
| GET | `/api/screen` | Screener signals (MA golden cross) |
| GET | `/api/diagnosis/:code` | Full LLM diagnosis pipeline |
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

#### HK Stocks
| Method | Path | Description |
|---|---|---|
| GET | `/api/hk/quote/:code` | Single HK quote (Tencent→Sina) |
| GET | `/api/hk/quotes/batch?codes=a,b` | Batch HK quotes |
| GET | `/api/hk/watchlist` | Pre-configured HK top 10 quotes |
| GET | `/api/hk/kline/:code?range=6mo` | Daily K-line from Yahoo |
| GET | `/api/hk/indicator/:code/:name` | Tech indicator (macd/rsi/kdj/boll/ma) |

#### Health
| Method | Path | Description |
|---|---|---|
| GET | `/healthz` | Health check |
