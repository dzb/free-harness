# 回测框架设计方案

## 问题

当前 `StrategyBacktestService.run()` 将所有逻辑搅在一起：评分、选股、定频调仓、等权买卖、NAV 记账——全在一个 770 行的方法里。三种策略（价值/动量/GARP）只在评分权重上有差异，交易逻辑完全相同（每 N 天等权调仓），无法表达不同投资风格的持仓周期、入场条件、止损止盈等核心差异。

## 目标

1. **评分层和交易层分离**：评分每天运行产出全量排名，交易策略按自身逻辑决定何时买卖
2. **三种风格各有合理持仓周期**：动量 5-30 天、GARP 30-120 天、价值 120+ 天
3. **统一回测引擎**：不关心信号来源是评分驱动还是 LLM 诊断驱动
4. **权重可通过回测校准**：参数网格搜索 → 最优权重反馈到 `StrategyDef`

## 架构：四层分离

```
┌──────────────────────────────────────────┐
│ Layer 1: 评分层 (freeway-agent-strategy) │
│ BatchScoreEngine + StockScore + StrategyDef │
│ 每天运行，产出全量排名                      │
└──────────────────┬───────────────────────┘
                   │
┌──────────────────┴───────────────────────┐
│ Layer 2: 信号层 (freeway-agent-backtest)  │
│ SignalProvider → TradingStrategy          │
│ 分析市场+持仓 → 输出买卖指令              │
└──────────────────┬───────────────────────┘
                   │
┌──────────────────┴───────────────────────┐
│ Layer 3: 组合管理层 (freeway-agent-backtest) │
│ PortfolioManager + Position              │
│ 订单执行/T+1验证/停牌检查/费用扣除        │
└──────────────────┬───────────────────────┘
                   │
┌──────────────────┴───────────────────────┐
│ Layer 4: 回测引擎 + 校准 (freeway-agent-backtest) │
│ BacktestEngine + WeightCalibrator        │
│ 时空推进 + 每日记账 + 绩效统计            │
└──────────────────────────────────────────┘
```

### 依赖链

```
data ← strategy ← backtest ←┐
data ← analyst ──────────────┤
                              ├── backend (IoC 组装)
```

`freeway-agent-analyst` 将来提供 `DiagnosisSignalProvider`，同样实现 `SignalProvider` 接口，复用一个 `BacktestEngine`。

---

## 核心接口

### BacktestEngine — 唯一入口

```java
class BacktestEngine {
    BacktestResult run(BacktestConfig config, SignalProvider provider,
                       MarketDataAccess market, PortfolioManager portfolio);
}
```

### BacktestConfig — 时空边界 + 费用

```java
record BacktestConfig(
    LocalDate startDate,
    LocalDate endDate,
    double   initialCapital,      // 默认 1.0
    double   stampTax,            // CN 0.001
    double   commission,          // 0.00025
    double   slippage,            // 0.001
    String   benchmarkCode        // 默认 000905
) {}
```

### SignalProvider — 每日决策

```java
interface SignalProvider {
    DailyDecisions evaluate(
        LocalDate       date,
        MarketSnapshot  snapshot,       // 当日市场全貌
        List<Position>  holdings,       // 当前持仓（不可变快照）
        double          availableCash
    );
}

record DailyDecisions(
    List<EnterOrder>  enters,
    List<ExitOrder>   exits,
    List<AdjustOrder> adjusts
) {}
```

- `EnterOrder(code, mode, shares, price, reason)` — mode: FULL/HALF/QUARTER/SCALING
- `ExitOrder(code, reason, detail)` — reason: STOP_LOSS/TAKE_PROFIT/TIME_STOP/SIGNAL_REVERSAL
- `AdjustOrder(code, type, delta, reason)` — type: ADD/REDUCE

### MarketDataAccess — 数据获取

```java
interface MarketDataAccess {
    MarketSnapshot snapshot(LocalDate date, Market market);
    OptionalDouble closingPrice(String code, Market market, LocalDate date);
    OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int maxLookback);
}

record MarketSnapshot(
    LocalDate             date,
    Market                market,
    Map<String, Double>   prices,                 // code → 收盘价
    Map<String, Double>   sectorHeat,              // 板块 → 热度
    Map<String, Boolean>  suspensions,             // code → 是否停牌
    double                benchmarkChange,
    double                benchmarkVolatility20d
) {}
```

