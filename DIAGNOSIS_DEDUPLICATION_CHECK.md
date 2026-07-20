# 诊断重复检查机制说明

> 日期: 2026-07-05  
> 问题: 股票诊断重复检查机制是否完善

---

## ✅ 已实现的检查机制

### 1. existsToday() - 当天诊断检查

**DiagnosisStoreV2.existsToday()**:
```java
public boolean existsToday(String code, Market market, String investStyle) {
    String today = LocalDate.now().format(DateTimeFormatter.ISO_DATE);
    Optional<Map<String, Object>> latest = loadLatest(code, market, investStyle);
    return latest.isPresent() && today.equals(latest.get().get("date"));
}
```

**检查内容**:
- 是否有当天的诊断记录
- 按股票代码 + 市场 + 投资风格检查
- 每只股票每种风格每天只诊断一次

---

## 🎯 BatchDiagnosisService 使用情况

### 批量诊断
```java
// 检查是否已有当天诊断
if (diagnosisStore.existsToday(code, market, style)) {
    LOG.debug("Skip {}/{}: already diagnosed today", code, style);
    skipped.incrementAndGet();
    return; // 跳过
}

// 执行诊断
DiagnosisResult result = analyseGraph.diagnose(code, market, null, style);
diagnosisStore.save(result, market, style);
```

### 增量诊断
```java
for (String code : allStocks) {
    boolean needsDiagnosis = false;
    
    // 检查是否所有风格都已诊断
    for (String style : INVEST_STYLES) {
        if (!diagnosisStore.existsToday(code, market, style)) {
            needsDiagnosis = true;
            break;
        }
    }
    
    if (needsDiagnosis) {
        diagnoseAllStylesForStock(code, market);
    }
}
```

---

## 📊 诊断记录信息

**存储内容**:
```json
{
  "code": "600519",
  "name": "贵州茅台",
  "date": "2026-07-05",
  "decision": "BUY",
  "confidence": 85,
  "position": 15,
  "timestamp": "2026-07-05T10:30:00Z",
  "reasoning": "...",
  "investStyle": "valueContrarian"
}
```

**包含信息**:
- ✅ 股票代码
- ✅ 诊断日期
- ✅ 诊断时间戳
- ✅ 投资风格
- ✅ 诊断结果

---

## 🔍 查询诊断历史

### loadRecent() - 查询最近N次诊断

```java
// 查询某股票某风格的最近N次诊断
List<Map<String, Object>> history = 
    diagnosisStore.loadRecent(code, market, investStyle, limit);

// 返回结果（按时间倒序）
[
  {"date": "2026-07-05", "decision": "BUY", ...},
  {"date": "2026-07-04", "decision": "OVERWEIGHT", ...},
  {"date": "2026-07-03", "decision": "HOLD", ...}
]
```

---

## ✅ 完善性评估

### 已实现
- ✅ 是否诊断过（existsToday）
- ✅ 诊断时间（date + timestamp）
- ✅ 诊断次数（loadRecent可查询历史）
- ✅ 避免重复诊断（当天检查）
- ✅ 按风格独立检查

### 优点
1. **避免浪费**: 每只股票每种风格每天只诊断一次
2. **增量更新**: 只诊断新增股票或新风格
3. **历史追溯**: 可查询历史诊断记录
4. **进度统计**: 实时统计已完成/跳过/失败

### 统计信息
```java
BatchDiagnosisStatus status = batchService.getStatus(Market.CN);
// totalStocks: 5000
// totalStyles: 4
// totalTasks: 20000
// completed: 18500 (已诊断)
// pending: 1500 (待诊断)
```

---

## 📈 执行流程

```
批量诊断启动
  ↓
遍历所有股票×风格 (5000×4 = 20000)
  ↓
对每个任务:
  ├─ 检查 existsToday(code, market, style)
  ├─ 已存在 → 跳过 (skipped++)
  └─ 不存在 → 执行诊断 → 保存
  ↓
统计结果:
  - 已诊断: 18500
  - 跳过: 1200
  - 失败: 300
  - 总计: 20000
```

---

## 🎯 总结

**诊断重复检查机制完善**:

✅ **是否诊断过**: existsToday() 检查  
✅ **诊断过几次**: loadRecent() 查询历史  
✅ **什么时间诊断**: date + timestamp 字段  
✅ **避免重复**: 当天诊断自动跳过  
✅ **统计追踪**: 实时进度和状态查询  

**机制完善，无需额外修改！**
