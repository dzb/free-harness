# 策略与回测体系设计

> 现行策略与回测体系架构（四策略插件化（momentum/garp/value/aigu）+ 权重标定）

## 架构总览

模块拓扑、路由与存储由 [AGENTS.md](../AGENTS.md) 维护，此处只保留与本体系相关的边界：

- `free-harness-strategy`：评分引擎、因子定义、内置策略插件（momentum / value / garp / aigu，各自自包含参数），以及策略无关的回测适配层（`ScoringSignalProvider` / `TradingStrategy` / `ExitRule` / `KLineMarketDataAccess`）。
- `free-harness-backtest`：纯基座——回测时钟、撮合、组合账户、指标，零策略知识；策略经 `StrategyPlugin` 注入。
- 依赖方向：`data ← backtest`、`data ← strategy`、`data + backtest ← strategy`、`all ← app`。

---

## 回测引擎

### 核心抽象

```java
BacktestEngine.runPipelined(...)（批量管线口径；run 已移除）
```

四个输入职责分离：
- `BacktestConfig` — 时空边界 + 费率
- `SignalProvider` — 每日决策（评分驱动 或 LLM驱动）
- `MarketDataAccess` — 市场数据（价格、停牌、择时）
- `BacktestPortfolio` — 订单执行、T+1、涨跌停、每日估值

### 信号源接口

```java
interface SignalProvider {
    List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                         List<Position> holdings, double availableCash);
}
```

两种实现：
- `ScoringSignalProvider` — 全市场评分 → TradingStrategy 决策
- `DiagnosisSignalProvider` (将来) — LLM诊断信号，复用同一个 BacktestEngine

### 交易策略接口

```java
interface TradingStrategy {
    ScoringProfile definition();
    List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                         List<Position> holdings, double cash,
                         List<StockScore> todayRanked);
}
```

---

## 交易策略

### 动量策略 (MomentumStrategy)

核心：趋势在→持有，趋势破→走。无固定持仓期限。

| 维度 | 规则 |
|------|------|
| **入场** | 动量分 ≥ 50，按排名买入 |
| **出场** | 止损 -10% / 止盈 +25% / 信号反转(动量分<30) / 排名坠落(>200) |
| **择时** | 0/1/3/5 档（熊市全撤） |
| **凯利** | 从校准表查分数段 Kelly 值，<0.05 不进 |
| **板块** | 市场平均板块热度 → 动量补正 [-3, +5] |
| **topN** | 5 |

### 价值策略 (ValueStrategy)

核心：等价值回归，越跌越买，每天最多进1只。

| 维度 | 规则 |
|------|------|
| **入场** | valueScore ≥ 55 AND fundamentalScore ≥ 40 |
| **出场** | 止盈 +50% / 基本面恶化(fundamentalScore < 40) |
| **加仓** | 浮亏 -10% AND valueScore ≥ 65 → 加仓 50% |
| **择时** | 0/1/3/5 档 |
| **入场模式** | SCALING（小仓位试探） |
| **topN** | 5 |

### GARP 策略 (GarpStrategy)

核心：成长+估值双优，永不空仓。

| 维度 | 规则 |
|------|------|
| **入场** | garpScore ≥ 45（含 PEG boost） |
| **出场** | 止盈 +30% / 持仓 > 120天 / 评分 < 40 |
| **换股** | 每 30 天审视，评分差 > 15 才换 |
| **择时** | 1/2/3/5 档（永不空仓，保留1只底仓） |
| **因子** | PEG / 营收增速 / 盈利增速 |
| **topN** | 5 |

### AIGU 策略 (AiguStrategy)

核心：形态 + 理论双重确认的择时型策略。判定标准不在本文展开——语义见
`docs/aigu-theory-standard.md`，形态阈值与参数定稿见 `docs/aigu-pattern-standard.md`；
参数实现为 `AiguTradeParams`，插件入口 `AiguPlugin`。
评分与判定同源：`FactorEngine` 的 `CHIP_PROFIT` / `OVERHEAD_PRESSURE` 直接复用
`AiguPrimitives`（获利盘 P / 近距离上方套牢压力），见 `docs/aigu-framework.md` §11。

---

## 因子体系

### 四维基础分 (0-100)

| 因子 | 来源 | 说明 |
|------|------|------|
| **技术** (tech) | KLineStore → TechnicalSummary | MA排列、MACD、RSI、布林、量价 |
| **基本面** (fund) | FundamentalsCache | ROE、净利、营收 |
| **情绪** (sent) | NewsCache | 新闻量+正负面比例 |
| **流动性** (flow) | K线成交量 | 换手率代理（ScoreUtils.scoreLiquidity） |

### 风格权重 (ScoringProfile)

| 策略 | 技术 | 基本面 | 情绪 | 流动性 | 基准 |
|------|:---:|:---:|:---:|:---:|------|
| **动量** | 0.28 | 0.20 | 0.32 | 0.20 | 000905 |
| **价值** | 0.10 | 0.60 | 0.10 | 0.20 | 000905 |
| **GARP** | 0.30 | 0.40 | 0.15 | 0.15 | 000906 |

### 增强因子

| 因子 | 类型 | 说明 |
|------|------|------|
| **择时** | 仓位控制 | 基于基准趋势/波动率/回撤/成交量 → 0/1/3/5 档仓位 |
| **PEG** | GARP专属 | price ÷ EPS ÷ 盈利增速 → 估值合理性 |
| **盈利增速** | GARP专属 | YoY net profit growth rate |
| **营收增速** | GARP专属 | YoY revenue growth rate |
| **凯利** | 动量专属 | 分数段 Kelly fraction → 仓位权重 + 入场过滤 |

### 择时评分 (TimingScoreUtil)

0-100 分, 50 为中性:

```
趋势方向 (±40): MA20/MA10/MA60 排列
波动率   (±25): 20日年化波动率 → 低波加分、高波扣分
回撤深度 (±25): 距 60 日高点回撤 → 浅回撤加分、深回撤减分
成交量   (±10): 今日量 vs 20日均量 → 放量加分、缩量扣分
```

---

## 权重校准 (已移除 2026-08)

4 维复合权重校准路径（`WeightCalibrator` / `StrategyWeights` / `ScoringProfile.Override` / `fa cal` / `fa weights` / `/api/batch/calibrate`）已移除：

- 评分唯一入口是 `ScoringProfile.score(StockFactors)`（因子级带符号权重），因子权重编码投资哲学，不做外部校准。
- 校准旧路径只调 4 维复合权重、产生第二条排名口径，与策略自身门禁脱节，且本地零使用（无持久化权重文件、前端无入口）。

---

## 关键数据修正

### 基本面出版延迟

`FundamentalsCache.query(code, asOf, publishLagDays)` — 季报须 `reportDate + 90天 ≤ asOf` 才视为已公布。修正了未来信息泄露。

### K线范围读取

`KLineStore.query()` 改为 FileChannel + 二分搜索，只读所需字节范围（单日查询 ~108 字节 vs 以前全文件 ~280KB）。

### 进程级 K 线缓存

`static ConcurrentHashMap` — 并行校准期间所有线程共享同一份 K 线数据，避免 OOM。

---

## CLI

| 命令 | 说明 |
|------|------|
| `fa b --strategy momentum --from 2025-10 --to 2026-07 --topN 5` | 策略回测 |
| `fa b --latest` | 查看最近结果 |
