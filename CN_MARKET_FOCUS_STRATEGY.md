# A股专注策略 - 避免资源浪费

> 分析时间: 2026-07-05  
> 问题: 当前会收集美股和港股数据，造成资源浪费

---

## 🎯 问题分析

**当前行为**:
```java
dataCollector.collectAll()
// 收集 watchlistStore 中所有市场的股票
// 包括 CN、US、HK 的所有股票
```

**实际需求**:
- 现阶段只针对A股（CN市场）
- 美股和港股暂不考虑
- 不应该浪费资源收集和诊断美股/港股

---

## 💡 解决方案

### 方案1: 只补全A股到watchlist（推荐）

**修改MarketStockListService**:
```java
// 只同步A股
marketStockListService.syncToWatchlist(Market.CN);

// 不同步美股和港股
// marketStockListService.syncToWatchlist(Market.US); // 不执行
// marketStockListService.syncToWatchlist(Market.HK); // 不执行
```

**修改MarketDataBootstrapService**:
```java
public void bootstrapAll(Market market) {
    // 只允许A股
    if (market != Market.CN) {
        LOG.warn("Only CN market is supported currently");
        return;
    }
    
    // ... 继续执行
}
```

### 方案2: DataCollector支持按市场收集

**扩展DataCollector**:
```java
// 新增方法：只收集指定市场
public int collectAll(Market market) {
    Set<String> stocks = watchlistStore.load(market);
    // 只收集这个市场的股票
}

// 现有方法保持兼容
public int collectAll() {
    // 收集所有市场
}
```

### 方案3: WatchlistStore只维护A股

**确保只添加A股**:
```java
// 生成股票列表时只生成A股
python generate_stock_list.py  // 只生成 stocks-cn.txt

// 不生成美股和港股列表
// 不创建 stocks-us.txt
// 不创建 stocks-hk.txt
```

---

## 🎯 推荐实施

**组合方案（最优）**:

### 1. 只补全A股股票列表
```java
// MarketDataBootstrapService.bootstrapAll()
public void bootstrapAll(Market market) {
    if (market != Market.CN) {
        LOG.warn("Only CN market is supported, got: {}", market);
        return;
    }
    
    LOG.info("Starting complete data bootstrap for CN market");
    // ... 继续
}
```

### 2. BatchDiagnosisService只诊断A股
```java
// BatchDiagnosisService.diagnoseAllStocksAllStyles()
public void diagnoseAllStocksAllStyles(Market market) {
    if (market != Market.CN) {
        LOG.warn("Only CN market diagnosis is supported");
        return;
    }
    
    Set<String> stocks = watchlistStore.load(market);
    // ... 继续
}
```

### 3. 启动时只检查A股
```java
@RuntimeHook
public void onStartup(Container c) {
    MarketDataBootstrapService bootstrap = 
        c.get(MarketDataBootstrapService.class);
    
    // 只检查和补全A股
    bootstrap.checkAndBootstrap(Market.CN);
}
```

---

## 📊 资源节省

**假设**:
- A股：5000只
- 美股：8000只
- 港股：3000只

**不过滤的情况**:
- 股票列表：16000只
- K线收集：16000次请求
- 批量诊断：16000 × 4风格 = 64000次诊断
- 预计耗时：10-12小时

**只处理A股**:
- 股票列表：5000只
- K线收集：5000次请求
- 批量诊断：5000 × 4风格 = 20000次诊断
- 预计耗时：3-4小时

**节省**:
- 减少68.75%的工作量
- 节省6-8小时
- 节省API调用

---

## ✅ 立即修改

要修改吗？
