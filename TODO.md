# TODO — freeway-agent 代办

> 2026-06-28 | after IoC refactoring, data layer cleanup, frontend watchlist UI

---

## 已完成

| # | 任务 |
|---|---|
| 3 | 清理 AnalyseGraph 旧 Client 字段（baiduKLine/usQuote/usKLine/hkQuote/hkKLine 全移除） |
| 13 | 浅/中/深诊断模式选择器（前后端贯通，SSE + NSelect） |
| 14 | 自选管理 UI（搜索 + autocomplete + 添加 + 删除 + 自动刷新） |
| 15 | 数据源健康面板（header 状态条） |
| — | IoC 重构：8→4 Module、Extension 注入 Adapter、AgentApp 零 new |
| — | DataSource → DataFeed 重命名（接口+实现+路由+注释全量） |
| — | 三次全局代码清理（死代码、重复、一致性、bug 修复） |
| — | StockNameIndex（东方财富全量 A 股名索引，~5000 条，JSONL 缓存） |
| — | Storage 设计（H2 移除、binary K-line、JSONL diagnosis、STORAGE.md） |
| — | 默认自选落盘（WatchlistStore 首次访问自动 seed） |
| — | @Value 配置注入（DEBATE_ROUNDS/RISK_ROUNDS IoC 注入，消除 System.getProperty） |
| 6 | 数据新鲜度保证（NewsClient 30 天过滤） |
| 2 | 工具类文档（BacktestService/AbTestService Javadoc 更新） |

---

## 待做 — 前端

| # | 任务 | 说明 | 量 |
|---|---|---|---|
| 12 | 诊股历史日期选择器 | API 已有 JSON，前端日期筛选 + 表格 | M |
| — | 事件通知 UI | `notifications` ref 数据已收集但未渲染 | S |

## 待做 — 数据源

| # | 任务 | 说明 | 量 |
|---|---|---|---|
| 4 | 美股/港股三表数据 | 东方财富 + Yahoo 基本面增强 | L |
| 5 | A 股 Level-2 行情 | TencentQuoteAdapter 补全五档信息 | M |
| 6 | 数据新鲜度保证 | K-line 和 News 数据新鲜度检查 | S |
| 7 | 雪球情绪分析 | 替代/增强 GubaSentimentAdapter | M |

## 待做 — 策略层

| # | 任务 | 说明 | 量 |
|---|---|---|---|
| 8 | 回测批量跑 | 批量自选股 + HTML/CSV 报表 | L |
| 9 | 实时组合推演 | 现金流、手续费、印花税等 A 股约束 | L |
| 10 | 交易信号推送 | WebSocket / SSE 扩展 | M |
| 11 | 外部通知 | 企业微信 WebHook | S |

## 待做 — 基座

| # | 任务 | 说明 | 量 |
|---|---|---|---|
| 1 | Bootstrap 启动引导 | FreewayAgent.builder() 模式 | M |
| 2 | 分析模块工具类文档 | 类级别注释补充 | S |
| 16 | 文档同步 | CLAUDE.md、README 更新 | S |
| — | @Value 配置注入 | DIAGNOSIS_DEBATE_ROUNDS 等消除 System.getProperty | S |

---

## 建议顺序

1. **#12** — 诊股历史（前端，立即可做，用户可感知）
2. **#8** — 回测批量跑（验证策略）
3. **#11** — 外部通知（企业微信 WebHook，小改动）
4. **#16** — 文档同步
5. **#1** — Bootstrap 启动引导
6. **#5** — A 股 Level-2
7. **#7** — 雪球情绪
8. **#10** — 交易信号推送
9. **#4** — 美股/港股三表
10. **#9** — 实时组合推演
