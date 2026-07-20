# 市场数据自动补全机制 - 完整方案

> 设计时间: 2026-07-05  
> 目标: 自动补全市场股票及诊断所需的所有离线数据

---

## 🎯 问题分析

**当前问题**:
1. 只有股票代码列表
2. 缺少股票基本信息（名称、行业、市值等）
3. 缺少历史K线数据
4. 缺少基本面数据（PE、PB、ROE等）
5. 缺少新闻和资金流向数据

**诊断需要的完整数据**:
```
1. 股票列表（代码+名称）
2. K线数据（日线/周线/月线）
3. 基本面数据（PE、PB、ROE、营收、利润）
4. 资金流向（主力净流入）
5. 新闻数据（相关新闻）
6. 行业分类信息
```

---

## 🏗️ 完整架构设计

### 数据补全服务

```java
public class MarketDataBootstrapService {
    
    /**
     * 完整数据补全流程
     */
    public void bootstrapAll(Market market) {
        // 1. 补全股票列表
        bootstrapStockList(market);
        
        // 2. 补全股票基本信息
        bootstrapStockInfo(market);
        
        // 3. 补全K线数据
        bootstrapKLineData(market);
        
        // 4. 补全基本面数据
        bootstrapFundamentals(market);
        
        // 5. 补全资金流向
        bootstrapFundFlow(market);
        
        // 6. 补全新闻数据
        bootstrapNews(market);
    }
}
```

---

## 📋 详细实施方案

### 1. 股票列表补全

**已实现**: `MarketStockListService`

```java
// 补全5000+只股票代码和名称
marketStockListService.syncToWatchlist(Market.CN);
```

---

### 2. 股票基本信息补全

**新增**: `StockInfoBootstrapService`

```java
public class StockInfoBootstrapService {
    
    /**
     * 补全股票基本信息
     * - 股票名称
     * - 所属行业
     * - 上市日期
     * - 总市值
     * - 流通市值
     */
    public void bootstrap(Market market, List<String> codes) {
        LOG.info("Bootstrapping stock info for {} stocks", codes.size());
        
        for (String code : codes) {
            try {
                // 调用数据源获取股票信息
                StockInfo info = fetchStockInfo(code, market);
                
                // 保存到本地
                stockInfoStore.save(info);
                
                Thread.sleep(100); // 限流
                
            } catch (Exception e) {
                LOG.error("Failed to fetch info for {}: {}", code, e.getMessage());
            }
        }
    }
    
    private StockInfo fetchStockInfo(String code, Market market) {
        // 使用Python脚本获取
        // akshare.stock_individual_info_em(symbol=code)
        // 返回：股票名称、行业、市值等
    }
}
```

**数据存储**:
```
~/.freeway-agent/stock-info/
  ├── 600519.json
  ├── 000858.json
  └── ...

{
  "code": "600519",
  "name": "贵州茅台",
  "industry": "白酒",
  "sector": "消费",
  "listDate": "2001-08-27",
  "totalMarketCap": 2500000000000,
  "circulationMarketCap": 1250000000000,
  "updateTime": "2026-07-05"
}
```

---

### 3. K线数据补全

**已有**: `DataCollector` + `KlineStore`

```java
public class KLineBootstrapService {
    
    /**
     * 批量补全K线数据
     */
    public void bootstrap(Market market, List<String> codes) {
        LOG.info("Bootstrapping K-line data for {} stocks", codes.size());
        
        ExecutorService executor = Executors.newFixedThreadPool(5);
        AtomicInteger completed = new AtomicInteger(0);
        
        for (String code : codes) {
            executor.submit(() -> {
                try {
                    // 使用已有的DataCollector
                    dataCollector.collectOne(code, market);
                    
                    int current = completed.incrementAndGet();
                    if (current % 100 == 0) {
                        LOG.info("K-line progress: {}/{}", current, codes.size());
                    }
                    
                } catch (Exception e) {
                    LOG.error("Failed to collect K-line for {}: {}", 
                        code, e.getMessage());
                }
            });
        }
        
        executor.shutdown();
        executor.awaitTermination(24, TimeUnit.HOURS);
    }
}
```

**数据存储**（已有）:
```
~/.freeway-agent/market/kline/CN/
  ├── 600519.bin
  ├── 000858.bin
  └── ...
```

---

### 4. 基本面数据补全

**扩展**: `FundamentalsCache`

```java
public class FundamentalsBootstrapService {
    
    /**
     * 补全基本面数据
     */
    public void bootstrap(Market market, List<String> codes) {
        LOG.info("Bootstrapping fundamentals for {} stocks", codes.size());
        
        for (String code : codes) {
            try {
                // 获取最新基本面数据
                Fundamentals data = fetchFundamentals(code, market);
                
                // 保存到JSONL缓存
                fundamentalsCache.append(code, data);
                
                Thread.sleep(200);
                
            } catch (Exception e) {
                LOG.error("Failed to fetch fundamentals for {}: {}", 
                    code, e.getMessage());
            }
        }
    }
    
    private Fundamentals fetchFundamentals(String code, Market market) {
        // Python脚本获取
        // akshare.stock_financial_analysis_indicator(symbol=code)
        // 返回：PE、PB、ROE、净利润、营收等
    }
}
```

