# Strategy Plugin

## Scope

Strategy plugins are trusted, startup-time extensions. A plugin owns strategy
construction and defaults; the backtest engine owns the clock, execution,
portfolio accounting and metrics.

The host never constructs concrete strategies: handlers, scheduler and
plugin hosts dispatch through `StrategyPluginRegistry` →
`StrategyProvider.create(...)` → `BacktestAssembly`. Built-in plugins live in the `free-harness-strategy`
module; third-party plugins ship their own jar with a `ModuleEx`.

## Public Contract

The common contract is:

```text
com.jujin.harness.backtest.StrategyPlugin
```

The plugin returns a fresh `BacktestAssembly` for every run:

```text
StrategyPlugin
  id()
  name()
  version()
  benchmarkCode()
  create(BacktestConfig, MarketDataAccess)
    -> BacktestAssembly(SignalProvider, BacktestPortfolio)
```

`ScoringProfile` is not part of the plugin contract. Plugin IDs are strings and
must be globally unique, for example `com.example.mean-reversion`.

## Package Layout

Every strategy stays in one package:

```text
com.example.freeagent.strategy.meanreversion
├── MeanReversionPlugin.java
├── MeanReversionStrategy.java
├── MeanReversionFactors.java
├── MeanReversionConfig.java
└── MeanReversionModule.java
```

Only the plugin entry and its Freeway module need to be public. Other classes
should be package-private where possible.

Built-in strategies live in the `free-harness-strategy` module and use:

```text
com.jujin.harness.strategy.momentum
├── MomentumPlugin.java          # StrategyPlugin + StrategyProvider
├── MomentumStrategy.java        # TradingStrategy + 能力位
├── MomentumParams.java          # 策略自包含参数 (factorWeights/factor/trade/timing)
└── MomentumTradeParams.java     # 交易参数 + pyramid()

com.jujin.harness.strategy.value
├── ValuePlugin.java
├── ValueStrategy.java
├── ValueParams.java
└── ValueTradeParams.java

com.jujin.harness.strategy.garp
├── GarpPlugin.java
├── GarpStrategy.java
├── GarpParams.java
└── GarpTradeParams.java

com.jujin.harness.strategy.adapter  # 评分/行情适配（策略无关共享层）
├── ScoringSignalProvider       # 评分信号源 (能力位驱动差异)
└── KLineMarketDataAccess       # 回测行情访问

com.jujin.harness.strategy.policy  # 策略接口与共享形状参数
├── TradingStrategy             # 策略接口 + 能力位默认值
├── ExitRule                    # 退出规则
└── FactorParams / TimingPolicy # 共享形状参数

com.jujin.harness.strategy.plugin
└── StrategyProvider            # 插件向宿主暴露的完整运行要素

com.jujin.harness.backtest.plugin
└── BacktestAssembly            # 回测装配二元组（provider + portfolio，
                                #  由 StrategyProvider.create 产出）

com.jujin.harness.strategy.BuiltinStrategyModule  # 经 b.contribute(StrategyPlugin.class) 注册三个插件
```

Each strategy is fully self-contained: its params record holds every default,
its plugin implements `StrategyProvider` (createStrategy / singleMaxPct /
cashBufferPct / contrarian / pyramid / createScoringProvider).
Behavior differences (BSE 排除 / 行业标准化 / 周K确认 / 逆击回补 / 门禁) are
declared as `TradingStrategy` 能力位 with default = 动量行为.

## Descriptor & Registry Dispatch

Built-in plugin IDs are canonical: `momentum` / `value` / `garp`. Aliases
(`trend`, `valuecontrarian`, `growth`) are normalized in the app layer via
`ScoringProfile.fromId(id).id()` before `StrategyPluginRegistry.require(canonical)`.

The host never `new`s concrete strategies and never switches over strategy
classes:

```text
App handler / Scheduler
  -> StrategyPluginRegistry.require(canonical)
  -> StrategyProvider (strategyId/benchmarkCode/createStrategy/singleMaxPct/
     cashBufferPct/contrarian/pyramid/createScoringProvider)
  -> descriptor.create(config, marketData)     # → BacktestAssembly
```

Momentum-only exploration toggles (`trailingStop`, `reentryConfirmDays`,
`bearExitConfirmDays`) are applied via `instanceof MomentumStrategy` type
narrowing in the handler — the single accepted concrete-class dependency.

(权重校准已移除: 评分唯一入口 `ScoringProfile.score(StockFactors)`, 因子权重编码
投资哲学, 不做外部校准。)

## Freeway Contribution

The plugin module contributes the implementation class. Do not manually create
plugin objects in the module.

```java
public final class MeanReversionModule implements ModuleEx {
    @Override
    public void bind(Binder b) {
        b.contribute(StrategyPlugin.class).add(MeanReversionPlugin.class);
    }
}
```

The host binds `StrategyPluginRegistry`, which receives the contributed
`List<StrategyPlugin>` and rejects blank or duplicate IDs.

External plugin jars must expose their `ModuleEx` through the normal Freeway
module discovery mechanism or be installed by the host plugin module before
the container starts. Runtime hot loading is not supported.

## Dependencies

Plugins may use public classes from the existing host modules as `provided`
dependencies:

```text
free-harness-backtest
free-harness-strategy
free-harness-market
freeway-ioc
slf4j-api
```

Built-in plugins live in the `free-harness-strategy` module, which depends on the
same host modules plus `freeway-commons`.

The plugin must not package these host classes. Private third-party libraries
may be shaded, but host classes must remain supplied by the application.

Do not depend on `free-harness-app`, `free-harness-diagnosis`, frontend code,
or internal database/client implementation packages.

## Rules

- Use a namespaced, globally unique plugin ID (built-ins: `momentum`/`value`/`garp`).
- Return a fresh run-scoped `BacktestAssembly` from every `create` call.
- Do not keep portfolio or run state in static fields.
- Use the supplied `asOf` date for historical data; do not use `LocalDate.now()` in replay.
- Do not make network calls during a backtest.
- Do not modify `BacktestPortfolio` state directly from the plugin.
- Put default parameters and parameter validation inside the plugin package
  (per-strategy params record; no shared parameter monolith).
- Keep plugin construction deterministic for the same data, config and seed.
- `ScoringProfile` stays out of the plugin contract (strategies may hold it
  privately for scoring); canonical ids route through `fromId` in the app layer.
- Keep plugin construction deterministic for the same data, config and seed.
- Add tests for descriptor metadata, duplicate ID rejection, point-in-time data and order output.
