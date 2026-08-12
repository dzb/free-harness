# Freeway Agent

**AI-powered multi-market (CN/US/HK) stock analysis platform with LLM diagnosis, quantitative strategies, and portfolio backtesting.** Stack: Java 25+ (Freeway IoC), Vue 3 + Vite 8 + TS frontend.

## Project

- **Owner:** `com.jujin8.freeway:freeway-agent-parent:0.0.11` (Maven multi-module)
- **Backend entry:** `free-agent-app/.../AgentApp.main()` — IoC container with `AppModule` + `DbModule` + `DataModule` + `AnalysisModule` + `SchedulerModule` + `FlowModule` + `HttpModule`
- **CLI entry:** `free-agent-cli/.../Fa.java` (picocli, 34 subcommands, talks to backend via HTTP)
- **Frontend entry:** `free-agent-frontend/` — Vue 3 + Vite 8 + naive-ui + Pinia + vue-router
- **Config:** `~/.free-agent/config.json` (loaded by `AgentConfigLoader`)

## Commands

```bash
mvn install -DskipTests                      # build everything
mvn test                                     # all tests (live API, no mocks)
mvn -pl free-agent-app test -Dtest=XxxTest  # single test
mvn -pl free-agent-app exec:java -Dexec.mainClass=com.jujin.agent.app.AgentApp  # run backend :8080
mvn -pl free-agent-app package -DskipTests && java -jar target/free-agent.jar
mvn -pl free-agent-cli package -DskipTests
java -jar free-agent-cli/target/free-agent-cli-*.jar diagnose 600519  # CLI diagnosis
cd free-agent-frontend && npm install && npm run dev  # frontend :3000, proxies /api → :8080
mvn -pl free-agent-data-model compile       # build a sub-module alone
```

## Architecture

| Module | Role |
|---|---|
| `free-agent-data-model` | POJOs + SPI interfaces, **zero dependencies** |
| `free-agent-data-store` | Storage layer, cache (kline binary, JSONL, checkpoint) |
| `free-agent-data-client` | HTTP clients (Tencent, Sina, EastMoney, Yahoo, Mootdx + CN/HK/US) |
| `free-agent-data` | DataFeed orchestration, market data aggregation, 18 adapters |
| `free-agent-strategy` | Quantitative scoring (BatchScoreEngine, FactorEngine, StrategyDef) |
| `free-agent-analyst` | LLM diagnosis engine: 7 role analysts, debates, DAG (39 nodes) |
| `free-agent-backtest` | Portfolio backtesting, trading strategies, weight calibration |
| `free-agent-app` | HTTP handlers + AgentApp.main() — umbrella module |
| `free-agent-cli` | Picocli CLI, 34 subcommands, pure JDK HttpClient |

**Dependency chain:** `model ←{store,client} ← data ← strategy` · `data ← analyst` · `data+strategy ← backtest` · `all ← app`

**Data layer:** 2 patterns — (a) legacy direct clients (own HTTP/TCP), (b) `SourceAdapter` SPI → `DataFeed` → parallel collect + failover chain + health-aware routing. 18 adapters registered in `DataModule` (`TickFlowKLineAdapter` commented out, needs API key; `FuyaoDataAdapter` removed — source 404). CN 日线唯一写入方 = 腾讯 qfq（`DataCollector`/`DataService`），**腾讯封禁时对无 QFQ 基准代码回退 Baidu raw/NONE**；周/月线 100% 由日线派生（单一真源 = 日线）。全部源限流：腾讯 400ms+熔断、Baidu 500ms、Mootdx 500ms、东财 1s，`ratelimit.*` 可配置。

**Diagnosis:** DAG from `stock-diagnosis.json` (39 nodes, mode-gated). 3 modes: light (21 nodes, no debate), medium (26, 2 debate rounds), full (39, 3 debate rounds + neutral debate + 2 risk rounds). 7 role analysts (`AnalystRegistry`) + `DebateBullBear` + `DebateNeutral` + `DebateRisk` + `CatalystHunter` + `Observer`.

**Config provider:** `AgentConfigLoader` → `ConfigBootstrap` cascade: sysprop → `FREEWAY_` sysprop → env → `FREEWAY_` env → `~/.free-agent/config.json`. All layers consume via `@Value`/injection.

## Conventions

- **Freeway IoC wiring:** `ModuleEx.bind(Binder)` — `b.bind(Iface.class).to(Impl.class)`, `b.contribute(Route.class).add(Route.get(...))`, `b.contribute(RuntimeHook.class).add(...)`. `@Inject` constructors, `.to(Xxx.class)` only (no lambdas).
- **Logging:** SLF4F → JUL (java.util.logging). Config file at `free-agent-app/src/main/resources/logging.properties`. Root INFO; `com.jujin.freeway`=WARNING; `com.jujin.agent`=INFO. DEBUG ↔ FINE.
- **Tests:** Real integration tests (live APIs, no mocks/stubs). Spread across modules: `free-agent-app` (`app/`, `profile/`), `free-agent-analyst`, `free-agent-backtest`, `free-agent-strategy`, `free-agent-data-client`, `free-agent-data-model`.
- **Stock identity:** `StockIdentity(code, name, market)` → `StockInfo` (Exchange, Board, area, industry, conceptTags). `TickerNormalizer` canonizes CN/US/HK codes.
- **Investor profiles:** 4 profiles (momentum/value/garp/quant). `InvestStyleProfile` hard-caps max position.
- **LLM clients:** `FastLlmClient` (analysts, 4K tokens), `DeepLlmClient` (plan, 8K), `ThinkingLlmClient` (PM final, 8K + reasoning). Configurable via `LLM_API_KEY` (fallback `DEEPSEEK_API_KEY`), `LLM_BASE_URL`, `LLM_FAST_MODEL`, `LLM_DEEP_MODEL`.
- **No secrets in code.** All API keys and URLs via env vars or `~/.free-agent/config.json`.
- **Frontend:** Vue 3 Composable API + TypeScript. 4 Pinia stores (market, diagnosis, ui, notification). 6 routed views (Home/Chat/Backtest/Batch/Sector/Settings, lazy-loaded). 6 components. Dev server proxies `/api` → `:8080`.

## Notes

<!-- Quick scratchpad — add ephemeral findings here without editing the rest. -->
