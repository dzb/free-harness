# 本地存储命名规范

> free-agent v0.0.15 | 根目录: `~/.free-agent/`

---

## 目录结构

```
~/.free-agent/
├── config.json                       # 统一配置

├── runtime/                          # 运行时状态 (重启可重建)
│   ├── agent.pid                     #   守护进程 PID
│   ├── scheduler.json                #   调度器任务状态
│   ├── backfill/progress.json        #   数据回填进度
│   └── checkpoint/{code}_{market}.json  # 诊断检查点 (24h TTL)

├── logs/                             # 应用日志
│   └── agent.log / freeway.log       #   freeway 文件日志（freeway.log.file 控制，日轮转 gz）

├── store/h2/                         # H2 数据库
│   └── fundamentals.mv.db            #   H2 主库: kline_daily/weekly/monthly + fin_data

├── db/backup/                        # H2 备份（每日 cleanup 任务，保留 7 份）
│   └── fundamentals-<date>.mv.db

├── market/                           # 市场数据 — JSONL 缓存（News/FundFlow 按 code 平铺单文件）
│   ├── news/{code}.jsonl             #   新闻缓存（滚动，每代码 ≤200 行）
│   ├── fundflow/{code}.jsonl         #   资金流缓存（滚动，每代码 ≤200 行）
│   ├── announcements/{code}.jsonl    #   公告缓存
│   ├── consensus/{code}.jsonl        #   一致预期缓存（当前无数据）
│   ├── sectors/*.jsonl               #   板块快照
│   ├── stock_info.jsonl              #   股票行业/概念
│   └── stocks.jsonl                  #   股票名索引

├── store/                            # 持久数据 — Agent 核心资产 (不可恢复)
│   ├── diagnosis/
│   │   ├── history/{M}_{CODE}.jsonl  #   诊断历史 (per-stock)
│   │   ├── index/{M}_{STYLE}.jsonl   #   风格索引 (per-style)
│   │   └── memory/{code}_{style}.json  # 反思记忆 (自我迭代基础)
│   ├── watchlist/{M}.json            #   自选股列表
│   ├── calibration/
│   │   ├── weights/{strategy}.json   #   校准权重
│   │   └── kelly.json                #   凯利校准表
│   └── profiles/{userId}.json        #   用户画像

└── outputs/                          # 生成物 (可重算; 每日 04:00 cleanup 自动清理)
    ├── score-cache/{sid}_{ver}_{date}.jsonl  # 策略评分缓存 — 版本化，仅按版本淘汰（v6 当前；value_v2/无版本 value 为 legacy 迁移源）
    ├── backtest/result_<ts>.json     #   回测结果（每次运行一份，时间戳命名；>30 天清理；log.jsonl 摘要）
    ├── batch/{date}/scores.jsonl      #   批量评分（日期目录 >30 天清理）
    └── recommendations/*.json         #   每日荐股（>30 天清理）
```

---

## 命名规则