**数据存储**（已有）:
```
~/.freeway-agent/market/fundamentals/
  ├── 600519.jsonl
  └── ...

{"date":"2026-07-05","pe":35.5,"pb":10.2,"roe":0.32,"revenue":120000000000,...}
```

---

### 5. 资金流向补全

**扩展**: `FundFlowCache`

```java
public class FundFlowBootstrapService {
    
    /**
     * 补全资金流向数据
     */
    public void bootstrap(Market market, List<String> codes) {
        LOG.info("Bootstrapping fund flow for {} stocks", codes.size());
        
        for (String code : codes) {
            try {
                FundFlow flow = fetchFundFlow(code, market);
                fundFlowCache.append(code, flow);
                Thread.sleep(150);
                
            } catch (Exception e) {
                LOG.error("Failed to fetch fund flow for {}: {}", 
                    code, e.getMessage());
            }
        }
    }
    
    private FundFlow fetchFundFlow(String code, Market market) {
        // akshare.stock_individual_fund_flow(symbol=code)
        // 主力净流入、超大单、大单、中单、小单
    }
}
```

---

### 6. 新闻数据补全

**扩展**: `NewsCache`

```java
public class NewsBootstrapService {
    
    /**
     * 补全新闻数据（近期）
     */
    public void bootstrap(Market market, List<String> codes) {
        LOG.info("Bootstrapping news for {} stocks", codes.size());
        
        // 只补全热门股票的新闻（市值Top 500）
        List<String> topStocks = selectTopStocks(codes, 500);
        
        for (String code : topStocks) {
            try {
                List<News> newsList = fetchNews(code, market, 30); // 近30天
                
                for (News news : newsList) {
                    newsCache.append(code, news);
                }
                
                Thread.sleep(300);
                
            } catch (Exception e) {
                LOG.error("Failed to fetch news for {}: {}", code, e.getMessage());
            }
        }
    }
}
```

---

## 🔧 统一补全服务

```java
package com.jujin.agent.data.bootstrap;

import com.jujin.agent.data.*;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 市场数据自动补全服务
 * 
 * <p>负责补全诊断所需的所有离线数据
 */
public class MarketDataBootstrapService {
    
    private static final Logger LOG = LoggerFactory.getLogger(MarketDataBootstrapService.class);
    
    private final MarketStockListService stockListService;
    private final DataCollector dataCollector;
    private final FundamentalsCache fundamentalsCache;
    private final FundFlowCache fundFlowCache;
    private final NewsCache newsCache;
    private final WatchlistStore watchlistStore;
    
    public MarketDataBootstrapService(
        @Inject MarketStockListService stockListService,
        @Inject DataCollector dataCollector,
        @Inject FundamentalsCache fundamentalsCache,
        @Inject FundFlowCache fundFlowCache,
        @Inject NewsCache newsCache,
        @Inject WatchlistStore watchlistStore
    ) {
        this.stockListService = stockListService;
        this.dataCollector = dataCollector;
        this.fundamentalsCache = fundamentalsCache;
        this.fundFlowCache = fundFlowCache;
        this.newsCache = newsCache;
        this.watchlistStore = watchlistStore;
    }
    
    /**
     * 完整数据补全（首次初始化）
     */
    public void bootstrapAll(Market market) {
        LOG.info("Starting complete data bootstrap for {}", market);
        Instant start = Instant.now();
        
        try {
            // 1. 股票列表（5秒）
            LOG.info("[1/4] Bootstrapping stock list...");
            stockListService.syncToWatchlist(market);
            
            List<String> allStocks = watchlistStore.load(market).stream().toList();
            LOG.info("Stock list: {} stocks", allStocks.size());
            
            // 2. K线数据（5-10分钟）
            LOG.info("[2/4] Bootstrapping K-line data...");
            bootstrapKLine(market, allStocks);
            
            // 3. 基本面数据（10-15分钟）
            LOG.info("[3/4] Bootstrapping fundamentals...");
            bootstrapFundamentals(market, allStocks);
            
            // 4. 资金流向（10-15分钟）
            LOG.info("[4/4] Bootstrapping fund flow...");
            bootstrapFundFlow(market, allStocks);
            
            Duration elapsed = Duration.between(start, Instant.now());
            LOG.info("Bootstrap completed in {} minutes", elapsed.toMinutes());
            
        } catch (Exception e) {
            LOG.error("Bootstrap failed: {}", e.getMessage(), e);
        }
    }
    
    /**
     * 增量补全（每日更新）
     */
    public void bootstrapIncremental(Market market) {
        LOG.info("Starting incremental bootstrap for {}", market);
        
        // 1. 增量股票列表
        stockListService.incrementalSync(market);
        
        // 2. 更新所有K线（增量）
        List<String> allStocks = watchlistStore.load(market).stream().toList();
        dataCollector.collectAll(market); // 已有的增量更新
        
        // 3. 更新基本面（仅当天）
        bootstrapFundamentals(market, allStocks);
        
        // 4. 更新资金流向（仅当天）
        bootstrapFundFlow(market, allStocks);
    }
    
    /**
     * 补全K线数据
     */
    private void bootstrapKLine(Market market, List<String> codes) {
        // 使用已有的DataCollector.collectAll()
        dataCollector.collectAll(market);
    }
    
    /**
     * 补全基本面数据
     */
    private void bootstrapFundamentals(Market market, List<String> codes) {
        // TODO: 实现基本面数据补全
        LOG.warn("Fundamentals bootstrap not yet implemented");
    }
    
    /**
     * 补全资金流向数据
     */
    private void bootstrapFundFlow(Market market, List<String> codes) {
        // TODO: 实现资金流向补全
        LOG.warn("Fund flow bootstrap not yet implemented");
    }
    
    /**
     * 获取补全状态
     */
    public BootstrapStatus getStatus(Market market) {
        List<String> stocks = watchlistStore.load(market).stream().toList();
        
        // 检查各类数据的完整性
        int klineCount = countKLineData(market, stocks);
        int fundamentalsCount = countFundamentalsData(market, stocks);
        int fundFlowCount = countFundFlowData(market, stocks);
        
        return new BootstrapStatus(
            stocks.size(),
            klineCount,
            fundamentalsCount,
            fundFlowCount
        );
    }
    
    private int countKLineData(Market market, List<String> codes) {
        // 检查有多少股票有K线数据
        return (int) codes.stream()
            .filter(code -> klineStore.exists(code, market))
            .count();
    }
    
    private int countFundamentalsData(Market market, List<String> codes) {
        // TODO: 实现检查
        return 0;
    }
    
    private int countFundFlowData(Market market, List<String> codes) {
        // TODO: 实现检查
        return 0;
    }
    
    public record BootstrapStatus(
        int totalStocks,
        int klineReady,
        int fundamentalsReady,
        int fundFlowReady
    ) {
        public double klineProgress() {
            return totalStocks > 0 ? (klineReady * 100.0) / totalStocks : 0;
        }
        
        public double fundamentalsProgress() {
            return totalStocks > 0 ? (fundamentalsReady * 100.0) / totalStocks : 0;
        }
        
        public double fundFlowProgress() {
            return totalStocks > 0 ? (fundFlowReady * 100.0) / totalStocks : 0;
        }
        
        public boolean isComplete() {
            return klineReady == totalStocks 
                && fundamentalsReady == totalStocks 
                && fundFlowReady == totalStocks;
        }
    }
}
```

