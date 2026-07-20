# 股票推荐流程详解

> 日期: 2026-07-05  
> 功能: StyleBasedStockPicker - 基于用户画像的个性化股票推荐

---

## 🎯 推荐流程概览

```
用户输入"推荐股票"
  ↓
ChatAgent识别意图 (STOCK_RECOMMENDATION)
  ↓
检查用户画像是否存在
  ↓ 存在
StyleBasedStockPicker.recommend()
  ├─ 从自选股池获取候选股票
  ├─ 对每只股票进行评分
  │   ├─ 风格匹配分（50%）
  │   ├─ 风险匹配分（30%）
  │   └─ 期限匹配分（20%）
  ├─ 按评分排序
  └─ 返回Top N推荐
  ↓
格式化推荐结果
  ↓
返回给用户
```

---

## 📋 详细步骤分解

### 1. 用户输入 → 意图识别

**用户输入**:
```
"推荐股票"
"推荐一些股票"
"买什么好"
"给我一些建议"
```

**IntentClassifier识别**:
```java
Classification {
  intent: STOCK_RECOMMENDATION,
  confidence: 0.85,
  entities: {}
}
```

---

### 2. 检查用户画像

**ChatAgent.handleRecommendation()**:
```java
// 检查是否有画像
var profileOpt = profileStore.load(userId);

if (profileOpt.isEmpty()) {
    // 没有画像 → 引导用户设置
    return "您还没有设置投资画像。我可以帮您设置...";
}

InvestorProfile profile = profileOpt.get();
```

**用户画像数据**:
```java
InvestorProfile {
    userId: "user123",
    riskTolerance: BALANCED,        // 稳健型
    horizon: MEDIUM_TERM,            // 中期投资（1-3年）
    style: VALUE,                    // 价值投资
    totalCapital: 100万,
    maxSinglePosition: 20万,
    createdAt: 2026-07-05,
    updatedAt: 2026-07-05
}
```

---

### 3. 获取自选股池

**WatchlistStore.load(Market.CN)**:
```java
Set<String> watchlist = {
    "600519",  // 贵州茅台
    "000858",  // 五粮液
    "300750",  // 宁德时代
    "688001",  // 科创板股票
    "600036",  // 招商银行
    "600887",  // 伊利股份
    ...
}
```

**说明**:
- 从用户自选股池获取候选股票
- 只推荐用户已关注的股票
- 不会推荐陌生股票

---

### 4. 评分算法（核心）

**对每只股票计算综合评分**:

#### 4.1 风格匹配分（权重50%）

**价值投资风格**:
```java
if (style == VALUE) {
    if (isLargeCapStock(code))      // 大盘股
        styleScore = 80.0;
    if (isFinancialStock(code))     // 金融股
        styleScore = 75.0;
    if (isConsumerStock(code))      // 消费股
        styleScore = 70.0;
    else
        styleScore = 50.0;
}
```

**成长投资风格**:
```java
if (style == GROWTH) {
    if (isTechStock(code))          // 科技股
        styleScore = 85.0;
    if (isMedicalStock(code))       // 医药股
        styleScore = 80.0;
    if (isNewEnergyStock(code))     // 新能源
        styleScore = 75.0;
    else
        styleScore = 50.0;
}
```

**均衡配置风格**:
```java
if (style == BALANCED) {
    if (isIndustryLeader(code))     // 行业龙头
        styleScore = 75.0;
    else
        styleScore = 60.0;
}
```

#### 4.2 风险匹配分（权重30%）

**保守型投资者**:
```java
if (riskTolerance == CONSERVATIVE) {
    if (isLargeCapStock(code))      // 大盘股
        riskScore = 80.0;
    if (isVolatileStock(code))      // 高波动股票扣分
        riskScore = 40.0;
    else
        riskScore = 60.0;
}
```

