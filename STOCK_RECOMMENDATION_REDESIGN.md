# 股票推荐系统完整设计方案

> 分析日期: 2026-07-05  
> 核心问题: 推荐需要基于按风格诊断的结果

---

## 🎯 核心问题分析

### 当前问题

**问题1: 没有使用诊断结果**
- 当前仅基于股票代码模式（600xxx、300xxx）评分
- 未使用DiagnosisResult（decision、confidence、reasoning）

**问题2: 同一股票，不同风格的诊断结果不同**
```
600519 贵州茅台:
  - valueContrarian风格 → BUY (85%置信度)
  - momentum风格 → HOLD (60%置信度)
  - garp风格 → UNDERWEIGHT (45%置信度)
```

**问题3: 推荐需要诊断数据支撑**
- 价值投资用户 → 推荐BUY决策的股票
- 趋势投资用户 → 推荐OVERWEIGHT决策的股票
- 不能推荐未诊断的股票

---

## 🏗️ 完整架构设计

### 整体流程

```
┌─────────────────────────────────────────────────┐
│ 1. 股票池构建（离线批处理）                        │
└─────────────────────────────────────────────────┘
    ↓
  自选股池 (CN市场: 5000+股票)
    ↓
┌─────────────────────────────────────────────────┐
│ 2. 多风格批量诊断（定时任务）                      │
└─────────────────────────────────────────────────┘
    ↓
  对每只股票 × 4种风格进行诊断:
    - valueContrarian (价值逆向)
    - garp (成长合理价)
    - momentum (趋势动量)
    - quant (量化)
    ↓
  存储到 DiagnosisStore
    - {ticker}_{style}_{date}.json
    ↓
┌─────────────────────────────────────────────────┐
│ 3. 用户请求推荐（在线查询）                        │
└─────────────────────────────────────────────────┘
    ↓
  获取用户画像 → 映射到投资风格
  (VALUE → valueContrarian)
    ↓
  从DiagnosisStore查询该风格下的诊断结果
    ↓
  筛选 + 排序 + 返回Top N
```

---

## 📊 数据模型设计

### 1. DiagnosisResult存储

**当前**: `{ticker}_{date}.json`  
**改进**: `{ticker}_{style}_{date}.json`

```java
// 存储路径示例
~/.freeway-agent/diagnosis/CN/
  ├── 600519_valueContrarian_2026-07-05.json
  ├── 600519_momentum_2026-07-05.json
  ├── 600519_garp_2026-07-05.json
  ├── 600519_quant_2026-07-05.json
  ├── 000858_valueContrarian_2026-07-05.json
  └── ...
```

**DiagnosisResult内容**:
```json
{
  "ticker": "600519",
  "investStyle": "valueContrarian",
  "date": "2026-07-05",
  "decision": "BUY",
  "confidence": 0.85,
  "reasoning": "...",
  "analystReports": [...],
  "position": 15
}
```

### 2. 诊断索引（快速查询）

**DiagnosisIndex.json** (内存缓存):
```json
{
  "valueContrarian": {
    "600519": {
      "decision": "BUY",
      "confidence": 0.85,
      "date": "2026-07-05",
      "position": 15
    },
    "000858": {
      "decision": "OVERWEIGHT",
      "confidence": 0.78,
      "date": "2026-07-05",
      "position": 12
    }
  },
  "momentum": {
    "600519": {
      "decision": "HOLD",
      "confidence": 0.60,
      ...
    }
  }
}
```

---

## 🔧 核心组件实现

### 1. BatchDiagnosisService（批量诊断）

