# 批量诊断数据缺失自动补全机制

> 设计时间: 2026-07-05  
> 需求: 诊断时发现数据缺失应自动触发数据采集

---

## 🎯 问题分析

**当前问题**:
```
批量诊断启动
  ↓
遍历5000只股票×4种风格
  ↓
发现某股票缺少最新K线数据
  ↓
诊断失败 ❌
  ↓
下次批量诊断时重试
```

**应该的流程**:
```
批量诊断启动
  ↓
诊断前检查数据完整性
  ↓
发现数据缺失
  ↓
自动调用DataCollector补全 ✅
  ↓
补全完成后继续诊断
```

---

## 💡 解决方案

### 方案1: 诊断前数据检查（推荐）

```java
public class BatchDiagnosisService {
    
    private final DataCollector dataCollector;
    
    /**
     * 批量诊断（带数据检查）
     */
    public void diagnoseAllStocksAllStyles(Market market) {
        // 1. 诊断前先确保数据完整
        LOG.info("Checking data completeness before diagnosis...");
        ensureDataComplete(market);
        
        // 2. 开始批量诊断
        // ... 现有诊断逻辑
    }
    
    /**
     * 确保数据完整性
     */
    private void ensureDataComplete(Market market) {
        Set<String> stocks = watchlistStore.load(market);
        
        LOG.info("Ensuring K-line data for {} stocks", stocks.size());
        
        // 调用DataCollector增量更新
        // 会自动跳过已有最新数据的股票
        dataCollector.collectAll();
        
        LOG.info("Data completeness check completed");
    }
}
```

### 方案2: 诊断失败自动重试（更智能）

```java
public void diagnoseAllStocksAllStyles(Market market) {
    for (String code : stocks) {
        for (String style : INVEST_STYLES) {
            try {
                // 尝试诊断
                DiagnosisResult result = analyseGraph.diagnose(code, market, null, style);
                diagnosisStore.save(result, market, style);
                
            } catch (DataMissingException e) {
                // 数据缺失异常
                LOG.warn("Data missing for {}, collecting...", code);
                
                // 立即补全该股票数据
                dataCollector.collectOne(code);
                
                // 重试诊断
                LOG.info("Retrying diagnosis for {}/{}", code, style);
                DiagnosisResult result = analyseGraph.diagnose(code, market, null, style);
                diagnosisStore.save(result, market, style);
                
            } catch (Exception e) {
                LOG.error("Failed to diagnose {}/{}: {}", code, style, e.getMessage());
            }
        }
    }
}
```

### 方案3: 启动时数据完整性检查

```java
@RuntimeHook
public void onStartup(Container c) {
    // 1. 检查并补全股票列表
    MarketStockListService stockListService = c.get(MarketStockListService.class);
    stockListService.checkAndSync(Market.CN);
    
    // 2. 检查并补全K线数据
    MarketDataBootstrapService bootstrap = c.get(MarketDataBootstrapService.class);
    bootstrap.checkAndBootstrap(Market.CN);
    
    // 3. 现在可以安全地批量诊断
    LOG.info("Data is ready for diagnosis");
}
```

---

## 🎯 推荐实施方案

### 组合方案（最优）

#### 1. BatchDiagnosisService添加数据检查

