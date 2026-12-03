# 回测因子面板性能（2026-12-03）

> 目标：让 2022–2024 全窗口组合级 OOS 可执行，而不是每天花 ~82s 重建面板。

## 问题

单策略回测的 `ScoringSignalProvider` 逐日调用 `BatchFactorPipeline.ensurePanel(asOf)`：

- 每个评分日重新 `batchQuery` 400 天全市场 K 线；
- `buildPanel` 对每只股票、每个日期单独 `fin_data.queryHistory`（~5k 次/日）；
- 实测约 **82s/日**，544 个交易日 > 12h，OOS 基本不可跑。

## 改造

1. **回测前预热**：`BacktestRunService` 调用
   `ScoringSignalProvider.warmPanels(start,end)`；按策略 `scoreRefreshInterval` 收集评分日
   （`heldDailyScoring=true` 时逐日），走 `BatchFactorPipeline.ensurePanels` 的**滚动 K 线窗口**。
2. **基本面一次装入内存**：`FundamentalsStore.loadAllRows()` + `BatchFactorPipeline` 按
   asOf/lag 内存过滤，替换每股票每日一次 SQL；口径与 `HISTORY_SQL` 一致。
3. **回看窗口 500→460 天**：2022-10 起点回看 500 天会早于复权因子表首日（2021-05-31），
   单股 QFQ 查询抛异常，整轮 409。460 天仍远大于 200 日均线/框架所需。
4. **单股复权容错**：部分股票因子表晚于 K 线起点；`AiguEngine`/`KLineMarketDataAccess`
   跳过该股并 WARN，不再让一个数据缺口终止整轮回测。

## 实测

| 指标 | 改造前 | 改造后 |
|---|---:|---:|
| 单日 panel build | ~82s | **~0.5s** |
| 544 评分日预热 | >12h 估算 | **~14min**（514 新建） |
| 2025Q1 aigu 回测 | ~237s/冷 | **38s**（面板命中） |
| 2022-10–2024-12 aigu | 不可跑 | **~10min 级** |

## OOS 结果（2022-10-01 → 2024-12-31）

| 策略 | 收益 | 最大回撤 | Sharpe | 成交 |
|---|---:|---:|---:|---:|
| aigu | **-2.31%** | 2.57% | -2.26 | 26 |
| aigu2 | **-2.31%** | 2.57% | -2.26 | 26 |

与 `docs/aigu-framework.md` §9.2.5 的历史记录完全一致；aigu 与 aigu2 仅订单文案前缀不同。

## heldDailyScoring：544 → 109 个评分日

`AiguPlugin` / `Aigu2Plugin` 明确声明 `withHeldDailyScoring(false)`（形态出场用周度缓存分），
但 `BacktestRunService` 旧默认对非价值策略强制 `heldDailyScoring=1`，覆盖了插件配置。

改为 **aigu/aigu2 默认尊重插件的 false**，显式传 `heldDailyScoring=1` 仍可覆盖：

| 指标 | 每日重评 | 周度缓存分 |
|---|---:|---:|
| 评分日（544 交易日） | 544 | **109** |
| 面板 warm 命中 | 106s | **13s** |
| 2025Q1 aigu | 38s | **28s** |
| 2022-10–2024-12 aigu OOS | — | **169s** |
| 2022-10–2024-12 aigu2 OOS | — | **237s** |

**行为对照**：Q1 与 2022–2024 OOS 的 metrics/orders/positions 均与旧默认**逐字段一致**
（aigu OOS -2.31% / 2.57% DD / 26 笔；aigu2 相同）。因此这是纯性能优化，不需要改策略。

## 数据 caveat

- 部分股票复权因子表存在起点晚于 K 线的情况（例如 K 线 2023、因子从 2024-01-15 开始）；
  当前回测会跳过这类股票并 WARN，结果可能低估/偏差，需补覆盖账本。
- `factor_daily` 最早 2021-05-31；更早窗口（2019–2021）需要先补复权因子，否则同样会缺股。
