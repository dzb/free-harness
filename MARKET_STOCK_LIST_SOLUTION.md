# 市场全部股票自动补全方案

> 设计时间: 2026-07-05  
> 目标: 自动获取市场全部股票列表，补全到自选股池

---

## 🎯 问题分析

**当前问题**:
- WatchlistStore需要手动添加股票
- 批量诊断只能诊断自选股池中的股票
- 缺少市场全量股票列表

**需求**:
- 自动获取A股全部股票（~5000只）
- 补全到自选股池
- 支持增量更新（新上市股票）
- 定期同步

---

## 🏗️ 实施方案

### 方案1: 使用已有数据源（推荐）

**检查现有能力**:
```java
// 1. DataCollector - 已有数据采集能力
// 2. LocalDataStore - 本地数据存储
// 3. mootdx - Python数据源库（通达信接口）
```

**实施步骤**:
```java
public class MarketStockListService {
    
    /**
     * 获取市场全部股票列表
     */
    public List<String> fetchAllStocks(Market market) {
        // 使用mootdx获取
        // 或使用tushare/akshare获取
        // 返回股票代码列表
    }
    
    /**
     * 同步到自选股池
     */
    public void syncToWatchlist(Market market) {
        List<String> allStocks = fetchAllStocks(market);
        WatchlistStore store = new WatchlistStore(watchlistPath);
        
        Set<String> current = store.load(market);
        Set<String> newStocks = new HashSet<>(allStocks);
        newStocks.removeAll(current);
        
        // 批量添加
        current.addAll(newStocks);
        store.save(market, current);
        
        LOG.info("Synced {} stocks to watchlist (added: {})",
            allStocks.size(), newStocks.size());
    }
}
```

### 方案2: 静态股票列表

**手动维护**:
```java
// resources/stocks-cn.txt
600000
600004
600006
...
```

---

## 💡 推荐实施

### MarketStockListService实现

```java
package com.jujin.agent.data;

import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 市场股票列表服务
 * 
 * <p>负责获取市场全部股票列表，补全到自选股池
 */
public class MarketStockListService {
    
    private static final Logger LOG = LoggerFactory.getLogger(MarketStockListService.class);
    
    private final WatchlistStore watchlistStore;
    private final Path dataDir;
    
    public MarketStockListService(
        @Inject WatchlistStore watchlistStore,
        @Inject("appDir") Path dataDir
    ) {
        this.watchlistStore = watchlistStore;
        this.dataDir = dataDir;
    }
    
    /**
     * 获取A股全部股票列表（通过Python脚本）
     */
    public List<String> fetchAllStocks(Market market) {
        if (market != Market.CN) {
            LOG.warn("Only CN market is supported for now");
            return Collections.emptyList();
        }
        
        try {
            // 调用Python脚本获取股票列表
            String script = """
                import akshare as ak
                df = ak.stock_zh_a_spot_em()
                codes = df['代码'].tolist()
                for code in codes:
                    print(code)
                """;
            
            Path tempScript = Files.createTempFile("fetch_stocks", ".py");
            Files.writeString(tempScript, script);
            
            ProcessBuilder pb = new ProcessBuilder("python", tempScript.toString());
            Process process = pb.start();
            
            List<String> stocks = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String code = line.trim();
                    if (code.matches("\\d{6}")) {
                        stocks.add(code);
                    }
                }
            }
            
            process.waitFor();
            Files.deleteIfExists(tempScript);
            
            LOG.info("Fetched {} stocks from market", stocks.size());
            return stocks;
            
        } catch (Exception e) {
            LOG.error("Failed to fetch all stocks: {}", e.getMessage(), e);
            return Collections.emptyList();
        }
    }
    
    /**
     * 从静态文件加载股票列表
     */
    public List<String> loadFromFile(Market market) {
        String filename = switch (market) {
            case CN -> "stocks-cn.txt";
            case US -> "stocks-us.txt";
            case HK -> "stocks-hk.txt";
        };
        
        Path file = dataDir.resolve(filename);
        if (!Files.exists(file)) {
            LOG.warn("Stock list file not found: {}", file);
            return Collections.emptyList();
        }
        
        try {
            return Files.readAllLines(file).stream()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .collect(Collectors.toList());
        } catch (Exception e) {
            LOG.error("Failed to load stock list from file: {}", e.getMessage());
            return Collections.emptyList();
        }
    }
    
    /**
     * 同步到自选股池
     */
    public void syncToWatchlist(Market market) {
        // 优先尝试动态获取
        List<String> allStocks = fetchAllStocks(market);
        
        // 失败则从文件加载
        if (allStocks.isEmpty()) {
            LOG.info("Fallback to loading from file");
            allStocks = loadFromFile(market);
        }
        
        if (allStocks.isEmpty()) {
            LOG.error("No stocks found for market: {}", market);
            return;
        }
        
        // 获取当前自选股
        Set<String> current = watchlistStore.load(market);
        
        // 计算新增
        Set<String> newStocks = new HashSet<>(allStocks);
        newStocks.removeAll(current);
        
        // 合并并保存
        current.addAll(allStocks);
        watchlistStore.save(market, current);
        
        LOG.info("Synced {} stocks to watchlist for {} (new: {}, total: {})",
            allStocks.size(), market, newStocks.size(), current.size());
    }
    
    /**
     * 增量更新（仅添加新股票）
     */
    public void incrementalSync(Market market) {
        List<String> allStocks = fetchAllStocks(market);
        if (allStocks.isEmpty()) {
            allStocks = loadFromFile(market);
        }
        
        if (allStocks.isEmpty()) return;
        
        Set<String> current = watchlistStore.load(market);
        Set<String> newStocks = new HashSet<>(allStocks);
        newStocks.removeAll(current);
        
        if (newStocks.isEmpty()) {
            LOG.info("No new stocks for {}", market);
            return;
        }
        
        // 只添加新股票
        current.addAll(newStocks);
        watchlistStore.save(market, current);
        
        LOG.info("Added {} new stocks to watchlist for {}",
            newStocks.size(), market);
    }
    
    /**
     * 获取统计信息
     */
    public StockListStats getStats(Market market) {
        Set<String> watchlist = watchlistStore.load(market);
        List<String> allMarket = fetchAllStocks(market);
        if (allMarket.isEmpty()) {
            allMarket = loadFromFile(market);
        }
        
        return new StockListStats(
            allMarket.size(),
            watchlist.size(),
            allMarket.size() - watchlist.size()
        );
    }
    
    public record StockListStats(
        int totalInMarket,
        int inWatchlist,
        int missing
    ) {
        public double coverage() {
            return totalInMarket > 0
                ? (inWatchlist * 100.0) / totalInMarket
                : 0;
        }
    }
}
```

