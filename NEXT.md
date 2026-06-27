# NEXT — 当前可继续动作

> 2026-06-28 | after rename diagnosis→analysis

---

## 基础（微改动）

| # | 动作 | 说明 |
|---|---|---|
| 1 | 升级 Bootstrap 启动引导 | `AgentApp` 依赖手工构造太复杂，考虑提供 `FreewayAgent.builder()` 模式 |
| 2 | 补充 `freeway-agent-analysis` 下的工具类文档 | `TokenCounter`、`BacktestService` 等缺少类级别注释 |
| 3 | 清理 `DiagnosisGraph` 中 `usQuote / hkQuote / baiduKLine` 等旧 Client 字段 | 目前仅用于 Phase B 反思的历史价格查询，可从 DataSource 间接获取 |

## 数据源（中改动）

| # | 动作 | 说明 |
|---|---|---|
| 4 | 美股 / 港股三表数据 | `FundamentalsClient` 用东财 datacenter 的 GMAININDICATOR；补充 YHOO 的 quoteSummary 作为英文基本面增强 |
| 5 | A 股 Level-2 行情 | `TencentQuoteClient` 已经拿到全部 Level-2 字段，当前 `TencentQuoteAdapter` 格式化时丢弃订单簿/五档信息 |
| 6 | 数据新鲜度保证 | 在 `DbKLineAdapter` 内补充 H2 最新日期检查；`NewsClient` 补充文章日期过滤 |
| 7 | 雪球情绪分析 | 新适配器替代 `GubaSentimentAdapter`，或者增强后者引入雪球源（不需要第三方库） |

## 策略层（大改动）

| # | 动作 | 说明 |
|---|---|---|
| 8 | 回测批量跑 | `BacktestService` 目前手动传入 `from/to`，增加一个批量跑自选股并输出 HTML/CSV 报表的能力 |
| 9 | 实时组合推演 | `PortfolioService` 目前只记录了 BUY/SELL，增加现金流、手续费、印花税等真实 A 股交易约束 |
| 10 | 交易信号推送 | 基于已有的 `AlertService` + EventBus，增加 WebSocket 终端（没有 WS 就直接扩展 SSE） |
| 11 | 外部通知 | 被触发的预警可通过 WebHook（如企业微信机器人）推送，仅加一个 HTTP POST 到 WebHook URL |

## 前端

| # | 动作 | 说明 |
|---|---|---|
| 12 | 诊股历史日期选择器 | 现有历史查询只返回 JSON，前端可以提供日期选择 + 表格展示 |
| 13 | 浅/中/深三种诊断模式选择器 | 当前只能通过 URL 参数 `?mode=light/medium` 选择，加一个下拉 |
| 14 | 自选管理 UI | `POST /api/watchlist/{market}` 已经就绪，前端提供增删自选股的交互 |
| 15 | 数据源健康状态面板 | `/api/datasource` 和 `/api/health/all` 已返回 JSON，前端展示成卡片/状态灯 |

## 文档

| # | 动作 | 说明 |
|---|---|---|
| 16 | 单页架构图更新 | 已运行过的 README/CLAUDE 文档需同步更新为 `analysis` 模块和 `/api/analysis/*` 路由 |
| 17 | API 总览文档 | 整理全部 `/api/*` 端点，按功能分组并标注 HTTP Method + Query Param |

## 建议优先级

1. **前端 13 + 14** — 立即可做，提升易用性最明显
2. **基础 3** — 清理旧字段，让构造函数更干净
3. **策略 8** — 批量回测让策略验证更自动化
4. **文档 16 + 17** — 保持文档同步
