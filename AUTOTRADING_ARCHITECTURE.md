# 自动化交易系统架构设计

> 目标: 将AI选股诊股能力转化为可执行的交易策略  
> 定位: 与对话式Agent并列的独立模块

---

## 🎯 整体架构

```
┌─────────────────────────────────────────────────────────────┐
│                    Freeway Agent 系统                        │
├─────────────────────────────────────────────────────────────┤
│                                                              │
│  ┌──────────────────────┐      ┌──────────────────────┐   │
│  │  对话式 Agent        │      │  自动交易系统         │   │
│  │  (已完成)            │      │  (新模块)             │   │
│  ├──────────────────────┤      ├──────────────────────┤   │
│  │ • 诊股对话           │      │ • 策略生成            │   │
│  │ • 工具调用           │      │ • 信号输出            │   │
│  │ • 上下文管理         │      │ • 交易执行            │   │
│  │ • 意图识别           │      │ • 风险控制            │   │
│  └──────────────────────┘      └──────────────────────┘   │
│           ↓                              ↓                  │
│  ┌──────────────────────────────────────────────────────┐  │
│  │            核心诊股引擎 (共享)                        │  │
│  │  AnalyseGraph + 7位分析师 + 多空辩论                 │  │
│  └──────────────────────────────────────────────────────┘  │
│           ↓                              ↓                  │
│  ┌──────────────────────────────────────────────────────┐  │
│  │            数据层 (共享)                              │  │
│  │  LocalDataStore + DataSession + Cache                │  │
│  └──────────────────────────────────────────────────────┘  │
└─────────────────────────────────────────────────────────────┘
```

---

## 🏗️ 自动交易系统架构

### 核心模块

```
AutoTradingSystem/
├── Strategy (策略层)
│   ├── StrategyEngine          # 策略引擎
│   ├── SignalGenerator         # 信号生成器
│   ├── StrategyTemplate        # 策略模板
│   └── BacktestEngine          # 回测引擎
│
├── RiskManagement (风控层)
│   ├── PositionSizer           # 仓位管理
│   ├── StopLossManager         # 止损管理
│   ├── RiskLimiter             # 风险限制
│   └── PortfolioManager        # 组合管理
│
├── Execution (执行层)
│   ├── TradingBot              # 交易BOT接口
│   ├── OrderManager            # 订单管理
│   ├── TradeLogger             # 交易日志
│   └── ExecutionEngine         # 执行引擎
│
└── Monitoring (监控层)
    ├── PerformanceTracker      # 绩效追踪
    ├── AlertManager            # 告警管理
    └── DashboardAPI            # 仪表板API
```

---

## 📊 数据流程

```
1. 定时触发 (如每天收盘后)
    ↓
2. 扫描股票池 (自选股/全市场)
    ↓
3. 批量诊股 (AnalyseGraph)
    ↓
4. 生成交易信号 (SignalGenerator)
    ↓
5. 风险控制 (RiskManagement)
    ↓
6. 生成交易指令 (OrderManager)
    ↓
7. 输出到交易BOT (TradingBot)
    ↓
8. 执行记录 & 监控 (TradeLogger)
```

---

## 🎯 Phase 4: 自动交易决策 (3-4周)

### 任务22: 策略引擎 (5天)

**目标**: 将诊股结果转化为交易信号

```java
public class StrategyEngine {
    
    /**
     * 根据诊断结果生成交易信号
     */
    public TradingSignal generateSignal(DiagnosisResult diagnosis) {
        // 1. 解析决策
        Decision decision = parseDecision(diagnosis.decision());
        
        // 2. 评估置信度
        double confidence = assessConfidence(diagnosis);
        
        // 3. 生成信号
        if (decision == Decision.BUY && confidence > 0.7) {
            return new TradingSignal(
                diagnosis.code(),
                SignalType.BUY,
                confidence,
                diagnosis.summary()
            );
        }
        
        return TradingSignal.HOLD;
    }
}
```

**输出格式**:
```json
{
  "code": "600519",
  "signal": "BUY",
  "confidence": 0.85,
  "reasoning": "基本面稳健，估值合理",
  "timestamp": 1735996800000
}
```

---

### 任务23: 风险管理 (5天)

**目标**: 控制仓位和风险

```java
public class RiskManagement {
    
    /**
     * 计算建议仓位
     */
    public Position calculatePosition(
        TradingSignal signal,
        Portfolio portfolio,
        RiskConfig config
    ) {
        // 1. 基础仓位 (根据置信度)
        double baseSize = signal.confidence() * config.maxPositionSize();
        
        // 2. 风险调整
        double riskAdjusted = adjustForRisk(baseSize, portfolio, config);
        
        // 3. 检查限制
        if (exceedsLimit(riskAdjusted, portfolio, config)) {
            return Position.ZERO;
        }
        
        return new Position(
            signal.code(),
            riskAdjusted,
            calculateStopLoss(signal),
            calculateTakeProfit(signal)
        );
    }
    
    /**
     * 止损价格
     */
    private double calculateStopLoss(TradingSignal signal) {
        // ATR-based stop loss
        return signal.currentPrice() * (1 - 0.05); // 5% 止损
    }
}
```

