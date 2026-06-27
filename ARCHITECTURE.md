# freeway-agent 架构审视与演进路线

> 2026-06-27 | 5400 行 Java, 32 源文件

---

## 一、已实现部分的设计改进

| # | 问题 | 当前状态 | 改进方向 | 收益 |
|---|---|---|---|---|
| ~~D1~~ | ✅ HttpClient 分散创建 | 每个 Client 各自 `new HttpClient`，10+ 个独立实例 | `DataUtils.HTTP` 共享实例 | 连接复用、统一超时 |
| ~~D2~~ | ✅ LLM 无 token 感知 | 60 天 K 线 + 10 条新闻 + 7 份报告全量喂入 | `TokenCounter`，超限截断新闻 | 防止 context overflow |
| ~~D3~~ | ✅ 无重试机制 | 分析师失败 → 报告写"分析失败" | 单节点重试 1 次 | 提高可用性 |
| D4 | K线数据来源 | A股 K 线来自百度 API（实时），美股 Sina，港股 Yahoo | 统一走 H2 数据库 `KLineRepository`，诊断时从 DB 读而非实时拉 | 数据一致性、减少外部调用 |
| D5 | Watchlist 硬编码 | 前后端各写死 10 只 | 持久化到 JSON 文件，前端可增删 | 用户可定制 |
| D6 | LLM prompt 未做 token 预算 | 所有分析师同等对待 | market/fundamentals 给更多 token，sentiment 给更少 | 优化 token 分配 |
| D7 | SSE 事件未压缩 | 每个 node start/done 独立发送 | 相邻的并行节点批量发送 | 减少网络开销 |

## 二、缺失能力

| # | 能力 | 说明 | 优先级 |
|---|---|---|---|
| ~~M1~~ | ✅ 回测系统 | 对历史日期跑诊断，对比实际走势，统计胜率/盈亏比 | `BacktestService` + `/api/backtest/{code}` |
| M2 | 多股票对比 | 同行业 2-3 只股票并列诊断，输出相对优劣 | 🔴 P0 |
| M3 | 定时任务 | 每日收盘后自动采集+诊断自选股，结果持久化 | 🟡 P1 |
| M4 | 数据新鲜度检查 | 诊股前验证 K 线是否包含当日数据，新闻是否过时 | 🟡 P1 |
| M5 | ✅ 更多选股策略 | PE 分位筛选 | `PeScreener` (PE<30 评分) | 🟡 P1 |
| M6 | 持仓模拟 | 虚拟账户，记录诊断→决策→持仓→盈亏全链路 | 🟡 P1 |
| M7 | 可观测性 | LLM 延迟/token 用量/诊断耗时/Success Rate 的 metrics | 🟢 P2 |
| M8 | 多模型 fallback | 主模型不可用时自动切备用 | 🟢 P2 |
| M9 | 风险量化指标 | VaR、最大回撤、夏普比率——补充纯文本分析 | 🟢 P2 |
| M10 | 报告导出 | PDF/HTML 报告，含图表嵌入 | 🟢 P2 |
| M11 | 实时推送 | 股价触及目标/止损时 WebSocket 推送 | 🟢 P3 |
| M12 | 社区情绪 | 雪球/股吧热帖抓取，补充 retail sentiment 维度 | 🟢 P3 |

## 三、已完成的架构演进

| 批次 | 内容 |
|---|---|
| 全球行情 | Market/TickerNormalizer/GlobalQuote + US/HK 客户端 + 指标计算 |
| 路径变量 | `:param` → `{param}` (Freeway 语法) |
| 三市场诊断 | Prompt 参数化 + Market-aware DAG |
| Phase 1-4 | 多轮辩论/投资计划/Trader/三方风险辩论/仓位决策 |
| TradingAgents 对齐 | Quality Gate / 5 档评级 / 原始报告辩论 / Risk 循环 / Memory |
| 数据层整理 | `StockQuote` → `GlobalQuote` 统一 / `KLineBar` 接口 / `DataUtils` 集中 |
| 前端重构 | Market tabs / SSE 进度 / K 线图嵌入 / Markdown 报告下载 |
| EventBus | SSE 事件流 / 采集+诊股通知 |
| Reflection | Phase B 回溯反思 / Cross-ticker memory |
| 信号数据 | 龙虎榜 / 一致预期 / 概念板块 (SignalDataClient) |

## 四、当前 DAG 拓扑 (24 节点)

```
Collect → QualityGate → 7 Analysts (parallel) → Manager
  → Bull0⇄Bear0 → Bull1⇄Bear1 → Bull2⇄Bear2 (3 rounds)
  → Plan → Trader
  → riskAgg0→riskCon0→riskNeu0 → riskAgg1→riskCon1→riskNeu1 (2 rounds)
  → PM (5档 + position%)
```