```java
public class BatchDiagnosisService {
    
    private final AnalyseGraph analyseGraph;
    private final DiagnosisStore diagnosisStore;
    private final WatchlistStore watchlistStore;
    
    /**
     * 批量诊断所有自选股 × 所有风格
     */
    public void diagnoseAllStocksAllStyles(Market market) {
        Set<String> stocks = watchlistStore.load(market);
        List<String> styles = List.of(
            "valueContrarian", "garp", "momentum", "quant"
        );
        
        LOG.info("Starting batch diagnosis: {} stocks × {} styles = {} tasks",
            stocks.size(), styles.size(), stocks.size() * styles.size());
        
        int completed = 0;
        int total = stocks.size() * styles.size();
        
        for (String code : stocks) {
            for (String style : styles) {
                try {
                    // 检查是否已有当天诊断
                    if (diagnosisStore.existsToday(code, market, style)) {
                        LOG.debug("Skip {}/{}: already diagnosed today", code, style);
                        completed++;
                        continue;
                    }
                    
                    // 执行诊断
                    DiagnosisResult result = analyseGraph.diagnose(
                        code, market, null, style
                    );
                    
                    // 保存结果
                    diagnosisStore.save(result, market, style);
                    
                    completed++;
                    LOG.info("Diagnosed {}/{}: {} ({}/{} completed)",
                        code, style, result.decision(), completed, total);
                    
                    // 限流：避免API过载
                    Thread.sleep(1000);
                    
                } catch (Exception e) {
                    LOG.error("Failed to diagnose {}/{}: {}", 
                        code, style, e.getMessage());
                }
            }
        }
        
        LOG.info("Batch diagnosis completed: {}/{} tasks", completed, total);
    }
    
    /**
     * 增量诊断：仅诊断新增的股票
     */
    public void diagnoseIncrementalStocks(Market market) {
        Set<String> allStocks = watchlistStore.load(market);
        Set<String> diagnosedStocks = diagnosisStore.listDiagnosedStocks(market);
        
        Set<String> newStocks = new HashSet<>(allStocks);
        newStocks.removeAll(diagnosedStocks);
        
        LOG.info("Incremental diagnosis: {} new stocks", newStocks.size());
        
        for (String code : newStocks) {
            diagnoseAllStylesForStock(code, market);
        }
    }
    
    /**
     * 刷新诊断：更新过期的诊断结果
     */
    public void refreshStaleDiagnosis(Market market, int maxAgeDays) {
        LocalDate cutoff = LocalDate.now().minusDays(maxAgeDays);
        
        List<DiagnosisKey> stale = diagnosisStore.findStaleDiagnosis(
            market, cutoff
        );
        
        LOG.info("Refreshing {} stale diagnosis results", stale.size());
        
        for (DiagnosisKey key : stale) {
            try {
                DiagnosisResult result = analyseGraph.diagnose(
                    key.code(), key.market(), null, key.style()
                );
                diagnosisStore.save(result, key.market(), key.style());
                
            } catch (Exception e) {
                LOG.error("Failed to refresh {}: {}", key, e.getMessage());
            }
        }
    }
}
```

### 2. DiagnosisStore扩展

```java
public class DiagnosisStore {
    
    /**
     * 保存诊断结果（按风格）
     */
    public void save(DiagnosisResult result, Market market, String style) {
        String filename = String.format("%s_%s_%s.json",
            result.ticker(), style, result.date());
        Path path = diagnosisDir.resolve(market.name()).resolve(filename);
        
        // 写入文件
        Files.writeString(path, JsonUtils.stringify(result));
        
        // 更新索引
        diagnosisIndex.put(market, result.ticker(), style, result);
    }
    
    /**
     * 查询特定风格的诊断结果
     */
    public Optional<DiagnosisResult> load(
        String code, Market market, String style
    ) {
        // 先查索引
        DiagnosisResult cached = diagnosisIndex.get(market, code, style);
        if (cached != null && isFresh(cached)) {
            return Optional.of(cached);
        }
        
        // 从磁盘加载
        String pattern = String.format("%s_%s_*.json", code, style);
        List<Path> files = findFiles(market, pattern);
        
        if (files.isEmpty()) {
            return Optional.empty();
        }
        
        // 返回最新的
        Path latest = files.get(0);
        DiagnosisResult result = JsonUtils.parse(
            Files.readString(latest), DiagnosisResult.class
        );
        
        // 更新索引
        diagnosisIndex.put(market, code, style, result);
        
        return Optional.of(result);
    }
    
    /**
     * 批量查询：获取某风格下的所有诊断结果
     */
    public List<DiagnosisResult> loadByStyle(Market market, String style) {
        List<DiagnosisResult> results = new ArrayList<>();
        
        // 从索引快速查询
        Map<String, DiagnosisResult> styleResults = 
            diagnosisIndex.getByStyle(market, style);
        
        if (styleResults != null) {
            return new ArrayList<>(styleResults.values());
        }
        
        // 从磁盘扫描
        String pattern = String.format("*_%s_*.json", style);
        List<Path> files = findFiles(market, pattern);
        
        for (Path file : files) {
            try {
                DiagnosisResult result = JsonUtils.parse(
                    Files.readString(file), DiagnosisResult.class
                );
                results.add(result);
            } catch (Exception e) {
                LOG.error("Failed to load {}: {}", file, e.getMessage());
            }
        }
        
        return results;
    }
    
    /**
     * 检查今天是否已诊断
     */
    public boolean existsToday(String code, Market market, String style) {
        String today = LocalDate.now().toString();
        String filename = String.format("%s_%s_%s.json", code, style, today);
        Path path = diagnosisDir.resolve(market.name()).resolve(filename);
        return Files.exists(path);
    }
}
```