**风险参数**:
```json
{
  "maxPositionSize": 0.2,      // 单只最大20%
  "maxTotalExposure": 0.8,     // 总仓位80%
  "stopLossPercent": 0.05,     // 5%止损
  "takeProfitPercent": 0.15,   // 15%止盈
  "maxDailyLoss": 0.02         // 单日最大亏损2%
}
```

---

### 任务24: 交易BOT接口 (3天)

**目标**: 对接外部交易BOT

```java
/**
 * 交易BOT接口 (标准化)
 */
public interface TradingBot {
    
    /**
     * 提交订单
     */
    OrderResponse submitOrder(Order order);
    
    /**
     * 查询订单状态
     */
    OrderStatus queryOrder(String orderId);
    
    /**
     * 取消订单
     */
    boolean cancelOrder(String orderId);
    
    /**
     * 查询持仓
     */
    List<Position> queryPositions();
    
    /**
     * 查询账户
     */
    Account queryAccount();
}
```

**订单格式**:
```json
{
  "code": "600519",
  "side": "BUY",
  "quantity": 100,
  "price": 1680.5,
  "orderType": "LIMIT",
  "stopLoss": 1596.5,
  "takeProfit": 1932.6
}
```

---

### 任务25: 回测引擎 (5天)

**目标**: 验证策略有效性

```java
public class BacktestEngine {
    
    /**
     * 回测策略
     */
    public BacktestResult backtest(
        Strategy strategy,
        LocalDate startDate,
        LocalDate endDate,
        List<String> stockPool
    ) {
        var trades = new ArrayList<Trade>();
        var portfolio = new Portfolio(1_000_000); // 100万初始资金
        
        // 按日期遍历
        for (var date = startDate; !date.isAfter(endDate); date = date.plusDays(1)) {
            // 1. 获取当日诊断
            var signals = new ArrayList<TradingSignal>();
            for (String code : stockPool) {
                var diagnosis = diagnoseAt(code, date);
                var signal = strategy.generateSignal(diagnosis);
                if (signal.isActionable()) {
                    signals.add(signal);
                }
            }
            
            // 2. 执行交易
            for (var signal : signals) {
                var position = riskManager.calculatePosition(signal, portfolio);
                if (position.isValid()) {
                    var trade = executeTrade(signal, position, date);
                    trades.add(trade);
                    portfolio.update(trade);
                }
            }
            
            // 3. 更新持仓
            portfolio.updatePositions(date);
        }
        
        return new BacktestResult(trades, portfolio);
    }
}
```

**回测报告**:
```json
{
  "period": "2025-01-01 ~ 2026-01-01",
  "initialCapital": 1000000,
  "finalCapital": 1250000,
  "totalReturn": 0.25,
  "annualizedReturn": 0.25,
  "sharpeRatio": 1.8,
  "maxDrawdown": 0.08,
  "winRate": 0.65,
  "totalTrades": 120,
  "avgHoldingDays": 15
}
```

---

### 任务26: 策略模板库 (3天)

**目标**: 预定义多种策略

#### 策略1: 价值投资
```java
@Strategy(name = "value-contrarian")
public class ValueContrarianStrategy implements TradingStrategy {
    
    @Override
    public TradingSignal generateSignal(DiagnosisResult diagnosis) {
        // 只买入被低估的股票
        if (diagnosis.decision().contains("买入") &&
            diagnosis.pe() < 20 &&
            diagnosis.pb() < 3 &&
            diagnosis.confidence() > 0.8) {
            return TradingSignal.buy(diagnosis.code(), 0.8);
        }
        return TradingSignal.HOLD;
    }
}
```

#### 策略2: 趋势跟踪
```java
@Strategy(name = "momentum")
public class MomentumStrategy implements TradingStrategy {
    
    @Override
    public TradingSignal generateSignal(DiagnosisResult diagnosis) {
        // 追逐强势股
        if (diagnosis.technicalScore() > 80 &&
            diagnosis.ma20() > diagnosis.ma60() &&
            diagnosis.rsi() > 50 && diagnosis.rsi() < 70) {
            return TradingSignal.buy(diagnosis.code(), 0.7);
        }
        return TradingSignal.HOLD;
    }
}
```

