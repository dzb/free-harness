# Changelog — 架构演进轮次

> 2026-06-27 | freeway-agent

---

## 本轮改进 (D2/M1/D3/D1/D4/D5/M2/M5)

### 设计改进 (D-series)

| # | 改进 | 实现 |
|---|---|---|
| D1 | 共享 HttpClient | `DataUtils.HTTP` 全局复用，8+ 客户端共享连接池 |
| D2 | Token 感知 | `TokenCounter` 估算中文字符 token 数，超 64K 阈值自动截断新闻 |
| D3 | 重试机制 | `runAnalyst`/`runNewsAnalyst` 失败自动重试 1 次 |
| D4 | K线走数据库 | A股诊断从 `KLineRepository.query()` 读 K线，不再实时调百度 API |
| D5 | Watchlist 持久化 | `WatchlistStore` JSON 文件读写，`GET/POST /api/watchlist/{market}` |

### 新能力 (M-series)

| # | 能力 | 端点 |
|---|---|---|
| M1 | 回测系统 | `GET /api/backtest/{code}?from=&to=` — 历史诊断，胜率/收益率统计 |
| M2 | 多股票对比 | `GET /api/compare?codes=a,b,c` — 逐只诊断 + LLM 综合排序推荐 |
| M5 | PE 筛选器 | `PeScreener(PE<30)` 评分公式 `100 - PE×10` |
| P3 | 信号数据 | `SignalDataClient` — 龙虎榜/一致预期/概念板块 |

### 数据层整理 (前期)

| 改动 | 说明 |
|---|---|
| `StockQuote` → `GlobalQuote` 统一 | 删除死代码 StockQuote.java |
| `KLineBar` 公共接口 | 消除反射和 instanceof |
| `DataUtils` 集中常量/helper | GBK/UA/Pattern/field/bd/lng/intParam |
| `TencentQuoteClient` 三市场统一 | CN/US/HK 一个解析器 |
| `IndicatorService` 提取 | 从 GlobalQuoteModule 分离 |
| `DiagnosisMemory` Phase B | 回溯反思，cross-ticker 记忆 |
| 共享 HttpClient | `DataUtils.HTTP` |

### 管线完善 (前期)

| 改动 | 说明 |
|---|---|
| 24 节点 DAG | 7 Analysts → Quality Gate → 3 轮辩论 → Plan → Trader → 2 轮风险辩论 → PM |
| 5 档评级 | BUY/OVERWEIGHT/HOLD/UNDERWEIGHT/SELL |
| SSE 进度可视化 | 24 节点实时进度 + 摘要 + 点击展开 |
| Markdown 报告下载 | 前端生成 .md 文件，含全量分析 |
| EventBus 事件流 | `/api/events/stream` SSE 推送采集/诊股通知 |

---

## 新增 API 端点汇总

### 行情数据
| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/quote/{code}` | A股实时行情 |
| GET | `/api/quotes/batch?codes=a,b` | A股批量行情 |
| GET | `/api/quote/{code}/kline?days=60` | A股日K线 |
| GET | `/api/screen` | 选股信号 (MA金叉) |
| GET | `/api/us/quote/{ticker}` | 美股行情 (Sina→Tencent) |
| GET | `/api/us/watchlist` | 美股自选列表 |
| GET | `/api/us/kline/{ticker}?num=120` | 美股日K线 |
| GET | `/api/us/indicator/{ticker}/{name}` | 美股技术指标 (macd/rsi/kdj/boll/ma) |
| GET | `/api/hk/quote/{code}` | 港股行情 (Tencent→Sina) |
| GET | `/api/hk/watchlist` | 港股自选列表 |
| GET | `/api/hk/kline/{code}?range=6mo` | 港股日K线 |
| GET | `/api/hk/indicator/{code}/{name}` | 港股技术指标 |

### 诊股
| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/diagnosis/{code}` | A股诊股 (24 节点 DAG) |
| GET | `/api/diagnosis/{code}/stream` | A股诊股 SSE 进度流 |
| GET | `/api/us/diagnosis/{ticker}` | 美股诊股 |
| GET | `/api/us/diagnosis/{ticker}/stream` | 美股诊股 SSE |
| GET | `/api/hk/diagnosis/{code}` | 港股诊股 |
| GET | `/api/hk/diagnosis/{code}/stream` | 港股诊股 SSE |
| GET | `/api/diagnosis/health` | 诊股引擎状态 |

### 高级分析
| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/compare?codes=a,b,c` | 多股票对比诊断 + 排序推荐 |
| GET | `/api/backtest/{code}?from=&to=` | 历史回测 (胜率/收益率) |
| GET | `/api/watchlist/{market}` | 读取自选列表 |
| POST | `/api/watchlist/{market}?stocks=a,b` | 保存自选列表 |

### 数据管理
| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/data/collect` | 触发K线数据采集 |
| GET | `/api/data/stats` | 数据库统计 |

### 事件与健康
| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/events/stream` | SSE 事件流 (采集/诊股通知) |
| GET | `/healthz` | 健康检查 |

---

## 配置项

| 变量 | 默认值 | 说明 |
|---|---|---|
| `LLM_API_KEY` | (必填) | API 密钥 (也支持 `DEEPSEEK_API_KEY`) |
| `LLM_BASE_URL` | `https://api.deepseek.com/v1` | API 端点 |
| `LLM_FAST_MODEL` | `deepseek-v4-flash` | 快速模型 (分析师/辩论) |
| `LLM_DEEP_MODEL` | `deepseek-v4-pro` | 深度模型 (Manager/PM) |
| `DIAGNOSIS_DEBATE_ROUNDS` | `3` | 牛熊辩论轮次 |
| `DIAGNOSIS_RISK_ROUNDS` | `2` | 风险辩论轮次 |
| `MEMORY_MAX_ENTRIES` | `50` | 记忆日志最大条数 |
