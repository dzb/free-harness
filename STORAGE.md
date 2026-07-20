# 本地存储命名规范

> freeway-agent v0.0.8+ | 根目录: `~/.freeway-agent/`

---

## 目录结构

```
~/.freeway-agent/
├── market/                     # 全量市场数据 (按数据域分目录)
│   │
│   ├── kline/                  # K线 — 固定二进制格式 (56 bytes/record)
│   │   ├── CN/{code}.bin       #   A股日线
│   │   ├── US/{code}.bin       #   美股日线
│   │   └── HK/{code}.bin       #   港股日线
│   │
│   ├── news/{code}.jsonl       # 新闻缓存 — 每股票一个JSONL
│   ├── fundamentals/{code}.jsonl  # 基本面缓存 — 每股票一个JSONL
│   ├── fundflow/{code}.jsonl   # 资金流缓存 — 每股票一个JSONL
│   ├── consensus/{code}.jsonl  # 分析师一致预期 — 每股票一个JSONL (v0.0.8+)
│   ├── announcements/{code}.jsonl  # 巨潮公告 — 每股票一个JSONL (v0.0.8+)
│   │
│   ├── sectors/                # 板块/行业时序快照 — 全局文件 (v0.0.8+)
│   │   ├── eastmoney_concept.jsonl   # 东方财富概念板块日快照
│   │   ├── eastmoney_industry.jsonl  # 申万行业日排名
│   │   └── fuyao_concept.jsonl       # 同花顺概念日快照
│   │
│   ├── watchlist/{market}.json # 自选列表 — 每市场一个JSON
│   └── stocks.jsonl            # 股票名索引 (全量A股~6000只)
│
├── diagnosis/                  # 诊断系统数据
│   ├── history/{M}_{CODE}.jsonl    # 诊断历史 — 每股票一个JSONL追加
│   ├── index/{M}_{STYLE}.jsonl     # 风格索引 — 按投资风格组织，方便跨股票查询
│   ├── memory/{code}_{investStyle}.json  # 反思记忆 — 每股票每风格一个JSON
│   └── checkpoint/{code}_{market}.json  # 诊断检查点 (诊断中断恢复用，24h 自动清理)
│   ├── backfill/progress.json      # 数据预采集进度 — JSON (v0.0.8+)
│   ├── backtest/latest_result.json # 策略回测最新结果 — JSON (v0.0.8+)
│   ├── batch/{date}/               # 批量评分按日分目录 (v0.0.8+)
│   │   └── scores.jsonl            #   全量评分JSONL
│   ├── batch/latest → {date}       #   符号链接指向最近一次
│   ├── calibration/kelly.json      # 凯利公式校准表 — JSON (v0.0.8+)
│   └── recommendations/            # 每日荐股 (v0.0.8+)
│       ├── daily.jsonl             #   追加历史
│       └── today.json              #   当日覆盖（快速读取）
│
├── portfolio.json              # 虚拟持仓
├── alerts.json                 # 价格预警
└── config.json                 # 统一配置 (CLAUDE.md → env → sysprop)
```

---

## 命名规则

| 规则 | 模式 | 示例 |
|---|---|---|
| **行情/K线** | `market/kline/{MARKET}/{TICKER}.bin` | `market/kline/CN/600519.bin` |
| **反思记忆** | `diagnosis/memory/{TICKER}_{INVESTSTYLE}.json` | `diagnosis/memory/600519_value.json` |
| **新闻缓存** | `market/news/{TICKER}.jsonl` | `market/news/600519.jsonl` |
| **资金流缓存** | `market/fundflow/{TICKER}.jsonl` | `market/fundflow/600519.jsonl` |
| **基本面缓存** | `market/fundamentals/{TICKER}.jsonl` | `market/fundamentals/600519.jsonl` |
| **分析师预期** | `market/consensus/{TICKER}.jsonl` | `market/consensus/600519.jsonl` |
| **公告缓存** | `market/announcements/{TICKER}.jsonl` | `market/announcements/600519.jsonl` |
| **板块时序** | `market/sectors/{source}_{type}.jsonl` | `market/sectors/eastmoney_concept.jsonl` |
| **自选列表** | `market/watchlist/{market_lower}.json` | `market/watchlist/cn.json` |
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

## 文件加载机制

| 数据类型 | 加载时机 | 缓存策略 | 查找复杂度 |
|---|---|---|---|
| K-line `.bin` | 首次查询时 `ByteBuffer.allocate()` + `FileChannel.read()` | 用后即弃（OS page cache 自动缓存；避免 Windows `MappedByteBuffer` 文件锁） | 二分搜索 O(log n) |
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

- **K-line**：文件名即索引。给定 `(market, ticker)` 直接定位文件，无需目录遍历。文件内部按日期排序，heap buffer 读取后用二分搜索定位日期范围。
- **诊断历史**：单文件，按时间自然追加。查询时线性扫描即可（年增长 ~7000 行，全量扫 <5ms）。
- **记忆/自选/配置**：启动时全量加载到内存 Map，运行时 O(1) 访问。写操作同步落盘。

---

## K-line 二进制格式

### V2 (当前版本，56 bytes/record)

```
每个 record 56 bytes，固定宽度，big-endian（Java ByteBuffer 默认）：

Offset  Size   Type     Field
0       4      int32    trade_date (epoch days since 1970-01-01)
4       8      float64  open
12      8      float64  high
20      8      float64  low
28      8      float64  close
36      8      int64    volume
44      8      float64  amount (成交额，元)
52      4      float32  _reserved (保留)
```

文件内 records 按 `trade_date` 升序排列。

### V1 (历史版本，44 bytes/record — 透明兼容)

旧格式无 amount 字段。读取时自动检测：若 `fileSize % 44 == 0 && fileSize % 56 != 0`，
则按 V1 格式读取，amount 默认填 0。无需显式迁移——`upsert()` 写入时自动升级为 V2 格式。

### Period 后缀约定

| 周期 | 文件命名 | 示例 |
|---|---|---|
| 日线 | `{TICKER}.bin` | `600519.bin` |
| 周线 | `{TICKER}_W.bin` | `600519_W.bin` |
| 月线 | `{TICKER}_M.bin` | `600519_M.bin` |

后缀通过 `KlineStore.Period` 枚举控制，`Period.DAILY` 为默认（无后缀）。