| 规则 | 模式 | 示例 |
|---|---|---|
| **行情/K线** | H2 `kline_{daily,weekly,monthly}`，主键 `(market, code, trade_date)` | — |
| **反思记忆** | `diagnosis/memory/{TICKER}_{INVESTSTYLE}.json` | `diagnosis/memory/600519_value.json` |
| **新闻缓存** | `market/news/{TICKER}.jsonl` | `market/news/600519.jsonl` |
| **资金流缓存** | `market/fundflow/{TICKER}.jsonl` | `market/fundflow/600519.jsonl` |
| **财务数据** | H2 `fin_data`，主键 `(code, report_date)` | — |
| **分析师预期** | `market/consensus/{TICKER}.jsonl` | `market/consensus/600519.jsonl` |
| **公告缓存** | `market/announcements/{TICKER}.jsonl` | `market/announcements/600519.jsonl` |
| **板块时序** | `market/sectors/{source}_{type}.jsonl` | `market/sectors/eastmoney_concept.jsonl` |
| **自选列表** | `store/watchlist/{market_lower}.json` | `store/watchlist/cn.json` |
| **股票名索引** | `market/stocks.jsonl` | `StockInfoIndex` 管理。全量A股(~6000只)，JSONL缓存，首次自动拉取 |
| **诊断检查点** | `diagnosis/checkpoint/{code}_{market}.json` | 诊断中断后可从此恢复，24h 自动清理 |
| **诊断历史** | `diagnosis/history/{MARKET}_{CODE}.jsonl` | `diagnosis/history/CN_600519.jsonl` — 每股票独立文件，按时间追加 |
| **风格索引** | `diagnosis/index/{MARKET}_{STYLE}.jsonl` | `diagnosis/index/CN_value.jsonl` — 按投资风格组织，含 `code` + `date` + `decision` |
| **持仓** | `portfolio.json` | 根目录单例 |
| **预警** | `alerts.json` | 根目录单例 |
| **配置** | `config.json` | 根目录单例 |

**TICKER 规范化**：大写、去前缀后缀，与 `TickerNormalizer.normalize()` 一致。
- CN: `600519`, `000858`
- US: `AAPL`, `TSLA`  
- HK: `00700`, `09988`

**MARKET 规范化**：`CN` / `US` / `HK`，大写两个字母，与 `Market.name()` 一致。

---

## Schema 版本标识

> 带数据格式/结构约束的持久存储必须有版本标识 — 格式变更时可检测旧数据，
> 避免「旧格式误读」与「新代码读旧文件」两类损坏。

| 存储 | 版本标识机制 | 版本变更行为 |
|---|---|---|
| JSONL 缓存（news/fundflow/consensus/announcements/sector） | 文件首行 header `{"__schema":"<cacheId>.v<n>"}`（`JsonlCacheBase` 统一读写） | 版本不匹配 → 缓存作废、下次写入整体重建（可重抓，无需迁移）；无 header 存量文件 = v1 兼容读，首写自动补 header |
| score-cache | 文件名内嵌 `{sid}_{ver}_{date}.jsonl`（`SCORE_CACHE_VERSION`） | 旧版本文件不读；legacy 白名单（value/value_v2）作为唯一迁移路径，其余按版本淘汰 |
| H2 三表 + fin_data | DDL 幂等迁移（`ADD COLUMN IF NOT EXISTS` / `CREATE INDEX IF NOT EXISTS`） | 启动时自动收敛 schema |
| 其余单文件（stocks/stock_info/watchlist/runtime） | 无 — 整体重写型或运行时可重建 | 格式变更时整文件随代码重写 |

**何时递增 schemaVersion()：** 行内字段改名、字段语义变更（如日期格式）、结构不兼容。
**何时不需要：** 追加新字段（旧行缺字段 → 读取侧默认值兼容）、整体可再生数据（outputs/runtime/logs）。

## 文件加载机制

| 数据类型 | 加载时机 | 缓存策略 | 查找复杂度 |
|---|---|---|---|
| K线 (H2) | `KlineStore` 查询 `kline_{period}` 表 | H2 常驻磁盘 | SQL 索引 `(market, code, trade_date)` |
| 记忆 `diagnosis/memory/*.json` | `DiagnosisMemory` 启动时全量加载到 `ConcurrentHashMap` | 内存常驻（总量 < 1MB） | O(1) |
| 自选 `.json` | `WatchlistStore` 构造时加载 | 内存常驻 | O(1) |
| 诊断历史 `diagnosis/history/` | 按股票查询时 `Files.readAllLines()` | 用后即弃（单文件通常 <100行） | O(n) 扫描单文件 |
| 风格索引 `diagnosis/index/` | `loadByStyle()` 时 `Files.readAllLines()` | 用后即弃 | O(n) 线性扫描 |
| 持仓/预警/配置 `.json` | 构造时加载到内存 | 内存常驻 + 写时同步落盘 | O(1) |
| 缓存 `.jsonl` (news/fundamentals/fundflow/consensus/announcements) | 按 asOfDate 查询时逐行扫描 | 用后即弃 | O(n) 线性扫描 |
| 板块 `.jsonl` (sectors) | 按需查询 `Files.readAllLines()` | 用后即弃 | O(n) 线性扫描 |
| 股票索引 `stocks.jsonl` | `StockInfoIndex` 首次查询时批量拉取并缓存 | 内存常驻 + JSONL 持久化 | O(1) HashMap |
| 检查点 `diagnosis/checkpoint/*.json` | `DiagnosisCheckpoint` 按需读写 | 用后即弃（24h 自动清理） | O(1) 直接路径 |