### 3. StyleBasedStockPicker重构

```java
public class StyleBasedStockPicker {
    
    private final DiagnosisStore diagnosisStore;
    private final StyleMatcher styleMatcher;
    
    /**
     * 推荐股票（基于诊断结果）
     */
    public List<StockRecommendation> recommend(
        InvestorProfile profile, 
        Market market, 
        int topN
    ) {
        // 1. 获取用户风格对应的投资风格
        String investStyle = styleMatcher.mapToStyleId(profile.style());
        
        LOG.info("Recommending for user {} with style {} (investStyle: {})",
            profile.userId(), profile.style(), investStyle);
        
        // 2. 从DiagnosisStore加载该风格下的所有诊断结果
        List<DiagnosisResult> diagnosisResults = 
            diagnosisStore.loadByStyle(market, investStyle);
        
        if (diagnosisResults.isEmpty()) {
            LOG.warn("No diagnosis results found for style: {}", investStyle);
            return Collections.emptyList();
        }
        
        // 3. 筛选 + 评分 + 排序
        return diagnosisResults.stream()
            .filter(r -> isRecommendable(r, profile))     // 筛选
            .map(r -> evaluate(r, profile))                // 评分
            .sorted(Comparator.comparingDouble(            // 排序
                StockRecommendation::score).reversed())
            .limit(topN)
            .collect(Collectors.toList());
    }
    
    /**
     * 判断是否可推荐
     */
    private boolean isRecommendable(
        DiagnosisResult result, 
        InvestorProfile profile
    ) {
        // 1. 决策过滤
        Decision decision = result.decision();
        
        switch (profile.riskTolerance()) {
            case CONSERVATIVE:
                // 保守型：只推荐BUY和OVERWEIGHT
                return decision == Decision.BUY || 
                       decision == Decision.OVERWEIGHT;
                       
            case AGGRESSIVE:
                // 进取型：推荐BUY、OVERWEIGHT、HOLD
                return decision != Decision.SELL && 
                       decision != Decision.UNDERWEIGHT;
                       
            case BALANCED:
                // 稳健型：推荐BUY、OVERWEIGHT
                return decision == Decision.BUY || 
                       decision == Decision.OVERWEIGHT;
        }
        
        return false;
    }
    
    /**
     * 评分（基于诊断结果 + 用户画像）
     */
    private StockRecommendation evaluate(
        DiagnosisResult result, 
        InvestorProfile profile
    ) {
        // 基础分：来自诊断置信度
        double baseScore = result.confidence().doubleValue() * 100;
        
        // 决策加权
        double decisionWeight = getDecisionWeight(
            result.decision(), profile.riskTolerance()
        );
        
        // 仓位加权
        double positionWeight = result.position().doubleValue() / 100.0;
        
        // 综合评分
        double finalScore = baseScore * 0.6           // 置信度权重60%
                          + decisionWeight * 0.3     // 决策权重30%
                          + positionWeight * 100 * 0.1; // 仓位权重10%
        
        // 生成推荐理由
        String reason = generateReason(result, profile);
        
        return new StockRecommendation(
            result.ticker(),
            result.tickerName(),
            Market.CN,
            finalScore,
            reason,
            profile.style()
        );
    }
    
    /**
     * 决策权重
     */
    private double getDecisionWeight(
        Decision decision, 
        RiskTolerance risk
    ) {
        return switch (decision) {
            case BUY -> risk == RiskTolerance.AGGRESSIVE ? 100.0 : 90.0;
            case OVERWEIGHT -> 80.0;
            case HOLD -> 60.0;
            case UNDERWEIGHT -> 40.0;
            case SELL -> 20.0;
        };
    }
    
    /**
     * 生成推荐理由
     */
    private String generateReason(
        DiagnosisResult result, 
        InvestorProfile profile
    ) {
        List<String> reasons = new ArrayList<>();
        
        // 决策理由
        reasons.add(String.format("决策: %s (置信度: %.1f%%)",
            result.decision().name(), 
            result.confidence().doubleValue() * 100));
        
        // 仓位建议
        if (result.position().doubleValue() > 0) {
            reasons.add(String.format("建议仓位: %.0f%%", 
                result.position().doubleValue()));
        }
        
        // 诊断摘要
        if (result.reasoning() != null && !result.reasoning().isBlank()) {
            String summary = result.reasoning().substring(0, 
                Math.min(50, result.reasoning().length()));
            reasons.add(summary);
        }
        
        return String.join(" | ", reasons);
    }
}
```

