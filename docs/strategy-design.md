# 策略与回测体系设计

> 版本: v0.0.10 | 日期: 2026-07-11

## 架构总览

### 五模块拆分

```
data (11.6K行) ← strategy (1.9K行) ← backtest (2.4K行)
data ← analyst (7.2K行)
全部 ← backend (5.6K行, 伞模块)
```

| 模块 | 职责 | 关键类型 |
|------|------|----------|
| **data** | 行情接入、存储、模型 | KlineStore, DataFeed, FundamentalsCache, 18 adapters |
| **strategy** | 评分引擎、荐股、因子定义 | BatchScoreEngine, StrategyDef, ScoreUtils, TimingScoreUtil, GrowthScoreUtil |
| **analyst** | LLM诊股 | AnalyseGraph, 7 analysts, 5 debate, DiagnosisMemory |
| **backtest** | 回测引擎、交易策略、校准 | BacktestEngine, PortfolioManager, 3 TradingStrategies, WeightCalibrator |
| **backend** | HTTP handler、chat、profile、app | AnalysisModule, handlers, AgentApp |

### 依赖方向

```
data ← strategy (评分用数据层)
data ← analyst (诊股用数据层)
data + strategy ← backtest (回测用评分引擎)
data + strategy + analyst + backtest ← backend (IoC组装)
```

---

## 回测引擎

### 核心抽象

```java
BacktestEngine.run(BacktestConfig, SignalProvider, MarketDataAccess, PortfolioManager)
```

四个输入职责分离：
- `BacktestConfig` — 时空边界 + 费率
- `SignalProvider` — 每日决策（评分驱动 或 LLM驱动）
- `MarketDataAccess` — 市场数据（价格、停牌、择时）
- `PortfolioManager` — 订单执行、T+1、涨跌停、每日估值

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
    StrategyDef definition();
    List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                         List<Position> holdings, double cash,
                         List<StockScore> todayRanked);
}
```

---

## 三种交易策略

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

---

## 因子体系

### 四维基础分 (0-100)

| 因子 | 来源 | 说明 |
|------|------|------|
| **技术** (tech) | KlineStore → TechnicalSummary | MA排列、MACD、RSI、布林、量价 |
| **基本面** (fund) | FundamentalsCache | ROE、净利、营收 |
| **情绪** (sent) | NewsCache | 新闻量+正负面比例 |
| **流动性** (flow) | K线成交量 | 换手率代理（ScoreUtils.scoreLiquidity） |

### 风格权重 (StrategyDef)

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

## 权重校准

### 闭环流程

```
POST /api/batch/calibrate
  → WeightCalibrator.calibrate()
    → Phase 1: 训练集 权重×阈值 网格搜索 (并行)
    → Phase 2: 测试集 topK 验证
    → Phase 3: 过拟合检测 (训练夏普/测试夏普 差 >30% → 警告)
    → Phase 4: 通过验证的 → StrategyWeights.save() → 即刻生效
```

### 复合校准评分

```
CalibrationScorer.score = sharpe×0.4 + sortino×0.2 + calmar×0.2 + (超额收益/回撤)×0.2

硬淘汰: maxDrawdown > 30% 或 winRate < 35%
```

### 权重存储

```
~/.freeway-agent/diagnosis/calibration/weights/{strategy}.json
```

`StrategyDef.effectiveWeights()` 优先读校准权重，无则用内置默认。

---

## 关键数据修正

### 基本面出版延迟

`FundamentalsCache.query(code, asOf, publishLagDays)` — 季报须 `reportDate + 90天 ≤ asOf` 才视为已公布。修正了未来信息泄露。

### K线范围读取

`KlineStore.query()` 改为 FileChannel + 二分搜索，只读所需字节范围（单日查询 ~108 字节 vs 以前全文件 ~280KB）。

### 进程级 K 线缓存

`static ConcurrentHashMap` — 并行校准期间所有线程共享同一份 K 线数据，避免 OOM。

---

## CLI

| 命令 | 说明 |
|------|------|
| `fa b --strategy momentum --from 2025-10 --to 2026-07 --topN 5` | 策略回测 |
| `fa b --latest` | 查看最近结果 |
| `fa cal --strategy value --steps 2` | 权重校准 |
| `fa weights` | 查看当前权重 |
| `fa weights --reset momentum` | 重置权重 |