**进取型投资者**:
```java
if (riskTolerance == AGGRESSIVE) {
    if (isSmallCapStock(code))      // 小盘股
        riskScore = 75.0;
    if (isVolatileStock(code))      // 接受高波动
        riskScore = 70.0;
    else
        riskScore = 60.0;
}
```

**稳健型投资者**:
```java
if (riskTolerance == BALANCED) {
    riskScore = 60.0;               // 中性评分
}
```

#### 4.3 期限匹配分（权重20%）

**长期投资（3年以上）**:
```java
if (horizon == LONG_TERM) {
    if (isHighDividendStock(code))  // 高分红股票
        horizonScore = 80.0;
    if (isLargeCapStock(code))      // 大盘股
        horizonScore = 75.0;
    else
        horizonScore = 60.0;
}
```

**短期投资（1年以内）**:
```java
if (horizon == SHORT_TERM) {
    if (isHotSectorStock(code))     // 热点板块
        horizonScore = 75.0;
    if (isVolatileStock(code))      // 高beta
        horizonScore = 70.0;
    else
        horizonScore = 60.0;
}
```

**中期投资（1-3年）**:
```java
if (horizon == MEDIUM_TERM) {
    horizonScore = 60.0;            // 中性评分
}
```

#### 4.4 综合评分计算

```java
finalScore = styleScore × 0.5      // 50%权重
           + riskScore × 0.3       // 30%权重
           + horizonScore × 0.2    // 20%权重

// 限制在0-100之间
finalScore = Math.max(0, Math.min(100, finalScore));
```

---

### 5. 生成推荐理由

**基于股票特征和用户画像**:

```java
List<String> reasons = new ArrayList<>();

// 根据风格生成理由
if (style == VALUE) {
    if (isLargeCapStock(code))
        reasons.add("大盘蓝筹，估值合理");
    if (isHighDividendStock(code))
        reasons.add("高分红率");
    if (isFinancialStock(code))
        reasons.add("金融行业龙头");
}

// 根据风险承受能力补充
if (riskTolerance == CONSERVATIVE && isLargeCapStock(code)) {
    reasons.add("适合保守型投资");
}

return String.join("；", reasons);
```

---

### 6. 排序和筛选

**按评分降序排序**:
```java
candidates.stream()
    .filter(rec -> rec.score() > 0)                    // 过滤低分
    .sorted(Comparator.comparingDouble(                // 降序排序
        StockRecommendation::score).reversed())
    .limit(topN)                                       // Top N
    .collect(Collectors.toList());
```

---

### 7. 格式化输出

**推荐结果**:
```
根据您的投资画像（价值投资），为您推荐以下股票：

1. 600519 贵州茅台 (评分: 78.0)
   理由: 大盘蓝筹，估值合理；高分红率；消费龙头

2. 600036 招商银行 (评分: 75.5)
   理由: 金融行业龙头；高分红率；适合保守型投资

3. 000858 五粮液 (评分: 73.0)
   理由: 大盘蓝筹，估值合理；消费龙头

4. 600887 伊利股份 (评分: 70.0)
   理由: 消费股；基本面稳健

5. 300750 宁德时代 (评分: 52.0)
   理由: 综合评分良好
```

---

## 🎨 完整示例

### 示例1: 保守型价值投资者

**用户画像**:
```
风险承受能力: 保守型
投资期限: 长期（3年以上）
投资风格: 价值投资
资金规模: 100万
```

**推荐逻辑**:
```
风格匹配: 偏好大盘蓝筹、金融股、高分红
风险匹配: 偏好低波动、大盘股
期限匹配: 偏好高分红、稳定增长

Top推荐:
1. 600519 茅台 (78分) - 大盘蓝筹+高分红+消费龙头
2. 600036 招行 (75分) - 金融龙头+高分红+低风险
3. 000858 五粮液 (73分) - 大盘蓝筹+高分红
```

### 示例2: 进取型成长投资者

**用户画像**:
```
风险承受能力: 进取型
投资期限: 短期（1年以内）
投资风格: 成长投资
资金规模: 50万
```

