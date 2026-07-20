# 数据规格 (DATA SPEC)

> freeway-agent v0.0.7+ | 定义从数据采集 → 持久化 → 分析消费的完整契约

---

## 一、数据域总览

本项目覆盖七大数据域，通过 `DataCategory` 枚举标识：

| 数据域 | Category | 示例数据 | 主要来源 |
|--------|----------|---------|---------|
| 行情 | `MARKET` | 实时报价、K线、技术指标 | Tencent, Sina, Yahoo, Baidu |
| 基本面 | `FUNDAMENTALS` | 财报、估值指标、分析师预期 | East Money, Infoway |
| 新闻 | `NEWS` | 财经新闻、快讯 | Cailian Press, East Money, Yahoo |
| 情绪 | `SENTIMENT` | 社区讨论、市场温度 | Xueqiu, Guba, Infoway |
| 资金 | `FLOW` | 资金流向、龙虎榜 | East Money |
| 政策 | `POLICY` | 上市公司公告、监管政策 | 巨潮资讯 Cninfo |
| 环境 | `CONTEXT` | 行业排名、概念板块、强势股 | East Money, 同花顺 Fuyao, Infoway |

---

## 二、数据源注册表

每个 `SourceAdapter` 贡献一个或多个 `DataTopic`，按 contribution 顺序决定回退优先级。

### 2.1 行情 (QUOTE)

| # | Adapter | 市场 | Cred | 回退位置 |
|---|---------|------|------|---------|
| 1 | tencent-quote | CN/US/HK | 9 | 主数据源 |
| 2 | sina-quote | US | 7 | US fallback |

### 2.2 K线 (KLINE / WEEKLY_KLINE / MONTHLY_KLINE)

| # | Adapter | 周期 | 市场 | Cred | 策略 |
|---|---------|------|------|------|------|
| 1 | db-kline | DAILY | CN | 8 | 本地存储优先 |
| 2 | mootdx-kline | DAILY/WEEKLY/MONTHLY | CN | 8 | CN fallback |
| 3 | sina-kline | DAILY/WEEKLY/MONTHLY | US | 6 | US主源 |
| 4 | yahoo-kline | DAILY | HK | 6 | HK主源 |

### 2.3 新闻 (NEWS)

| # | Adapter | 市场 | Cred | 特点 |
|---|---------|------|------|------|
| 1 | cailian-news | CN | 9 | 最快快讯 |
| 2 | news-cache | CN/US/HK | 8 | 本地回放 |
| 3 | eastmoney-news | CN/US/HK | 6 | 覆盖面广 |

### 2.4 情绪 (SENTIMENT)

| # | Adapter | 市场 | Cred | 特点 |
|---|---------|------|------|------|
| 1 | xueqiu-sentiment | CN | 7 | 机构/专业投资者 |
| 2 | guba-sentiment | CN | 3 | 散户情绪（反向指标） |

### 2.5 基本面 (FINANCIALS)

| # | Adapter | 市场 | Cred | 特点 |
|---|---------|------|------|------|
| 1 | eastmoney-fundamentals | CN/US/HK | 8 | 主源，多市场 |
| 2 | fundamentals-cache | CN/US/HK | 8 | 本地回放 |
| 3 | infoway-fundamentals | CN/US/HK | 7 | 备用，需 API Key |

### 2.6 资金流 (FUND_FLOW)

| # | Adapter | 市场 | Cred | 特点 |
|---|---------|------|------|------|
| 1 | eastmoney-fundflow | CN | 7 | 主源 |

### 2.7 信号/板块 (SIGNALS)

| # | Adapter | 市场 | Cred | 子数据 |
|---|---------|------|------|--------|
| 1 | eastmoney-signals | CN | 6-7 | 龙虎榜/一致预期/概念板块 |
| 2 | fuyao-sectors | CN | 5 | 同花顺概念板块 |

### 2.8 行业 (INDUSTRY)

| # | Adapter | 市场 | Cred | 特点 |
|---|---------|------|------|------|
| 1 | eastmoney-signals | CN | 6 | 申万行业排名 |
| 2 | infoway-market-sentiment | CN/US/HK | 7 | 市场温度+行业龙头 |
| 3 | fuyao-sectors | CN | 5 | 同花顺行业 |

### 2.9 政策/公告 (POLICY)

| # | Adapter | 市场 | Cred | 特点 |
|---|---------|------|------|------|
| 1 | cninfo-announcement | CN | 9 | 证监会指定披露平台 |

---

## 三、数据主题 → 分析师映射

每个分析师通过 `dataSpecs()` 声明数据需求，`LocalDataStore` 按需供应：