默认实现：`KlineMarketDataAccess(KlineStore, SectorHeatService, TradingCalendar)`。

### TradingStrategy — 交易策略接口

```java
interface TradingStrategy {
    StrategyDef definition();  // 返回关联的策略参数

    DailyDecisions evaluate(
        LocalDate       date,
        MarketSnapshot  snapshot,
        List<Position>  holdings,
        double          availableCash,
        List<StockScore> todayRanked   // 评分层产出
    );
}
```

### PortfolioManager — 组合状态机

```java
class PortfolioManager {
    void apply(List<EnterOrder> enters, List<ExitOrder> exits,
               List<AdjustOrder> adjusts, MarketSnapshot snapshot,
               BacktestConfig config);

    void revalue(MarketSnapshot snapshot);

    double nav();
    double availableCash();
    List<Position> positions();
    List<Order> executedToday();
}
```

### Position — 持仓模型

```java
class Position {
    String code;
    String name;
    String strategyId;          // 关联的策略
    double shares;
    double avgCost;
    double currentPrice;
    LocalDate entryDate;
    LocalDate availableDate;    // T+1 限制
    boolean isSuspended;

    int holdingDays(LocalDate now);
    double pnl();
    double returnPct();
}
```

---

## 三种交易策略

### 动量型 — 积极换股

| 维度 | 规则 |
|------|------|
| 持仓周期 | 5-30 天 |
| topN | 5-10 |
| 入场 | 动量分 > 70 且技术面 > 55 |
| 出场 | 持仓 > 30 天 / 止损 -8% / 跌出 Top 20 |
| 换股 | 排名下降 > 10 且有更高分替代 |
| 加仓 | 无 |

### GARP 型 — 月度审视

| 维度 | 规则 |
|------|------|
| 持仓周期 | 30-120 天 |
| topN | 10-20 |
| 入场 | GARP 分 > 65 |
| 出场 | 止盈 +30% / PEG 恶化 / 持仓 > 120 天 |
| 换股 | 每 30 天检查一次，评分差 > 15 才换 |
| 加仓 | 无 |

### 价值型 — 低频逆向

| 维度 | 规则 |
|------|------|
| 持仓周期 | 120+ 天 |
| topN | 15-25 |
| 入场 | 价值分 > 60 且基本面 > 55，每日最多进 1 只 |
| 出场 | 止盈 +50% / 基本面评分散落至 < 40 |
| 换股 | 无（只在出场后补新） |
| 加仓 | 浮亏 -10% 但评分仍 > 65 → 加仓 50% |

---

## 权重校准

```java
class WeightCalibrator {
    CalibrationResult calibrate(
        StrategyDef baseDef,                    // 基准策略定义
        List<double[]> weightCandidates,        // 候选权重列表
        BacktestConfig config,
        BacktestEngine  engine
    );
}

record CalibrationResult(
    double[] bestWeights,
    double   bestSharpe,
    double   bestTotalReturn,
    double   bestMaxDrawdown,
    List<Map<String, Object>> allResults  // 所有候选的对比
) {}
```

校准流程：对每组权重 × 策略跑回测 → 选夏普最高且回撤可控的。

---

## 引擎主循环

```java
BacktestResult run(BacktestConfig config, SignalProvider provider,
                   MarketDataAccess market, PortfolioManager portfolio) {

    var records = new ArrayList<DailyRecord>();
    double benchmarkNav = 1.0;

    for (LocalDate d = config.startDate();
         !d.isAfter(config.endDate());
         d = nextTradingDay(d)) {

        var snapshot = market.snapshot(d, Market.CN);
        var decisions = provider.evaluate(d, snapshot,
            portfolio.positions(), portfolio.availableCash());
        portfolio.apply(decisions.enters(), decisions.exits(),
                        decisions.adjusts(), snapshot, config);
        portfolio.revalue(snapshot);

        benchmarkNav *= (1 + benchmarkReturn(snapshot, d));
        records.add(new DailyRecord(d, portfolio.nav(), benchmarkNav,
            portfolio.positions(), portfolio.executedToday()));
    }

    var metrics = computeMetrics(records, config);
    persist(config, metrics, records);
    return new BacktestResult(config, metrics, records);
}
```