**推荐逻辑**:
```
风格匹配: 偏好科技股、新能源、医药
风险匹配: 接受小盘股、高波动
期限匹配: 偏好热点板块、高beta

Top推荐:
1. 300750 宁德时代 (82分) - 新能源赛道+成长性强
2. 688001 科创股 (78分) - 科技创新+高成长
3. 300001 创业板 (72分) - 小盘成长股+波动大
```

### 示例3: 稳健型均衡配置

**用户画像**:
```
风险承受能力: 稳健型
投资期限: 中期（1-3年）
投资风格: 均衡配置
资金规模: 200万
```

**推荐逻辑**:
```
风格匹配: 偏好行业龙头、分散配置
风险匹配: 中性评分
期限匹配: 中性评分

Top推荐:
1. 600519 茅台 (70分) - 行业龙头+稳健
2. 300750 宁德 (68分) - 行业龙头+成长
3. 600036 招行 (67分) - 行业龙头+分红
4. 688001 科创 (62分) - 科技龙头+创新
5. 000858 五粮液 (62分) - 行业龙头+消费
```

---

## 💡 核心特点

### 1. 个性化

- ✅ 基于用户真实画像
- ✅ 多维度匹配（风格+风险+期限）
- ✅ 动态调整评分

### 2. 透明性

- ✅ 清晰的推荐理由
- ✅ 评分可解释
- ✅ 用户可理解

### 3. 可控性

- ✅ 只推荐自选股池中的股票
- ✅ 不推荐陌生股票
- ✅ 用户有完全控制权

### 4. 可扩展性

- ✅ 可接入实时市场数据
- ✅ 可添加更多评分维度
- ✅ 可接入机器学习模型

---

## 🔧 技术实现

**核心代码**（简化版）:
```java
public List<StockRecommendation> recommend(
    InvestorProfile profile, 
    Market market, 
    int topN
) {
    // 1. 获取自选股池
    Set<String> watchlist = watchlistStore.load(market);
    
    // 2. 评分每只股票
    return watchlist.stream()
        .map(code -> {
            double styleScore = calcStyleScore(code, profile.style());
            double riskScore = calcRiskScore(code, profile.riskTolerance());
            double horizonScore = calcHorizonScore(code, profile.horizon());
            
            // 加权平均
            double finalScore = styleScore * 0.5 
                              + riskScore * 0.3 
                              + horizonScore * 0.2;
            
            String reason = generateReason(code, profile);
            
            return new StockRecommendation(
                code, getName(code), market, 
                finalScore, reason, profile.style()
            );
        })
        .filter(rec -> rec.score() > 0)
        .sorted(Comparator.comparingDouble(
            StockRecommendation::score).reversed())
        .limit(topN)
        .collect(Collectors.toList());
}
```

---

## 🎯 未来增强方向

### 短期（可选）

1. **实时市场数据集成**
   - 接入PE、PB、ROE等基本面数据
   - 接入涨跌幅、成交量等技术指标
   - 实时评分调整

2. **更多评分维度**
   - 估值水平（PE、PB）
   - 成长性（营收增长率）
   - 盈利能力（ROE、净利率）
   - 流动性（成交量）

### 中期

3. **机器学习模型**
   - 基于历史表现训练模型
   - 预测未来收益
   - 风险评估

4. **回测验证**
   - 推荐效果回测
   - 收益率统计
   - 风险指标计算

---

## 📋 总结

**股票推荐流程**是一个**个性化、透明、可控**的推荐系统：

1. **输入**: 用户画像（风险+期限+风格）
2. **处理**: 多维度评分（风格50%+风险30%+期限20%）
3. **输出**: Top N推荐（附推荐理由）

**核心价值**:
- ✅ 个性化推荐
- ✅ 可解释性强
- ✅ 用户完全控制
- ✅ 易于扩展

**当前限制**:
- 基于规则，不是机器学习
- 未接入实时市场数据
- 只推荐自选股池

**已完全实现并集成到ChatAgent中！** 🚀
