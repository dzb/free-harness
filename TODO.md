# TODO — freeway-agent 代办

> 2026-06-28 | after IoC refactoring, data layer cleanup, frontend watchlist UI

---

## 已完成

| # | 任务 |
|---|---|
| 3 | 清理 AnalyseGraph 旧 Client 字段 |
| 13 | 浅/中/深诊断模式选择器 |
| 14 | 自选管理 UI |
| 15 | 数据源健康面板 |
| 5 | A 股 Level-2（评估后跳过） |
| 4 | 美股/港股三表（已存在——东财全市场支持） |
| 7 | 雪球情绪（已移植） |
| 6 | 数据新鲜度（K-line + News 日期过滤 + FreshnessAlert 事件） |
| 2 | 工具类文档更新 |
| 8 | 回测改造（单次诊断走遍日期） |
| 9 | 实时组合推演（A 股费用模型 + 持仓追踪 + P&L） |
| 11 | 外部通知（企业微信 WebHook） |
| 12 | 诊股历史前端（日期筛选 + 表格） |
| 16 | 文档同步（CLAUDE.md 全量更新） |
| — | 事件通知 UI（右下角实时通知条） |
| — | CLI fa（18 个子命令，含 /diagnose -> /diag 改名） |
| — | TradingAgents 能力移植评估 |
| — | IoC 重构：8→4 Module、Extension、@Value、@Inject 全覆盖 |
| — | Storage、StockNameIndex、自选落盘等基座 |

---

## 待做 — 前端

| # | 任务 | 说明 | 量 |
|---|---|---|---|
| 12 | 诊股历史日期选择器 | API 已有 JSON，前端日期筛选 + 表格 | M |
| — | 事件通知 UI | `notifications` ref 数据已收集但未渲染 | S |

## 已完成（记忆&反思）

| # | 任务 | 说明 |
|---|---|---|
| — | **P0** `fetchHistoricalPrice` bug 修复 | 使用决策日而非当前日查K线，CN/HK/US 三市场统一基准 alpha |
| — | **P1** 记忆 API 端点 | `GET/POST/DELETE /api/memory` 4 个端点 |
| — | **P2** 反思深度增强 | 结构化反思（逐条验证+教训+置信度调整） |
| — | **P2** 置信度校准 | 历史准确率统计注入 PM 上下文 |
| — | **P2** 分析师级记忆 | 每个 analyst 在下次诊断看到自己上次的判断对错 |
| — | **P2** 反思自我评估 | 后续反思时评估前次教训的实用性，记录连续性 |
| — | **P2** 自动批量反思 | RuntimeHook 每天06:00扫描所有 pending 条目 |
| — | **P2** 前端记忆面板 | K线下方展示反思时间线 + 手动触发反思按钮 |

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