---

---
							
## 记忆与反思体系

> 基于两阶段反思 (Phase A/B) + 分析师级记忆 + 置信度校准 + 自我评估的闭环系统。

### 核心数据模型

每股票一个 JSON 文件 `diagnosis/memory/{TICKER}.json`，包含完整诊断快照：

```json
{
  "ticker": "600519",
  "investStyle": "value",
  "market": "CN",
  "date": "2026-06-01",
  "decision": "BUY",
  "confidence": 75,
  "position": 30,
  "reasoning": "原始诊断推理（7份分析师报告摘要+完整论点+辩论）",
  "pending": false,
  "rawReturn": "+12.3%",
  "alphaReturn": "+5.1%",
  "holdingDays": "27d",
  "reflection": "方向判断: correct\n收益: raw +12.3% | alpha +5.1% | 持仓 27天\n\n=== 逐条验证 ===\n- 技术面(看多) v ...\n- 基本面(看多) v ...\n\n=== 教训 ===\n1. 技术面信号领先基本面约2周...\n\n置信度调整: +10 点\n\n=== 与上次反思的关联 ===\n延续上次对散户情绪的观察...",
  "reports": "[{\"role\":\"market\",\"summary\":\"...\",\"sentiment\":\"bullish\"}, ...]"
}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `ticker` | String | 规范化的股票代码（`600519`/`AAPL`/`00700`） |
| `investStyle` | String | 投资风格 ID，如 `value`、`momentum`。文件名和内存 key 均按风格隔离 |
| `market` | String | `CN` / `US` / `HK` |
| `date` | String | 诊断日期 YYYY-MM-DD |
| `decision` | String | BUY / OVERWEIGHT / HOLD / UNDERWEIGHT / SELL |
| `confidence` | int | 0-100 置信度 |
| `position` | int | 0-100 建议仓位占比 |
| `reasoning` | String | 完整诊断推理（分析师报告+论点+辩论+计划） |
| `pending` | bool | true = 等待反思揭晓，false = 已结算 |
| `rawReturn` | String or null | 如 "+12.3%"，从决策日到当前的实际涨跌幅 |
| `alphaReturn` | String or null | 如 "+5.1%"，相对市场基准的超额收益 |
| `holdingDays` | String or null | 如 "27d"，持仓天数 |
| `reflection` | String or null | LLM 生成的结构化反思文本 |
| `reports` | String or null | JSON 数组：7 份分析师报告的 role/summary/sentiment |

---

### 两阶段反思流程

```
Phase A (诊断完成时)                          Phase B (下次诊断/手动/定时)
+--------------------------+                +--------------------------------+
| markPending(code, mkt,   |                | resolvePending(code, mkt,     |
|   result)                |                |   pending)                     |
|                          |                |                                |
| 1. 序列化 analystReports |                | 1. fetchPriceAtDate(决策日日期) |
|    -> reportsJson        |  --pending-->  |    用 pending.date 查收盘价     |
| 2. 快照前次反思到         |                | 2. fetchCurrentPrice(今日)      |
|    lastReflections       |                | 3. rawReturn = (now-then)/then |
| 3. 写 diagnosis/memory/*.json|                | 4. benchmarkReturn             |
|    {pending: true}       |                |    - CN -> 沪深300(000300)     |
| 4. 轮转: 超 maxEntries(50)|                |    - US -> SPY                 |
|    的 resolved 条目被清理 |                |    - HK -> HSI                 |
|    (pending 永不清理)     |                |    - 优雅降级: 数据不可用返回0 |
+--------------------------+                | 5. alphaReturn = raw - bench   |
                                            | 6. holdingDays = days between  |
                                            | 7. generateReflection()         |
                                            |    - 逐条验证7个分析师判断       |
                                            |    - 自我评估 vs 前次反思       |
                                            |    - 置信度调整建议             |
                                            | 8. memory.resolve() -> resolved |
                                            +----------+---------------------+
                                                       |
                                                       v
                    +----------------------------------------------+
                    |  下次诊断时注入 PM 上下文                       |
                    |                                              |
                    |  getPastContextFull(code, investStyle)            |
                    |  +-- PastContext: 同股同风格≤3 + 同股异风格≤2    |
                    |  |                + 跨股同风格≤2 + 跨股异风格≤1  |
                    |  +-- Calibration: 历史准确率/平均置信度/校准误差 |
                    |  +-- AnalystHistory: 每个 role 看到自己上次的判断 |
                    +----------------------------------------------+
```

---

### 四大核心机制

#### 1. 分析师级记忆 (Per-Role Analyst Memory)

每次诊断时，7 个分析师的 summary + sentiment 被序列化为 JSON 数组存入 PastEntry.reportsJson。

下次诊断同一个股票时，每个 analyst 在运行前会收到自己上次的判断回顾：

```text
【你上次的分析回顾】
上次分析 600519 (2026-06-01):
判断: MACD金叉、成交量放大、站上MA20...
情绪: bullish
实际收益: +12.3%
反思: 方向判断: correct ... 技术面信号领先基本面约2周...
请参考上次的判断结果, 做本次分析时保持一致性或修正错误。
```

**实现位置：**
- 存储：DiagnosisMemory.markPending() -- 序列化 result.analystReports()
- 注入：AnalyseGraph.runDataAnalyst() / runNewsDataAnalyst() 中调用
  memory.getAnalystContextForPrompt(code, role) 将历史拼入 context

#### 2. 置信度校准 (Confidence Calibration)

DiagnosisMemory.accuracyStats(ticker) 计算该股票的历史决策统计：

> **计分规则：** BUY/OVERWEIGHT + 正收益 → win；SELL/UNDERWEIGHT + 负收益 → win；
> HOLD 始终计为 win（表示不建议交易，保守策略）。此规则为已知简化项，后续可用阈值判定优化。

```text
wins: 4, losses: 1, total: 5
accuracyRate: "80%"
avgConfidence: "72%"
calibrationError: "8%"  (|80% - 72%| = 8%)
```

在 PM 最终决策前，校准上下文被注入：

```text
历史决策校准 (积累 5 次):
准确率: 80% | 平均置信度: 72% | 校准误差: 8%
在过往 5 次决策中, 实际区间收益为正的比例为 80%。
请根据这一历史记录调整本次置信度, 避免过度自信或不足。
```

**实现位置：** DiagnosisMemory.getCalibrationContext(ticker) -> AnalyseGraph.finalDecide() 中注入

#### 3. 反思自我评估 (Reflection Self-Assessment)

每次生成反思时，如果该股票有过往的反思记录，新反思会包含与上次反思的关联评估：

```text
=== 上次反思回顾 ===
你对上一次诊断的反思如下:
方向判断: wrong ...
教训: 1. 不应在财报前建仓...

请评估: 上次反思中提到的教训在这次是否得到印证?
哪些判断对了, 哪些错了? 这次的新教训和上次的有何关联?
```

新反思的 continuity 字段记录连续性。

**实现位置：**
- 快照：DiagnosisMemory.markPending() 在覆盖前快照 lastReflections
- 注入：AnalyseGraph.generateReflection() 接收 prevReflection 参数
- 存储：DiagnosisMemory.resolve() 完成时更新 lastReflections

#### 4. 自动批量反思 (Auto Batch Reflect)

RuntimeHook auto.reflect 每天早上 06:00 扫描所有 pending 条目。

**实现位置：** AnalysisModule.java -- RuntimeHook named "auto.reflect"

---

### 反思 Prompt 结构

反思由 fastLlm 生成，要求输出结构化 JSON（使用 `llm_` 前缀以遵循项目 KEY 命名约定）：

```json
{
  "llm_reflection_verdict": "correct",
  "llm_reflection_thesis_breakdown": "技术面(看多) v 股价突破MA20后持续上行\n基本面(看多) v Q2业绩超预期验证增长逻辑\n情绪(看空) x 散户悲观未影响上涨",
  "llm_reflection_lessons": "1. 技术面信号领先基本面约2周，应更重视价格行为\n2. 散户情绪在强势行情中为反向指标",
  "llm_reflection_confidence_delta": 10,
  "llm_reflection_continuity": "延续上次对散户情绪的观察，进一步确认其反向指标特性"
}
```

最终格式化后的反思文本：

```text
方向判断: correct
收益: raw +12.3% | alpha +5.1% | 持仓 27天

=== 逐条验证 ===
技术面(看多) v 股价突破MA20后持续上行
基本面(看多) v Q2业绩超预期验证增长逻辑
情绪(看空) x 散户悲观未影响上涨

=== 教训 ===
1. 技术面信号领先基本面约2周，应更重视价格行为
2. 散户情绪在强势行情中为反向指标

置信度调整: +10 点

=== 与上次反思的关联 ===
延续上次对散户情绪的观察，进一步确认其反向指标特性
```

---

### 关键 Bug 修复记录

**fetchHistoricalPrice Bug (2026-06-28):**
resolvePending() 中原来用 LocalDate.now() 查询 K 线收盘价，导致每次计算
的 rawReturn 都接近 0%（总是拿今日价格 vs 今日价格）。所有反思数据基于错误
的收益计算。

修复：改为 fetchPriceAtDate(code, market, decisionDate)，用 pending.date()
查决策日收盘价。同时增加 CN/HK 基准 alpha 计算。

---

### Memory API 端点

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | /api/memory | 列出所有记忆条目 |
| GET | /api/memory/{code} | 查看某股票的完整反思记录 |
| POST | /api/memory/{code}/reflect | 手动触发反思 |
| DELETE | /api/memory/{code} | 清除某股票的记忆 |

### 前端记忆面板

K 线下方增加「反思历史」卡片：
- 显示决策标签、日期、实际收益、Alpha
- pending 状态显示「反思」按钮，一键触发 LLM 反思
- 已结算显示「展开反思」，查看完整反思文本
- 反思文本带颜色标记（收益正值红色、负值绿色）

---

### 文件生命周期

| 阶段 | 文件状态 | 触发时机 |
|---|---|---|
| 创建 | {pending: true} | 诊断完成 -> markPending() |
| 结算 | {pending: false, rawReturn: ...} | 下次诊断 / 手动 / 定时 -> resolvePending() |
| 快照 | lastReflections 中保留上次反思 | markPending() 覆盖前 |
| 轮转 | 超 50 条 resolved 时删最旧 | rotate() |
| 删除 | 文件从磁盘移除 | DELETE /api/memory/{code} |

## 索引策略

- **K-line**：H2 `kline_{daily,weekly,monthly}` 表，主键 `(market, code, trade_date)` 即索引，`BETWEEN` 范围查询。
- **诊断历史**：单文件，按时间自然追加。查询时线性扫描即可（年增长 ~7000 行，全量扫 <5ms）。
- **记忆/自选/配置**：启动时全量加载到内存 Map，运行时 O(1) 访问。写操作同步落盘。

---

## K-line 存储（H2）

K 线统一存于 H2 主库 `store/h2/fundamentals.mv.db`（原 per-stock 二进制 `.bin` 格式已废弃移除）。

| 表 | 内容 | 主键 |
|---|---|---|
| `kline_daily` | 日线 (OHLCV + amount) | `(market, code, trade_date)` |
| `kline_weekly` | 周线 — 回填时由日线派生 | `(market, code, trade_date)` |
| `kline_monthly` | 月线 — 同上 | `(market, code, trade_date)` |

- 价格 `DECIMAL(12,4)`、成交额 `DECIMAL(20,4)`、成交量 `BIGINT`；写入为幂等 `MERGE`。
- **索引策略**：仅 `(market, trade_date)` 复合索引（全市场区间扫描/统计用）。按 code 的查询由主键 `(market, code, trade_date)` 前缀覆盖；`(code)`/`(trade_date)` 单列索引已废弃（7.7M 行写放大数百 MB，启动时幂等 DROP）。
- **复权口径显式建模**：三表均有 `adjust` 列（`NONE`=不复权 / `QFQ`=前复权 / `HFQ`=后复权）。CN 日线 **全部为 `QFQ`**（腾讯 fqkline 前复权为主 + 百度兜底同为前复权），窗口 2019-12-01 起；成交额从存量合并保留（腾讯 qfq 无 amount）。
  - qfq 为动态口径：以最新价为锚，新除权后历史整体滚动——每次采集全量重拉即自动跟随。
  - qfq 负价警告：长期高分红股（如茅台）前复权历史早于 ~2017 年即被摊薄为负价，腾讯服务端不返回——故窗口截断于 2019-12；**全历史分析需后复权（HFQ）源**。
  - 北交所 920 代码段腾讯源无数据，由百度兜底（同为前复权）；曾误标 `NONE`，已于 2026-08 一次性更正为 `QFQ`。
- CN 日线首选写入方 = `DataCollector`/`DataService` 经 `TencentKLineClient`（qfq 分段直写）；**腾讯封禁/无数据时，对无 QFQ 基准的代码回退 `BaiduKLineClient`（实测返回同为前复权，统一标记 QFQ）保证数据连续**，腾讯 QFQ 基准代码宁可留待源恢复（避免混锚点）。周/月线 100% 由日线派生（`PeriodKlineDeriver`），单一真源 = 日线。
- 限流与熔断：腾讯 500ms 间隔 + 随机抖动 + 风控熔断（302/501 逐级冷却 30s/120s/600s，`isBlocked()` 供调用方跳源，状态落盘重启保持）；Baidu 各 500ms；Mootdx 500ms；东财 1s。`ratelimit.*` 可经 config.json 覆盖。
- 深度：CN 日线 2019-12 起（qfq 正价窗口）；周/月线随日线派生至同期；US/HK 在诊断时经 sina/yahoo 适配器按需落库（NONE），无定时全量维护。
- 重采工具：`com.jujin.agent.tools.ReindexQfqRunner`（幂等重跑；qfq 失败自动回退 Baidu；派生模式按日线基准标注周/月线口径）。清理后三表均无混合口径（QFQ 与 NONE 不再同码混存）。

## 运行期维护（每日 04:00 cleanup 任务）

| 项目 | 规则 |
|---|---|
| H2 冗余索引 | 启动时幂等 DROP（`idx_*_code`/`idx_*_date`），仅留 `(market, trade_date)` |
| H2 备份 | 每日复制 `store/h2/fundamentals.mv.db` → `db/backup/fundamentals-<date>.mv.db`，保留 7 份 |
| score-cache | 按版本淘汰：删除 `< 当前版本` 或旧无版本命名，且不在 legacy 白名单（`value`/`value_v2`）的文件 |
| backtest/ | >30 天删除 |
| batch/ | 日期目录 < 30 天删除 |
| recommendations/ | >30 天删除 |
