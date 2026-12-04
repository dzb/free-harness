# 策略与回测体系设计

> 现行架构（2026-12）：五个内置策略插件（momentum / value / garp / aigu / aigu2）+
> 策略无关回测基座 + 因子面板/信号研究工具。历史标定记录见 `docs/aigu-*.md`。

## 模块边界

- `free-harness-strategy`：评分（`FactorEngine` / `ScoringProfile` / `BatchScoreEngine` / `BatchFactorPipeline`）、
  内置策略插件、策略无关运行层（`ScoringSignalProvider` / `TradingStrategy` / `ExitRule` /
  `KLineMarketDataAccess` / `AiguEngine`）。
- `free-harness-backtest`：回测时钟、撮合、组合账户、指标、`StrategyPlugin` 宿主；零策略实现。
- 依赖方向：`market ← backtest`、`market ← strategy`、`market + backtest ← strategy`、`all ← app`。

## 回测引擎

```java
BacktestEngine.runPipelined(BacktestConfig, SignalProvider, MarketDataAccess,
                            BacktestPortfolio, EventBus)
```

四个输入职责分离：

- `BacktestConfig`：区间、初始资金、费率、基准。
- `SignalProvider`：每日决策；`ScoringSignalProvider` 是评分驱动实现。
- `MarketDataAccess`：价格、停牌、基准、择时快照；`KLineMarketDataAccess` 默认实现。
- `BacktestPortfolio`：订单执行、T+1、涨跌停、仓位/现金、每日估值。

### 策略接口（当前形状）

```java
interface TradingStrategy {
    String strategyId();
    double score(StockFactors factors);
    List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                         List<Position> holdings, double cash,
                         List<StockScore> ranked);
    // 能力位默认值：excludeBse / gatesPass / scoreRefreshInterval / publishLagDays ...
}
```

不再存在 `ScoringProfile definition()`。策略 id 同时是评分 profile 的映射键；未知 id fail-fast。

## 五个内置插件

| 插件 id | 角色 | 入口 |
|---|---|---|
| `momentum` | 趋势/动量 | `MomentumPlugin` |
| `value` | 价值/质量 | `ValuePlugin` |
| `garp` | 成长+估值 | `GarpPlugin` |
| `aigu` | 艾古形态（生产 preset） | `AiguPlugin` → `AiguEngine(AiguPolicy.production)` |
| `aigu2` | 艾古研究 preset | `Aigu2Plugin` → `AiguEngine(AiguPolicy.research)` |

`aigu` / `aigu2` **同一个决策引擎**，差异收敛在 `AiguPolicy`：

- 扫描方式（aigu 两遍 / aigu2 单遍）
- 候选排序（`aiguScore` / `compositeFor("aigu")`）
- 出场（动量反转、连亏暂停、分段止盈、时间止损、否决离场）
- 弱市/phase2、regime0 风控、回撤风险预算
- 旧 `aigu.*` / `aigu2.*` 配置键保持生效

`AiguStrategy` / `Aigu2Strategy` 只是 `@Deprecated` 兼容适配器，不再维护第二套决策逻辑。
规则/基元/过滤仍由 `AiguFramework` 单源提供；理论见 `docs/aigu-framework.md`。

## 评分与因子

- `StockFactors`：标准化后的因子集合（动量、估值、质量、情绪、流动性、AIGU 基元等）。
- `ScoringProfile`：`MOMENTUM` / `VALUE` / `GARP` / `AIGU`，只做因子加权，不承载策略行为。
- `BatchFactorPipeline`：批量 K 线 + 基本面 → 稳定因子面板（`outputs/factor-panel/...`）；
  回测前 `ScoringSignalProvider.warmPanels()` 预热，单日 panel build 约 0.5s。
- `FactorPanel` 是 point-in-time 的 `(date, code)` 快照；面板只含稳定因子，瞬时因子在评分时现算。
- 基本面读取按 `publish_date`/lag 做保守可见性；`fin_data` 从 2019-12 起。

## 回测口径

- CN 日线：raw + 复权因子，读取侧显式 QFQ；周/月线由日线派生。
- 次日开盘成交、T+1、涨跌停/停牌约束由 `BacktestPortfolio` 处理。
- 基准用 `IndexKLineStore`（`SH000906` 等），**不要用 `kline_daily` 里的同名个股**。
- 回看窗口 460 天；复权因子覆盖缺口时逐股跳过并 WARN，不终止整轮。
- 2022-10–2024-12 OOS：aigu/aigu2 均 -2.31% / 2.57% DD / 26 笔；
  面板性能与数据 caveat 见 `docs/backtest-panel-performance.md`。

## 研究工具（不进插件注册表）

| 工具 | 用途 |
|---|---|
| `scripts/ablation_runner.py` | policy 变体回测，重启 app、保存 metrics/orders |
| `scripts/compare_backtests.py` | 订单级等价对比 |
| `scripts/walk_forward.py` | 固定配置滚动 OOS |
| `scripts/factor_ic_study.py` | 因子 rank IC/ICIR |
| `scripts/factor_neutral_ic.py` | 行业/市值中性 IC |
| `scripts/factor_portfolio_study.py` | 因子 top-N / 行业中性 / MA200 过滤组合 |
| `AiguSignalStudy` | 触发样本 forward 5/10/20 研究 |

## 约束

- 策略插件不直接 `new` 组合/行情实现；宿主只经 `StrategyPluginRegistry` 取 `StrategyProvider`。
- 插件 id 精确优先；别名仅经 app 层 `canonicalStrategyId` 解析，未知 id fail-fast。
- 回测禁止网络/未来数据；所有研究结论必须经过滚动 OOS 或前瞻验证。
- 研究结果不自动晋级默认参数；默认变更需单独 PR + 等价/回测证据。