---

## 📦 静态股票列表

**创建文件**: `~/.freeway-agent/stocks-cn.txt`

```
# A股股票列表（示例）
# 上证主板 600xxx
600000
600004
600006
...

# 深证主板 000xxx
000001
000002
...

# 创业板 300xxx
300001
300002
...

# 科创板 688xxx
688001
688002
...
```

**自动生成脚本**:
```python
#!/usr/bin/env python3
# generate_stock_list.py

import akshare as ak

def generate_cn_stocks():
    """生成A股股票列表"""
    df = ak.stock_zh_a_spot_em()
    codes = df['代码'].tolist()
    
    with open('stocks-cn.txt', 'w', encoding='utf-8') as f:
        f.write("# A股股票列表\n")
        f.write(f"# 生成时间: {datetime.now()}\n")
        f.write(f"# 总数: {len(codes)}\n\n")
        
        for code in sorted(codes):
            f.write(f"{code}\n")
    
    print(f"Generated {len(codes)} stocks")

if __name__ == "__main__":
    generate_cn_stocks()
```

---

## ⏰ 定时任务

```java
@Component
public class StockListScheduler {
    
    private final MarketStockListService stockListService;
    
    /**
     * 每周同步一次股票列表
     * 
     * 执行时间: 每周日凌晨1:00
     */
    @Scheduled(cron = "0 0 1 * * SUN")
    public void weeklySync() {
        LOG.info("Starting weekly stock list sync");
        stockListService.syncToWatchlist(Market.CN);
    }
    
    /**
     * 每日增量更新
     * 
     * 执行时间: 每天凌晨1:30
     */
    @Scheduled(cron = "0 30 1 * * *")
    public void dailyIncremental() {
        LOG.info("Starting daily incremental sync");
        stockListService.incrementalSync(Market.CN);
    }
}
```

---

## 🎯 实施步骤

### 1. 手动首次补全（推荐）
```bash
# 使用Python脚本生成
python generate_stock_list.py

# 手动添加到自选股池
cp stocks-cn.txt ~/.freeway-agent/

# 程序启动时自动加载
```

### 2. 自动化补全
```java
// 启动时检查并补全
@RuntimeHook
public void onStartup() {
    var stats = stockListService.getStats(Market.CN);
    if (stats.coverage() < 90.0) {
        LOG.warn("Watchlist coverage only {}, syncing...", stats.coverage());
        stockListService.syncToWatchlist(Market.CN);
    }
}
```

---

## 📊 数据量估算

**A股市场**:
- 上证主板：~2000只
- 深证主板：~500只
- 创业板：~1300只
- 科创板：~600只
- **总计：~5000只**

**存储**:
- stocks-cn.txt：约50KB
- watchlist文件：约60KB

**诊断任务**:
- 5000只 × 4风格 = 20000次诊断
- 预计耗时：约3.3小时（并行5线程）

---

## 🎯 推荐方案

**短期（立即可用）**:
1. 手动生成stocks-cn.txt
2. 程序启动时加载到watchlist
3. 定期手动更新

**中期（自动化）**:
1. 实现MarketStockListService
2. 配置定时任务
3. 每周全量同步
4. 每日增量更新

**工作量**:
- MarketStockListService实现：0.3天
- 静态文件生成：0.1天
- 定时任务配置：0.1天
- **总计：0.5天**

---

## ✅ 立即执行

要开始实施吗？选择：
1. 先手动生成stocks-cn.txt（快速）
2. 实现MarketStockListService（完整）