#### 策略3: 网格交易
```java
@Strategy(name = "grid")
public class GridTradingStrategy implements TradingStrategy {
    
    @Override
    public List<TradingSignal> generateSignals(
        DiagnosisResult diagnosis,
        Position currentPosition
    ) {
        // 在价格区间内网格买卖
        double currentPrice = diagnosis.currentPrice();
        double gridSize = 0.05; // 5%
        
        var signals = new ArrayList<TradingSignal>();
        
        if (currentPrice < currentPosition.avgCost() * (1 - gridSize)) {
            signals.add(TradingSignal.buy(diagnosis.code(), 0.5));
        }
        if (currentPrice > currentPosition.avgCost() * (1 + gridSize)) {
            signals.add(TradingSignal.sell(diagnosis.code(), 0.5));
        }
        
        return signals;
    }
}
```

---

## 🔄 完整交易流程

### 1. 定时扫描

```java
@Scheduled(cron = "0 30 15 * * MON-FRI") // 每个交易日15:30
public void dailyScan() {
    LOG.info("Starting daily scan...");
    
    // 1. 获取股票池
    var stockPool = getStockPool(); // 自选股 or 全市场筛选
    
    // 2. 批量诊股
    var diagnosisResults = batchDiagnose(stockPool);
    
    // 3. 生成信号
    var signals = strategyEngine.generateSignals(diagnosisResults);
    
    // 4. 风险控制
    var positions = riskManager.filterSignals(signals);
    
    // 5. 生成订单
    var orders = orderManager.createOrders(positions);
    
    // 6. 输出到BOT
    for (var order : orders) {
        tradingBot.submitOrder(order);
        tradeLogger.log(order);
    }
    
    LOG.info("Daily scan completed. {} orders submitted", orders.size());
}
```

---

### 2. 实时监控

```java
@Scheduled(fixedRate = 60000) // 每分钟
public void monitorPositions() {
    var positions = tradingBot.queryPositions();
    
    for (var position : positions) {
        // 检查止损
        if (position.currentPrice() <= position.stopLoss()) {
            tradingBot.submitOrder(Order.sell(position.code(), position.quantity()));
            alertManager.alert("止损触发: " + position.code());
        }
        
        // 检查止盈
        if (position.currentPrice() >= position.takeProfit()) {
            tradingBot.submitOrder(Order.sell(position.code(), position.quantity()));
            alertManager.alert("止盈触发: " + position.code());
        }
    }
}
```

---

## 📊 API 端点

### 策略管理

```http
# 列出所有策略
GET /api/trading/strategies

# 获取策略详情
GET /api/trading/strategies/{name}

# 创建策略
POST /api/trading/strategies
{
  "name": "custom-strategy",
  "type": "value",
  "config": {...}
}

# 回测策略
POST /api/trading/strategies/{name}/backtest
{
  "startDate": "2025-01-01",
  "endDate": "2026-01-01",
  "stockPool": ["600519", "000858"]
}
```

### 交易管理

```http
# 手动生成信号
POST /api/trading/signals/generate
{
  "codes": ["600519"],
  "strategy": "value-contrarian"
}

# 提交订单
POST /api/trading/orders
{
  "code": "600519",
  "side": "BUY",
  "quantity": 100
}

# 查询持仓
GET /api/trading/positions

# 查询交易历史
GET /api/trading/trades?startDate=2025-01-01&endDate=2026-01-01
```

---

## 🎯 Phase 4 任务清单

| # | 任务 | 工作量 | 优先级 |
|---|------|--------|--------|
| 22 | 策略引擎 | 5天 | P0 |
| 23 | 风险管理 | 5天 | P0 |
| 24 | 交易BOT接口 | 3天 | P0 |
| 25 | 回测引擎 | 5天 | P1 |
| 26 | 策略模板库 | 3天 | P1 |

**总工作量**: 21天 (3-4周)

---

## 💡 关键设计决策

### 1. 与对话式Agent解耦
- **独立模块**: 可单独运行
- **共享基础**: 复用诊股引擎和数据层
- **并行开发**: 互不影响

### 2. 标准化接口
- **TradingBot接口**: 可对接多种BOT
- **策略接口**: 易于扩展新策略
- **信号格式**: 统一JSON格式

### 3. 安全优先
- **风险限制**: 多层风控
- **回测验证**: 上线前必须回测
- **日志完整**: 所有交易可追溯

### 4. 灵活配置
- **策略参数**: 可调整
- **风控参数**: 可配置
- **股票池**: 可自定义

---

## 🚀 实施路线

### Phase 1: 核心框架 (Week 1)
- 策略引擎基础
- 信号生成逻辑
- BOT接口定义

### Phase 2: 风控系统 (Week 2)
- 仓位管理
- 止损止盈
- 风险限制

### Phase 3: 回测验证 (Week 3)
- 回测引擎
- 历史数据回放
- 性能评估

### Phase 4: 策略优化 (Week 4)
- 多策略支持
- 参数优化
- 实盘准备

---

**准备好开始 Phase 4 了吗？🚀**
