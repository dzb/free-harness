# 组合因子暴露与归因（当前评分敞口）

> `GET /api/portfolio/factor-exposure?account=default`（AdminAuth 同组合路由）
> schema `portfolio-factor-attribution-v1`。

## 做什么

对账户当前持仓逐只取 `BatchScoreEngine.scoreStock`（同一账户 investStyle 对应评分
profile），以**当前持仓市值 / 组合总资产（含现金）**为权重，汇总：

- `dimensionExposure`：technical / fundamental / sentiment / flow / valuation / value /
  momentum / garp / aigu / entryTiming 的加权平均（只在已评分持仓权重上归一）
- `factorAttribution`：当前 profile 的因子贡献点 `factorContributions` 的加权平均，
  按绝对值从大到小排列；`compositeScore` 同为已评分持仓上的加权平均
- `coverage`：当前 profile 覆盖率的加权平均
- `positions[]`：每只持仓的 shares / marketValue / weight / priceSource / scored
- `cashWeight` / `investedWeight` / `scoredWeight` / `unscoredWeight` / `totalValue`
- 无已评分持仓时 `compositeScore` / `coverage` 为 null（不伪造 0 分）；`flags` 加 `no-scored-holdings`
- `flags`：`no-holdings`、`no-scored-holdings`、`holding-without-score:<code>`、`market-value-at-cost:<code>` 等
- `caveats` + 固定的 `method=current_score_exposure_weighted_by_market_value`

## 明确不是什么

- **不是 PnL / 收益归因**：没有用历史收益、持仓成本、交易流水来分解已实现/未实现盈亏。
- 不是历史 PIT 暴露：用当前评分和当前市值重算，只描述**此刻**的组合因子敞口。
- 缺失/评分失败的持仓不会被捏造成 0 分，权重留在 `unscoredWeight` 并写 flag。
- 账户 investStyle 到 ScoringProfile 的映射：`quant → aigu`，`trend → momentum`，
  `growth → garp`，其余默认 value（与诊断证据包的风格映射同一函数）。

## 数据依赖

- `BatchScoreEngine` 属于 BacktestModule；PortfolioModule 在最小组合里可能没有它，
  provider 会把评分器置空，接口仍启动并返回全量 `unscoredWeight` / flags，而不是启动失败。
- `AccountTradingService.state` 新增 `Holding.marketValue` 与 `priceSource`（quote/cost）：有行情用 quote，
  无行情回落成本价并写 `market-value-at-cost:<code>` flag；旧四参构造仍兼容。
