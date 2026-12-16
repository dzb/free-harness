# Strategy Plugin

## Scope

Strategy plugins are trusted, startup-time extensions. A plugin owns strategy
construction and defaults; the backtest engine owns the clock, execution,
portfolio accounting and metrics.

The host never constructs concrete strategies: handlers, scheduler and plugin
hosts dispatch through `StrategyPluginRegistry` → `StrategyProvider` →
`BacktestAssembly`. Built-in plugins live in `free-harness-strategy`; third-party
plugins ship their own jar with a `ModuleEx`.

## Public contract

```text
com.jujin.harness.backtest.StrategyPlugin
  id() / name() / version() / benchmarkCode()
  create(BacktestConfig, MarketDataAccess) -> BacktestAssembly
```

`StrategyProvider` extends it and adds the host-facing pieces:

```text
StrategyProvider
  createStrategy() -> TradingStrategy
  singleMaxPct() / cashBufferPct() / contrarian()
  pyramid() -> BacktestPortfolio.PyramidParams
  createScoringProvider(TradingStrategy) -> ScoringSignalProvider
```

The plugin returns a **fresh run-scoped** `BacktestAssembly` for every `create`.
`ScoringProfile` is not part of the plugin contract.

## Built-in plugins

| id | package |
|---|---|
| `momentum` | `strategy.momentum` |
| `value` | `strategy.value` |
| `garp` | `strategy.garp` |
| `aigu` | `strategy.aigu`（`AiguPolicy.production`） |
| `aigu2` | `strategy.aigu2`（`AiguPolicy.research`） |

`aigu` / `aigu2` share `AiguEngine`; presets live in `AiguPolicy`, not in two
strategy implementations. `AiguStrategy` / `Aigu2Strategy` are deprecated
adapters kept for compatibility.

## Registry dispatch

Built-in plugin IDs are canonical. Aliases (`trend` / `valuecontrarian` /
`growth` / `艾古` …) are normalized by the app layer before lookup:

```text
requested id
  -> exact plugin id hit? use it
  -> else ScoringProfile.find(requested) -> profile.id()
  -> StrategyPluginRegistry.require(canonical)
  -> StrategyProvider.createStrategy / createScoringProvider ...
```

Unknown ids fail fast; there is **no silent fallback to `value`** and no
`ScoringProfile.fromId` bypass in the registry.

## Package layout

```text
com.example.freeagent.strategy.meanreversion
├── MeanReversionPlugin.java       # StrategyPlugin / StrategyProvider
├── MeanReversionStrategy.java     # TradingStrategy
├── MeanReversionParams.java
└── MeanReversionModule.java       # ModuleEx

com.jujin.harness.strategy.adapter
├── ScoringSignalProvider
└── KLineMarketDataAccess

com.jujin.harness.strategy.policy
├── TradingStrategy
├── ExitRule
└── TimingPolicy
```

## Freeway contribution

```java
public final class MeanReversionModule implements ModuleEx {
    @Override public void bind(Binder b) {
        b.contribute(StrategyPlugin.class).add(MeanReversionPlugin.class);
    }
}
```

Built-ins register through `BuiltinStrategyModule`; plugin ids must be globally
unique. Runtime hot loading is not supported.

## Dependencies

Plugins may use public host classes from:

```text
free-harness-backtest
free-harness-strategy
free-harness-market
freeway-ioc
slf4j-api
```

Do not package host classes, and do not depend on `free-harness-app`,
`free-harness-diagnosis`, frontend code, or internal DB/client packages.

## Rules

- Use a globally unique id (built-ins: `momentum` / `value` / `garp` / `aigu` / `aigu2`).
- Return a fresh run-scoped `BacktestAssembly`; no static portfolio/run state.
- Use supplied `asOf` for historical data; never `LocalDate.now()` in replay.
- No network calls during a backtest.
- Do not mutate `BacktestPortfolio` directly from a plugin.
- Keep defaults/validation in the plugin package.
- Keep construction deterministic for the same data/config/seed.
- Add tests for metadata, duplicate-id rejection, point-in-time data and orders.

## StrategySpec（E6）

可用 `POST /api/strategies` 保存“baseStrategy + 可选自定义画像/参数 + strategyParams + tags”的
策略规格（存储 `dataRoot/strategies/{id}.json`，0600）；单策略回测/工具 `submit_backtest` 以
`strategySpecId` 引用并 pin 提交时配置（未知/冲突覆盖 400）。baseStrategy 仍委托本文件描述的
策略插件执行，不复制/执行任意策略逻辑。详见 `docs/strategy-spec.md`。
