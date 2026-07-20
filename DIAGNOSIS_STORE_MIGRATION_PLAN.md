# DiagnosisStore 退役评估与迁移计划

> 评估时间: 2026-07-05

---

## 📊 V2 与 V1 能力对比

| 能力 | V1 | V2 增强后 |
|------|----|----------|
| `save(result, market)` | ✅ | ✅ (默认valueContrarian风格) |
| `save(result, market, style)` | ❌ | ✅ |
| `query(code, limit)` | ✅ | ✅ (扫描所有风格文件) |
| `queryRange(from, to, limit)` | ✅ | ✅ (扫描所有风格文件) |
| `loadByStyle(market, style, limit)` | ❌ | ✅ |
| `loadLatest(code, market, style)` | ❌ | ✅ |
| `existsToday(code, market, style)` | ❌ | ✅ |
| 按风格分文件存储 | ❌ | ✅ |
| 推荐系统支持 | ❌ | ✅ |
| ChatGPT当日已诊检查 | ❌ | ✅ |

---

## 🔧 替换工作量

### 涉及文件（9个Handler，3个路由）

| 文件 | 当前注入 | 改后注入 | 工作量 |
|------|---------|---------|-------|
| `AnalysisCnDiagnosisHandlers.Diagnose` | `DiagnosisStore` | `DiagnosisStoreV2` | 0.1天 |
| `AnalysisCnDiagnosisHandlers.DiagnoseStream` | `DiagnosisStore` | `DiagnosisStoreV2` | 0.1天 |
| `AnalysisDiagnosisHandlers.ReRun` | `DiagnosisStore` | `DiagnosisStoreV2` | 0.1天 |
| `AnalysisHistoryHandlers.History` | `DiagnosisStore` | `DiagnosisStoreV2` | 0.1天 |
| `AnalysisHistoryHandlers.HistoryRange` | `DiagnosisStore` | `DiagnosisStoreV2` | 0.1天 |
| `AnalysisMarketHandlers.*` | `DiagnosisStore` | `DiagnosisStoreV2` | 0.1天 |
| `AnalysisOpsHandlers.*` | `DiagnosisStore` | `DiagnosisStoreV2` | 0.1天 |

**总计：0.7天**

---

## 📈 退役ROI

### 收益

1. **减少1个类**：-124行代码
2. **统一存储**：诊断数据不再散落在两个位置
3. **按风格分文件**：查询更快（单文件变小）
4. **避免双写**：用户主动诊断直接写入V2，不用额外写V1
5. **ChatAgent可直接查**：当日诊断记录立即可见

### 成本

1. **9个Handler改注入**：0.7天
2. **数据迁移**：V1→V2历史数据迁移脚本（可选）
3. **回退风险**：新版回退需保留V1

### 结论：✅ 值得做，建议立即实施

推荐使用**渐进式迁移**方案：
- 改注入不删V1（可回退）
- 运行1周验证无问题
- 再删除V1

---

## 🎯 实施计划

**Phase 1（0.3天）**:
1. ✅ V2已增强：`query()`、`queryRange()`、`save(result, market)` → 已完成
2. 🔲 改`Diagnose`/`DiagnoseStream` handler注入为V2
3. 🔲 运行验证

**Phase 2（0.3天）**:
4. 🔲 改`HistoryHandlers`注入为V2
5. 🔲 改`ReRun`/`Sentiment`/`Pulse`注入为V2
6. 🔲 删`AnalysisModule`中V1绑定

**Phase 3（0.1天）**:
7. 🔲 删除`DiagnosisStore.java`
8. 🔲 验证全部接口
9. 🔲 文档更新