---

## ⏰ 自动化执行

### 1. 首次初始化（手动触发）

```java
// 命令行工具
fa bootstrap --market CN --mode full

// 或程序内调用
marketDataBootstrapService.bootstrapAll(Market.CN);
```

**预计耗时**:
- 股票列表：5秒
- K线数据：5-10分钟（5000只）
- 基本面数据：10-15分钟
- 资金流向：10-15分钟
- **总计：30-45分钟**

### 2. 每日增量更新

```java
@Scheduled(cron = "0 0 0 * * *") // 每天凌晨
public void dailyBootstrap() {
    marketDataBootstrapService.bootstrapIncremental(Market.CN);
}
```

**预计耗时**: 5-10分钟

---

## 📊 数据完整性检查

```java
// 启动时检查
@RuntimeHook
public void onStartup(Container c) {
    MarketDataBootstrapService bootstrap = 
        c.get(MarketDataBootstrapService.class);
    
    BootstrapStatus status = bootstrap.getStatus(Market.CN);
    
    LOG.info("Market data status:");
    LOG.info("  Stock list: {} stocks", status.totalStocks());
    LOG.info("  K-line: {}/{} ({:.1f}%)", 
        status.klineReady(), status.totalStocks(), status.klineProgress());
    LOG.info("  Fundamentals: {}/{} ({:.1f}%)", 
        status.fundamentalsReady(), status.totalStocks(), 
        status.fundamentalsProgress());
    LOG.info("  Fund flow: {}/{} ({:.1f}%)", 
        status.fundFlowReady(), status.totalStocks(), 
        status.fundFlowProgress());
    
    // 如果数据不完整，提示用户
    if (!status.isComplete()) {
        LOG.warn("Market data incomplete. Run: fa bootstrap --market CN");
    }
}
```

---

## 🎯 实施步骤

### 1. 立即可用（当前已有）
- ✅ 股票列表补全（MarketStockListService）
- ✅ K线数据补全（DataCollector）

### 2. 需要实现（0.5天）
- 🔲 MarketDataBootstrapService统一接口
- 🔲 基本面数据补全
- 🔲 资金流向补全
- 🔲 数据完整性检查

### 3. 可选增强
- 🔲 新闻数据补全
- 🔲 行业分类补全
- 🔲 Web UI监控面板

---

## 🎯 推荐方案

**立即执行**:
1. 使用现有能力补全K线数据
   ```bash
   # 启动程序会自动增量更新K线
   ```

2. 手动补全股票列表
   ```bash
   python scripts/generate_stock_list.py
   cp stocks-cn.txt ~/.freeway-agent/
   ```

**下一步**:
实现MarketDataBootstrapService（0.5天）

---

要继续实施吗？
