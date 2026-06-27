# freeway-agent 演进路线

> last updated: 2026-06-28 | v0.0.3

---

## 已完成

### 核心管线
- 24 节点 DAG（三档深度：light 8 / medium 12 / full 24）
- 三市场诊断 (CN/US/HK)
- 7 分析师并行 + Quality Gate + Manager + 多轮辩论 + Trader + 三方风险 + PM
- 5 档决策 (BUY/OVERWEIGHT/HOLD/UNDERWEIGHT/SELL) + 仓位

### 数据层 (v0.0.3 重构)
- 稳定 DataSource 接口（10 个适配器，8 个 DataTopic，7 个 DataCategory）
- credibility 评分体系 (1-10)
- fallback chains（Tencent→Sina, EastMoney→Yahoo）
- 数据源健康检查端点

### 工具链
- 回测系统 (BacktestService)
- 多股票对比诊断
- 虚拟持仓模拟 (PortfolioService)
- 价格预警 (AlertService)
- 定时采集 (每日 15:30) + 定时诊断 (每日 16:00)
- 诊断历史 H2 持久化 + CSV 导出 + 筛选
- Markdown / HTML 报告下载
- 自选概览 / 趋势对比 / 性能统计

### 可靠性
- Token 感知 (TokenCounter)
- 分析师失败重试 (2 attempts)
- 多模型 fallback (LLM_BACKUP_URL)
- HK/US K-line 失败降级（不阻断 DAG）
- Phase B 反思 (DiagnosisMemory)

### 数据源覆盖
```
A股: 行情 + K线(DB) + 新闻 + 资金流 + 龙虎榜 + 一致预期 + 概念 + 行业 + 股吧 + 三表 (10源)
美股: 行情 + K线(Sina) + 新闻(EastMoney) + 三表 (4源)  
港股: 行情 + 新闻(EastMoney) + 三表 (3源，缺K线)
```

---

## 后续方向

### 高 ROI（推荐优先）

| # | 功能 | 说明 | 工作量 |
|---|---|---|---|
| 1 | **多周期 K 线** | MootdxClient 已支持周线/月线，加 DataTopic.WEEKLY_KLINE + 适配器，周线月线数据喂给 market 分析师 | 小 |
| 2 | **历史全量 JSON 导出** | `/api/diagnosis/history/export` 导出完整诊断历史为结构化 JSON（含 reasoning/reports/plans） | 极小 |
| 3 | **统一配置文件** | 轮次/自选/记忆上限从散落的 env var 集中到 `~/.freeway-agent/config.json` | 中 |

### 低 ROI（暂缓）

| # | 功能 | 原因 |
|---|---|---|
| 4 | 缩减 DiagnosisGraph 参数 | 剩余 client（newsClient, fundFlowClient）仍在用（tool executor, reflection），删不掉 |
| 5 | 前端重构 | 功能完整无 bug，不值得大动 |
| 6 | Docker 化 | 本地开发场景不需要 |
| 7 | Email/Webhook 通知 | 需要外部服务配置 |
| 8 | WebSocket 实时推送 | 已用 SSE events 替代，功能等价 |
| 9 | 美股 SEC EDGAR | 需额外数据源适配，用户群体小 |
| 10 | Checkpoint/resume | freeway-flow 无内置支持，自建成本高 |

---

## 版本历史

| 版本 | 核心 |
|---|---|
| v0.0.1 | 24节点DAG + 三市场 + 回测 + 对比 + 持仓 + 定时 + 信号数据 |
| v0.0.2 | Fallback + 风险指标 + 股吧 + HTML报告 + 价格预警 |
| v0.0.3 | 三档深度 + 批量诊股 + 财务报表 + 行业数据 + 诊断历史H2 + 数据层重构(DataSource/Adapter) |