| 分析师 | Role | 消费的 Topic | 新鲜度 | 必需？ | 备注 |
|--------|------|-------------|--------|-------|------|
| MarketAnalyst | 技术 | — (不通过 DataFeed) | — | 是 | 直接使用预计算的 TechnicalSummary/WeeklySummary/RiskMetrics，不声明 dataSpecs |
| FundamentalsAnalyst | 基本面 | FINANCIALS, INDUSTRY | FUNDAMENTAL, NEWS_CYCLE | 是 | |
| SentimentAnalyst | 情绪 | NEWS, SENTIMENT | DAILY | 否 | |
| NewsAnalyst | 新闻 | NEWS | NEWS_CYCLE | 否 | |
| PolicyAnalyst | 政策 | NEWS, INDUSTRY | NEWS_CYCLE | 否 | |
| LockupAnalyst | 解禁 | NEWS, POLICY | NEWS_CYCLE | 否 | |
| HotMoneyAnalyst | 游资 | FUND_FLOW, NEWS, SIGNALS | INTRADAY, DAILY, DAILY | 否 | SIGNALS=龙虎榜/一致预期，非社区情绪 |

---

## 四、新鲜度阈值

统一调优点，定义在 `LocalDataStore.AGE_LIMITS`：

| Freshness | 时限 | 适用场景 |
|-----------|------|---------|
| `REALTIME` | ≥30秒 | QUOTE |
| `INTRADAY` | ≥1小时 | FUND_FLOW |
| `DAILY` | ≥1天 | KLINE |
| `NEWS_CYCLE` | ≥7天 | NEWS, SIGNALS, POLICY |
| `FUNDAMENTAL` | ≥30天 | FINANCIALS, CONSENSUS |
| `STABLE` | ≥90天 | WEEKLY_KLINE, MONTHLY_KLINE |

---

## 五、合并策略 (TopicNormalizer)

| Topic | 策略 | 行为 |
|-------|------|------|
| QUOTE | `mergeFirst` | 取credibility最高的有数据源 |
| KLINE/WEEKLY/MONTHLY | `mergeKline` | 按日期去重，高cred覆盖低cred |
| NEWS | `normalizeNews` | 全量合并，按标题去重（LinkedHashMap 保序） |
| SENTIMENT | `mergeText` | 合并所有文本，去重行 |
| FINANCIALS, FUND_FLOW, SIGNALS | `mergeFirst` | 取credibility最高 |
| INDUSTRY | `mergeFirst` | 取credibility最高 |
| POLICY | `mergeFirst` | 取credibility最高 |

---

## 六、持久化策略

### 6.1 持久化矩阵

| 数据 | 持久化 | 格式 | 位置 | 回测快照 |
|------|--------|------|------|---------|
| K线日/周/月 | ✅ | binary 56B/rec | `kline/{MKT}/{code}.bin` | ✅ 天然时序 |
| 新闻 | ✅ | JSONL | `news/{code}.jsonl` | ✅ date-filtered |
| 基本面 | ✅ | JSONL | `fundamentals/{code}.jsonl` | ✅ date-filtered |
| 资金流 | ✅ | JSONL | `fundflow/{code}.jsonl` | ✅ date-filtered |
| 分析师预期 | ✅ | JSONL | `consensus/{code}.jsonl` | ✅ date-filtered |
| 公告 | ✅ | JSONL | `announcements/{code}.jsonl` | ✅ date-filtered |
| 板块时序 | ✅ | JSONL | `sectors/{source}_{type}.jsonl` | ❌ 全局时序 |
| 概念板块(按股) | ❌ 直播 | — | — | — |
| 市场温度 | ❌ 直播 | — | — | — |
| 龙虎榜 | ❌ 直播 | — | — | — |

### 6.2 JSONL 行格式

```yaml
news/{code}.jsonl:
  {"date":"2026-07-05","title":"...","text":"..."}

fundamentals/{code}.jsonl:
  {"reportDate":"2026-06-30","revenue":123.45,"netProfit":67.89,"roe":15.2,"eps":3.21}

fundflow/{code}.jsonl:
  {"date":"2026-07-05","content":"主力净流入: +1.2亿 超大单: +0.5亿 ..."}

consensus/{code}.jsonl:
  {"date":"2026-07-05","fiscalYear":"2026","analystCount":12,"eps":2.50,"pe":20.0,"peg":1.2}

announcements/{code}.jsonl:
  {"date":"2026-07-05","title":"关于控股股东减持计划的公告","type":"股东减持","pdf":"https://..."}

sectors/{source}_{type}.jsonl:
  {"date":"2026-07-05","snapshot":[
    {"name":"人工智能","changePct":3.2,"stockCount":82,"leader":"002230"},
    {"name":"新能源汽车","changePct":2.1,"stockCount":120,"leader":"300750"}]}
```

### 6.3 K-line 二进制格式

K线数据使用**固定宽度二进制格式**存储，每个 record 56 bytes，big-endian（Java ByteBuffer 默认）：

```
Offset  Size   Type     Field         说明
0       4      int32    trade_date    epoch days since 1970-01-01
4       8      float64  open          开盘价
12      8      float64  high          最高价
20      8      float64  low           最低价
28      8      float64  close         收盘价
36      8      int64    volume        成交量 (股)
44      8      float64  amount        成交额 (元)
52      4      float32  _reserved     保留
```