### 角色分工速查

| 角色 | 类 | 职责 | 不做什么 |
|------|---|------|----------|
| 时空推进 | BacktestEngine | 逐交易日推进 | 不管买卖逻辑 |
| 市场数据 | MarketDataAccess | 给定日期→价格/停牌/热度 | 不管评分 |
| 交易信号 | SignalProvider | 分析→买卖指令 | 不能直接改持仓 |
| 订单执行 | PortfolioManager | 验证/成交/T+1/费用 | 不参与决策 |
| 记账统计 | BacktestEngine | 每天 NAV→最终指标 | 不管数据来源 |
| 持久化 | BacktestSerializer | 写 JSON/JSONL | 不管指标计算 |

---

## 边界条件处理

| 场景 | 处理 |
|------|------|
| 停牌股有持仓 | `Position.isSuspended=true`，不触发止损但禁止加仓；价格不变 |
| 跌停无法卖出 | 成交价=当日收盘价(跌停价)，成交量=0 → 延迟到次日 |
| 涨停无法买入 | 同跌停 |
| T+1 限制 | `Position.availableDate` = 买入日+1，绝不在 availableDate 前卖出 |
| 除权除息 | `MarketSnapshot.prices` 使用复权价 |
| 策略间持仓重叠 | 单策略回测不涉及（将来 `CompositeSignalProvider` 处理） |
| 回测区间 < 策略最小持有周期 | 返回警告但不拒绝（可跑但不保证统计意义） |

---

## 文件清单

```
freeway-agent-backtest/src/main/java/com/jujin/agent/analysis/

新建 (16 文件):
├── BacktestEngine.java           # 回测编排
├── BacktestConfig.java           # 配置记录
├── BacktestMetrics.java          # 绩效指标（扩展）
├── BacktestSerializer.java       # 持久化
├── DailyRecord.java              # 每日记录
├── MarketSnapshot.java           # 市场快照
├── MarketDataAccess.java         # 数据访问接口
├── KlineMarketDataAccess.java    # 默认数据实现
├── SignalProvider.java           # 信号源接口
├── ScoringSignalProvider.java    # 评分驱动信号源
├── PortfolioManager.java         # 组合管理
├── Position.java                 # 持仓模型
├── trade/
│   ├── TradingStrategy.java      # 策略接口
│   ├── EntryOrder.java / ExitOrder.java / AdjustOrder.java
│   ├── MomentumStrategy.java
│   ├── GarpStrategy.java
│   └── ValueStrategy.java
├── WeightCalibrator.java         # 权重校准
└── KellyCalibrationService.java  # 保留不动

删除:
└── StrategyBacktestService.java  # 旧实现

freeway-agent-analyst/ (将来):
└── DiagnosisSignalProvider.java  # LLM 信号源

freeway-agent-backend/ (改动):
├── AnalysisModule.java           # IoC + 路由更新
└── handler/AnalysisBatchHandlers.java  # BacktestRun handler
```

## HTTP API 变更

| 路由 | 参数 | SignalProvider |
|------|------|:---:|
| `POST /api/backtest/run` | `strategy=momentum\|value\|garp, topN, start, end` | `ScoringSignalProvider` |
| `POST /api/backtest/run` | `signal=diagnosis&code=600519` | `DiagnosisSignalProvider` (将来) |
| `GET /api/backtest/latest` | — | 读持久化文件 |

## 测试边界

| 测试场景 | 如何测 |
|----------|--------|
| 动量策略 | `new ScoringSignalProvider(new MomentumStrategy())` 注入 `BacktestEngine` |
| 价值策略 | 同上，带浮亏和评分变化的组合 |
| 停牌持仓 | 注入 `MarketSnapshot(prices={}, suspensions={code:true})` |
| T+1 限制 | `Position.availableDate = today+1`，验证当天不出场 |
| 空头市场 | 所有 `StockScore` < 50 → 策略不出场 → 现金跑赢基准 |
| LLM 信号源 | `MockSignalProvider` → 不调 LLM，直接返回预定 `DailyDecisions` |