```java
package com.jujin.agent.analysis;

public class BatchDiagnosisService {
    
    private final AnalyseGraph analyseGraph;
    private final DiagnosisStoreV2 diagnosisStore;
    private final WatchlistStore watchlistStore;
    private final DataCollector dataCollector; // 新增
    
    /**
     * 批量诊断所有自选股 × 所有风格
     */
    public void diagnoseAllStocksAllStyles(Market market) {
        if (market != Market.CN) {
            LOG.warn("Only CN market diagnosis is supported");
            return;
        }

        Set<String> stocks = watchlistStore.load(market);
        if (stocks.isEmpty()) {
            LOG.warn("No stocks in watchlist for market: {}", market);
            return;
        }

        // ===== 新增：诊断前数据检查 =====
        LOG.info("Ensuring data completeness before diagnosis...");
        int collected = ensureDataComplete(market);
        if (collected > 0) {
            LOG.info("Collected K-line data for {} stocks", collected);
        }
        // ================================

        int totalTasks = stocks.size() * INVEST_STYLES.size();
        LOG.info("Starting batch diagnosis: {} stocks × {} styles = {} tasks",
            stocks.size(), INVEST_STYLES.size(), totalTasks);

        // ... 现有诊断逻辑
    }
    
    /**
     * 确保K线数据完整性
     * 
     * @return 新采集的股票数量
     */
    private int ensureDataComplete(Market market) {
        try {
            // DataCollector.collectAll() 会自动增量更新
            // 只采集缺失或过期的数据
            return dataCollector.collectAll();
        } catch (Exception e) {
            LOG.error("Failed to ensure data completeness: {}", e.getMessage());
            return 0;
        }
    }
    
    /**
     * 诊断单只股票（带重试）
     */
    private void diagnoseStock(String code, Market market, String style) {
        try {
            DiagnosisResult result = analyseGraph.diagnose(code, market, null, style);
            diagnosisStore.save(result, market, style);
            LOG.info("Diagnosed {}/{}: {}", code, style, result.decision());
            
        } catch (Exception e) {
            // 检查是否是数据缺失导致的
            if (isDataMissingError(e)) {
                LOG.warn("Data missing for {}, attempting to collect...", code);
                
                try {
                    // 立即采集该股票数据
                    dataCollector.collectOne(code);
                    
                    // 重试诊断
                    LOG.info("Retrying diagnosis for {}/{}", code, style);
                    DiagnosisResult result = analyseGraph.diagnose(code, market, null, style);
                    diagnosisStore.save(result, market, style);
                    LOG.info("Retry successful for {}/{}", code, style);
                    
                } catch (Exception retryError) {
                    LOG.error("Retry failed for {}/{}: {}", 
                        code, style, retryError.getMessage());
                }
            } else {
                LOG.error("Failed to diagnose {}/{}: {}", code, style, e.getMessage());
            }
        }
    }
    
    /**
     * 判断是否是数据缺失错误
     */
    private boolean isDataMissingError(Exception e) {
        String msg = e.getMessage();
        return msg != null && (
            msg.contains("no K-line") || 
            msg.contains("data not found") ||
            msg.contains("insufficient data")
        );
    }
}
```

#### 2. MarketDataBootstrapService增强

```java
public class MarketDataBootstrapService {
    
    /**
     * 检查并自动补全（启动时调用）
     */
    public void checkAndBootstrap(Market market) {
        BootstrapStatus status = getStatus(market);

        LOG.info("Market data status for {}:", market);
        LOG.info("  Stock list: {} stocks", status.totalStocks());
        LOG.info("  K-line: {}/{} ({:.1f}%)",
            status.klineReady(), status.totalStocks(), status.klineProgress());

        if (status.totalStocks() == 0) {
            LOG.warn("No stocks in watchlist, running full bootstrap...");
            bootstrapAll(market);
        } else if (status.klineProgress() < 80.0) {
            LOG.warn("K-line coverage only {:.1f}%, collecting data...",
                status.klineProgress());
            // 增量采集
            dataCollector.collectAll();
        } else {
            LOG.info("Market data is sufficient: {:.1f}% coverage",
                status.klineProgress());
        }
    }
}
```

#### 3. 定时任务顺序调整

```java
@Scheduled(cron = "0 0 2 * * *") // 每天凌晨2点
public void dailyDataAndDiagnosis() {
    // 1. 先更新数据
    LOG.info("Step 1: Updating market data...");
    dataCollector.collectAll();
    
    // 2. 再批量诊断
    LOG.info("Step 2: Starting batch diagnosis...");
    batchDiagnosisService.diagnoseAllStocksAllStyles(Market.CN);
}
```

---

## 📊 流程对比

### 修改前
```
批量诊断
  ↓
遍历股票
  ↓
诊断 → 失败（数据缺失）❌
  ↓
跳过
```

### 修改后
```
批量诊断
  ↓
数据完整性检查
  ↓
发现100只股票数据缺失
  ↓
DataCollector.collectAll() → 采集100只
  ↓
数据完整
  ↓
开始诊断 → 成功 ✅
```

---

## 🎯 实施步骤

1. **BatchDiagnosisService添加DataCollector依赖**（0.1天）
2. **添加ensureDataComplete()方法**（0.1天）
3. **添加诊断失败重试逻辑**（0.1天）
4. **测试验证**（0.1天）

**总计：0.4天**

---

## ✅ 优势

1. **自动化**: 无需手动干预
2. **智能**: 只采集缺失的数据
3. **可靠**: 诊断前确保数据完整
4. **容错**: 失败自动重试
5. **高效**: 增量采集，避免重复

---

要立即实施吗？