- 文件内 records 按 `trade_date` 升序排列
- 文件路径：`kline/{MARKET}/{code}.bin`
- 多周期：`{code}.bin`=日线，`{code}_W.bin`=周线，`{code}_M.bin`=月线
- 旧版 V1 (44 bytes/record) 透明兼容读取（amount 默认 0），upsert 时自动升级
- 读取方式：`ByteBuffer.allocate()` + `FileChannel.read()` → 二分搜索（避免 Windows MappedByteBuffer 文件锁）
- 写入方式：全量重写（读入 TreeMap 合并新旧 bars → TRUNCATE_EXISTING 写回整个文件）

### 6.4 文件生命周期

| 阶段 | 行为 | 触发 |
|------|------|------|
| 创建 | 首次 fetch 时创建 JSONL / binary | `append()` / `upsert()` |
| 追加 | 每次 fetch 追加新行 | `append()` |
| 查询 | 按 asOf 日期过滤 / 二分搜索 | `query(code, asOf)` |
| 清理 | 永不过期（按需可加 maxAge） | 手动 |
| 回放 | `query(code, backtestDate)` 返回 asOf 前的数据 | backtest |

### 6.5 板块时序采集

| 项目 | 说明 |
|------|------|
| 采集时机 | 每日 15:30（收盘后） |
| 采集机制 | `SectorCollector.collectAll()` 在 data.scheduler 中运行 |
| 数据源 | East Money 概念板块/行业排名 |
| 文件 | `sectors/eastmoney_concept.jsonl` + `sectors/eastmoney_industry.jsonl` |
| 分析用途 | 板块热度、持续性、轮动检测 |

---

## 七、Credibility 评分标准

| 分值 | 定义 | 典型来源 |
|------|------|---------|
| 9-10 | 一手/权威实时 | 巨潮公告、腾讯行情 |
| 7-8 | 权威第三方/本地持久化 | 东方财富数据中心、Infoway API、db-kline、缓存 |
| 5-6 | 可靠聚合 | 新浪/雅虎行情、财联社新闻 |
| 3-4 | 社区/非结构化 | 雪球、股吧帖子 |
| 1-2 | 衍生/推断 | 行业排名、资金流估算 |

---

## 八、API 路由

### 8.1 数据层

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/quote/{code}` | 实时报价 |
| GET | `/api/quote/{code}/kline` | K线查询 |
| GET | `/api/cn/indicator/{code}/{name}` | 技术指标 (macd/rsi/kdj/boll/ma) |
| GET | `/api/sectors/trend?source=&type=&days=&topN=` | 板块趋势 |
| GET | `/api/data/stats` | 数据存储统计 |
| GET | `/api/data/freshness` | K线新鲜度 |
| POST | `/api/data/collect` | 触发采集 |

### 8.2 分析层

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/analysis/{code}[/stream]` | 全量诊断 (SSE流式) |
| GET | `/api/analysis/{code}/history` | 诊断历史 |
| GET | `/api/analysis/{code}/report` | HTML报告 |
| GET | `/api/compare?codes=...` | 多股对比 |
| GET | `/api/backtest/{code}` | 单股回测 |

### 8.3 存储/管理

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/memory` | 反思记忆列表 |
| GET/DELETE | `/api/memory/{code}` | 查看/清除记忆 |
| POST | `/api/memory/{code}/reflect` | 手动触发反思 |
| GET | `/api/watchlist/{market}` | 自选列表 |
| GET | `/api/alerts` | 预警列表 |

---

## 九、关键实现类

| 类 | 职责 | 位置 |
|---|------|------|
| `SourceAdapter` | SPI接口，定义fetch/name/topics/markets | `data/spi/` |
| `DataFeed` | 多源数据采集，failover/parallel策略 | `data/` |
| `LocalDataStore` | 本地优先数据访问层，cache-or-fetch | `data/store/` |
| `DataSession` | 单次诊断的数据会话，持有 asOfDate + 缓存 | `data/store/` |
| `TopicNormalizer` | 多源合并/去重/排序 | `data/` |
| `KlineStore` | K线二进制存储引擎（56B/rec, big-endian, 二分搜索） | `data/db/` |
| `*Cache` (6个) | JSONL持久化（News/Fundamentals/FundFlow/Consensus/Announcements/Sector） | `data/db/` |
| `DataCollector` | K线定时采集 | `data/db/` |
| `SectorCollector` | 板块定时采集 | `data/db/` |
| `DataService` | 数据门面，组装 StockInfo + Enricher + Quote | `data/` |
| `BaseAnalyst` | 分析师模板方法（含 protected dataSpecs()） | `analysis/analyst/` |
| `DataSpec` | 数据规格记录(topic, freshness, minItems, allowFetch) | `data/spi/` |