---

## ⏰ 定时任务设计

### 1. 诊断调度策略

```java
@Component
public class DiagnosisScheduler {
    
    /**
     * 每日批量诊断
     * 
     * 执行时间: 每天凌晨2:00
     * 策略: 诊断所有自选股 × 所有风格
     */
    @Scheduled(cron = "0 0 2 * * *")
    public void dailyBatchDiagnosis() {
        LOG.info("Starting daily batch diagnosis");
        batchDiagnosisService.diagnoseAllStocksAllStyles(Market.CN);
    }
    
    /**
     * 增量诊断
     * 
     * 执行时间: 每4小时
     * 策略: 仅诊断新增的股票
     */
    @Scheduled(cron = "0 0 */4 * * *")
    public void incrementalDiagnosis() {
        LOG.info("Starting incremental diagnosis");
        batchDiagnosisService.diagnoseIncrementalStocks(Market.CN);
    }
    
    /**
     * 刷新过期诊断
     * 
     * 执行时间: 每周日凌晨3:00
     * 策略: 更新7天前的诊断结果
     */
    @Scheduled(cron = "0 0 3 * * SUN")
    public void refreshStaleDiagnosis() {
        LOG.info("Starting stale diagnosis refresh");
        batchDiagnosisService.refreshStaleDiagnosis(Market.CN, 7);
    }
}
```

### 2. 执行时间估算

**假设**:
- 自选股池: 100只股票
- 投资风格: 4种
- 单次诊断耗时: 30秒（包含LLM调用）

**计算**:
```
总任务数 = 100 × 4 = 400次诊断
总耗时 = 400 × 30秒 = 12000秒 ≈ 3.3小时
```

**优化策略**:
1. 并行执行（5线程）: 3.3小时 / 5 = 40分钟
2. 增量诊断: 仅诊断新增股票
3. 缓存复用: 7天内不重复诊断

---

## 📊 数据量估算

### 存储空间

```
单个诊断结果: 约10KB
100只股票 × 4种风格 × 10KB = 4MB

保留30天历史:
4MB × 30天 = 120MB
```

### 查询性能

```
内存索引:
100只股票 × 4种风格 = 400条记录
查询时间: O(1) ～ 1ms

磁盘扫描:
400个文件 × 10KB = 4MB
读取时间: ～100ms
```

---

## 🎯 实施方案

### Phase 1: 存储层改造（1天）

1. ✅ DiagnosisStore扩展
   - 支持按风格存储
   - 批量查询接口
   - 内存索引优化

2. ✅ DiagnosisResult扩展
   - 添加investStyle字段

### Phase 2: 批量诊断服务（1天）

1. ✅ BatchDiagnosisService实现
2. ✅ 定时任务配置
3. ✅ 错误处理和重试

### Phase 3: 推荐逻辑重构（0.5天）

1. ✅ StyleBasedStockPicker重构
2. ✅ 基于诊断结果的评分算法
3. ✅ 测试验证

### Phase 4: 首次全量诊断（手动执行）

1. 执行批量诊断
2. 验证数据完整性
3. 建立索引

---

## 🎯 总结

**核心要点**:

1. **分风格存储**: `{ticker}_{style}_{date}.json`
2. **批量诊断**: 定时任务补全所有股票×风格
3. **查询优化**: 内存索引 + 磁盘持久化
4. **推荐逻辑**: 基于诊断结果（decision + confidence + position）
5. **增量更新**: 仅诊断新增股票，避免重复

**工作量**: 2.5天

**立即开始？**
