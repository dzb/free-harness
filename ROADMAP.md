# freeway-agent 演进路线

> last updated: 2026-07-05 | v0.0.4

---

## 已完成

### 核心管线
- 24 节点 DAG（三档深度：light 8 / medium 12 / full 24）
- 三市场诊断 (CN/US/HK)
- 7 分析师并行 + Quality Gate + Manager + 多轮辩论 + Trader + 三方风险 + PM
- 5 档决策 (BUY/OVERWEIGHT/HOLD/UNDERWEIGHT/SELL) + 仓位
- 4 投资风格（价值逆向 / 趋势动量 / 成长GARP / 量化对冲）

### 数据供给架构 (v0.0.4 — 推送→拉取)
- `DataSpec` — 分析师声明数据需求（topic + 新鲜度 + 最小条数）
- `DataSession` — 诊断级隔离，同诊断内相同 topic 只需首次拉取
- `LocalDataStore` — cache-or-fetch 本地优先数据层，封装 KlineStore/NewsCache/FundamentalsCache/FundFlowCache + DataFeed
- 所有 7 分析师 + CatalystHunter 全量迁移到 `store.query()` 拉取模式
- 移除 `fetchAllTopics()` / `topicCache` 旧推送式管线
- `DataItem.stockCode` — 跨股数据身份标识 + `BaseAnalyst.filterByCode()` 防御过滤
- 风格感知搜索缓存（momentum 10min / quant 8min / garp 20min / valueContrarian 30min）
- `DataCollector` watchlist 实时读取（不再启动时冻结）

### 可靠性
- Token 感知 (TokenCounter)
- 分析师失败重试 (2 attempts)
- 多模型 fallback (LLM_BACKUP_URL)
- HK/US K-line 失败降级（不阻断 DAG）
- Phase B 反思 (DiagnosisMemory + 自我评估连续性)
- 分析师低数据 graceful degradation（无数据也产出报告，不阻断 DAG）

### 数据源覆盖
```
A股: 行情 + K线(KlineStore) + 新闻 + 情绪(雪球/股吧) + 资金流 + 龙虎榜 + 一致预期 + 概念 + 行业 + 三表 (11源)
美股: 行情 + K线(Sina) + 新闻(EastMoney) + 三表 (4源)  
港股: 行情 + 新闻(EastMoney) + 三表 (3源)
```

### 代码质量
- 投资风格 `PhilosophyProfile` → `InvestStyleProfile` 全链路标准化
- `KEY` 常量全量读写审计 + 死代码清理（PLAN/TRADER 子 key、`DATA_ITEMS`、`COMPLETENESS_PCT` 等）
- `topicCache` → `volatile` 线程安全
- Edge 浏览器 service worker 缓存污染问题排查
- `KLineChart` 空数据 guards

---

## 后续方向

### 高 ROI（推荐优先）

| # | 功能 | 说明 | 工作量 |
|---|---|---|---|
| 1 | **数据源替代** | 股吧/Guba 端点废弃、Xueqiu IP 黑名单 → 寻找替代 API 或降价级策略 | 中 |
| 2 | **多周期 K 线** | MootdxClient 已支持周线/月线，加 DataTopic.WEEKLY_KLINE + 适配器；MarketAnalyst 消费周线做多周期共振分析 | 小 |
| 3 | **历史全量 JSON 导出** | `/api/diagnosis/history/export` 导出完整诊断历史为结构化 JSON（含 reasoning/reports/plans） | 极小 |
| 4 | **统一配置文件** | 轮次/自选/记忆上限从散落的 env var 集中到 `~/.freeway-agent/config.json` | 中 |

### 低 ROI（暂缓）

| # | 功能 | 原因 |
|---|---|---|
| 5 | 前端重构 | 功能完整无 bug，不值得大动 |
| 6 | Docker 化 | 本地开发场景不需要 |
| 7 | Email/Webhook 通知 | 需要外部服务配置 |
| 8 | WebSocket 实时推送 | 已用 SSE events 替代，功能等价 |
| 9 | 美股 SEC EDGAR | 需额外数据源适配，用户群体小 |
| 10 | DeepeningAnalyst 多轮挖掘 | 分析师目前单轮效果已够，`DataSession.extend()` 接口已预留 |

---

## 版本历史

| 版本 | 核心 |
|---|---|
| v0.0.1 | 24节点DAG + 三市场 + 回测 + 对比 + 持仓 + 定时 + 信号数据 |
| v0.0.2 | Fallback + 风险指标 + 股吧 + HTML报告 + 价格预警 |
| v0.0.3 | 三档深度 + 批量诊股 + 财务报表 + 行业数据 + 诊断历史H2 + 数据层重构(DataSource/Adapter) |
| v0.0.4 | 投资风格 + 推送→拉取数据架构 + DataItem.stockCode 跨股防御 + 风格感知搜索缓存 |
