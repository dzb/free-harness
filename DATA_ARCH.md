# 数据存取架构 (DATA ARCHITECTURE)

> freeway-agent v0.0.10+ | 从采集到消费的完整数据流设计

---

## 一、总体架构分层

```
┌─────────────────────────────────────────────────────────────┐
│  CLI (freeway-agent-cli)   │  Web UI (freeway-agent-web)   │  外部接口层
│  picocli 20+ 子命令        │  Vue 3 + Naive UI + Pinia    │  (HTTP/SSE)
└────────────────────────────┴───────────────────────────────┘
        │  HTTP REST + SSE           │  HTTP REST + SSE
        ▼                            ▼
┌─────────────────────────────────────────────────────────────┐
│  HTTP Routes (DataHandlers + AnalysisHandlers)              │  路由层
│  30+ endpoints, 每个 RouteHandler @Inject 注入依赖          │
└─────────────────────────────────────────────────────────────┘
        │
        ▼
┌─────────────────────────────────────────────────────────────┐
│  AnalyseGraph (DAG)                                         │  分析引擎层
│  23 nodes, FlowDriver virtual-thread 并行                   │
│  ┌─────────┐ ┌──────────┐ ┌────────┐ ┌──────┐ ┌────┐     │
│  │Collect  │ │7 Analyst │ │Manager │ │Debate│ │ PM │     │
│  │(fetch   │→│(parallel)│→│(tools) │→│(bull │→│(pm) │     │
│  │ +calc)  │ │          │ │        │ │ /bear)│ │    │     │
│  └─────────┘ └──────────┘ └────────┘ └──────┘ └────┘     │
└─────────────────────────────────────────────────────────────┘
        │
        ▼
┌─────────────────────────────────────────────────────────────┐
│  LocalDataStore + DataSession                                │  数据访问层
│  cache-or-fetch 语义 + 回测日期注入                           │
│  ┌──────────┐ ┌──────────────┐ ┌────────────────┐          │
│  │DataFeed  │ │TopicNormalizer│ │ *Cache (x6)   │          │
│  │(adapter) │→│(merge/dedup) │→│JSONL/Binary    │          │
│  └──────────┘ └──────────────┘ └────────────────┘          │
└─────────────────────────────────────────────────────────────┘
        │
        ▼
┌─────────────────────────────────────────────────────────────┐
│  SourceAdapter SPI (15 个实现)                               │  数据源层
│  tencent, sina, yahoo, mootdx, eastmoney, cailian,          │
│  xueqiu, guba, cninfo, infoway, fuyao, baidu               │
└─────────────────────────────────────────────────────────────┘
        │
        ▼
┌─────────────────────────────────────────────────────────────┐
│  外部数据源: 腾讯/新浪/Yahoo/东方财富/财联社/巨潮/Infoway...  │  互联网
└─────────────────────────────────────────────────────────────┘
```

---

## 二、数据生命周期

### 2.1 三种采集模式

```
模式 A: 按需直播 (On-demand Live)
─────────────────────────────────
触发: 用户发起诊断 (GET /api/analysis/{code})
路径: SourceAdapter.fetch() → DataFeed -> DataItem -> Analyst (一次性)
特点: 每次诊断实时拉取，不经过本地缓存
适用: QUOTE, 概念板块标签 (轻量、变化快)

模式 B: Cache-or-Fetch (缓存优先)
─────────────────────────────────
触发: Analyst.dataSpecs() 声明需求 → LocalDataStore 自动解析
路径: 
  1. DataSession 缓存中有? → 直接返回
  2. 本地 JSONL 文件有且未过期? → 读文件返回
  3. 否则 → DataFeed.fetch() → 持久化到 JSONL → 返回
适用: NEWS, FINANCIALS, FUND_FLOW, POLICY (中等量、可复用)

模式 C: 定时批量采集 (Scheduled Collection)
─────────────────────────────────
触发: data.scheduler RuntimeHook (每日 15:30)
路径: DataCollector.collectAll() / SectorCollector.collectAll()
   → 批量从远端拉取 → 写入本地存储 (K-line binary / SectorCache JSONL)
特点: 增量更新 (只拉新的), 带进度事件
适用: K线, 板块日快照 (大数据量、固定频率)
```

### 2.2 采集流程时序

```
┌──────────────┐     ┌──────────────┐     ┌──────────────┐
│  15:30 触发   │     │  SectorCollector │     │  DataCollector   │
│ (data.scheduler)──→│  .collectAll()  │     │  .collectAll()   │
└──────────────┘     └──────┬───────┘     └──────┬──────────┘
                           │                    │
                           ▼                    ▼
                    ┌──────────────┐     ┌──────────────┐
                    │ fetchIndustry│     │ mootdx.kline  │
                    │  Ranking()   │     │  (仅增量)     │
                    │ fetchHotCon- │     │ KlineStore    │
                    │  cepts()     │     │  .upsert()    │
                    └──────┬───────┘     └──────┬──────────┘
                           │                    │
                           ▼                    ▼
                    ┌──────────────┐     ┌──────────────┐
                    │ SectorCache  │     │ kline/CN/    │
                    │ .append()    │     │ 600519.bin   │
                    └──────────────┘     └──────────────┘
```

---

## 三、数据访问层 (LocalDataStore)

### 3.1 核心语义：Cache-or-Fetch

这是整个数据存取的**最核心模式**：

```
Analyst 请求数据 (通过 DataSpec)
        │
        ▼
┌─────────────────────┐
│ 1. DataSession      │── 命中 → 直接返回 (同次诊断内共享)
│    (per-diagnosis   │
│     memory cache)   │
└─────────┬───────────┘
          │ 未命中
          ▼
┌─────────────────────┐
│ 2. 持久化缓存       │── 新鲜且足够 → 返回
│    (JSONL / Binary) │      (根据 Freshness 判断)
│    按 asOf 日期过滤 │
└─────────┬───────────┘
          │ 过期或不存在
          ▼
┌─────────────────────┐
│ 3. DataFeed.fetch() │── 直播拉取
│    遍历 Adapter     │      (failover 链)
│    返回 DataItem[]  │
└─────────┬───────────┘
          │
          ▼
┌─────────────────────┐
│ 4. 写入持久化缓存   │── 下次复用
│    Cache.append()   │      同时写回 DataSession
└─────────────────────┘
```

### 3.2 DataSpec 数据契约

每个 Analyst 通过 `dataSpecs()` 声明数据需求：

```java
// 声明式数据契约
List<DataSpec> dataSpecs() {
    return List.of(
        DataSpec.of(DataTopic.FINANCIALS, Freshness.FUNDAMENTAL),
        DataSpec.of(DataTopic.INDUSTRY, Freshness.NEWS_CYCLE)
    );
}
```

`LocalDataStore` 据此决定：
- **Topic** → 找哪些 Adapter
- **Freshness** → 缓存是否过期
- **minItems** → 数据够不够用
- **allowFetch** → 是否允许直播

### 3.3 DataSession 生命周期

```
诊断开始
  │
  ├→ store.newSession(code, market, btDate)
  │     ├─ session 缓存 ConcurrentHashMap
  │     ├─ 持有 backtestDate (回测模式下限制数据可见性)
  │     └─ 绑定 stockCode + market
  │
  ├→ Analyst 调用 store.query(session, dataSpec)
  │     ├─ 检查 session 缓存 → 命中返回
  │     ├─ 检查持久化缓存 → 新鲜返回
  │     ├─ DataFeed.fetch() → 直播
  │     └─ 写入 session 缓存 + 持久化
  │
  └→ 诊断结束 → session 丢弃 (GC)
```

---

## 四、数据持久化层

### 4.1 三种存储后端

```
┌──────────────────────────────────────────────────────────┐
│                    持久化层                                │
├─────────────┬───────────────┬────────────────────────────┤
│  Binary      │  JSONL         │  JSON                    │
│  (KlineStore)│  (6 *Cache)    │  (单例状态)               │
├─────────────┼───────────────┼────────────────────────────┤
│ 固定record  │ append-only    │ 全量读/全量写              │
│ 56B/rec     │ 按时间行追加    │ 启动时加载到内存           │
│ LE byte     │ 回测按 asOf 过滤│ 写时同步落盘              │
│ 二分搜索     │ 每行 100-500B │                           │
├─────────────┼───────────────┼────────────────────────────┤
│ K线数据      │ 新闻/基本面/   │ 自选/持仓/预警/配置        │
│             │ 资金/公告/     │                           │
│             │ 预期/板块      │                           │
└─────────────┴───────────────┴────────────────────────────┘
```

### 4.2 Binary Store (KlineStore)

K线数据是唯一使用**固定宽度二进制格式**的存储类型，每 record 56 bytes，little-endian：

```c
struct KLineRecord {
    int32   trade_date;    // epoch days since 1970-01-01 (offset 0)
    float64 open;          // 开盘价 (offset 4)
    float64 high;          // 最高价 (offset 12)
    float64 low;           // 最低价 (offset 20)
    float64 close;         // 收盘价 (offset 28)
    int64   volume;        // 成交量 (offset 36)
    float64 amount;        // 成交额 (offset 44)
    float32 _reserved;     // 保留字节 (offset 52)
};                         // total = 56 bytes
```

| 属性 | 说明 |
|------|------|
| 文件 | `kline/{MARKET}/{code}.bin` |
| 周期后缀 | 日线无后缀, 周线 `_W`, 月线 `_M` |
| 排序 | 按 `trade_date` 升序 |
| 读取 | `FileChannel.map()` → 二分搜索 O(log n) |
| 写入 | `DataCollector` 增量 upsert |
| 迁移 | V1 (44B) 自动迁移到 V2 (56B) |

### 4.3 JSONL Cache 模式

所有 Cache 遵循统一接口模式（非正式 interface，duck-typing）：

```java
class XxxCache {
    // 构造: 接收 Path baseDir, 解析到子目录
    XxxCache(Path baseDir)

    // 写: append-only, 捕获 IOException 只 warn 不抛
    void append(String code, ... data, LocalDate date)

    // 读: 返回 asOf 日期之前的数据, 空=无数据
    List<String> / String query(String code, LocalDate asOf)

    // 内部: 文件路径解析
    private Path file(String code)
}
```

| Cache | append 数据 | query 返回 |
|-------|------------|-----------|
| NewsCache | `NewsArticle` | `List<String>` 标题+摘要 |
| FundamentalsCache | `FinIndicator` | `String` 格式化文本 |
| FundFlowCache | `String` content | `List<String>` 内容行 |
| ConsensusCache | `ConsensusRecord` | `List<String>` 格式化预期 |
| AnnouncementsCache | `CninfoAnnouncement` | `List<String>` 公告标题 |
| SectorCache | `SectorEntry[]` 快照 | `List<SectorDay>` 日序列 |

---

## 五、数据流全景（一次诊断的数据旅程）

以下以 `600519.SH` 全量诊断为例，展示一条数据从源到 LLM 的完整路径：

```
Step 1: HTTP 请求到达
───────────────
GET /api/analysis/600519/stream
  → AnalysisHandlers.DiagnosisStream
  → AnalyseGraph.diagnose("600519", CN, listener)

Step 2: Collect 节点 (数据采集)
───────────────
2a. 创建 DataSession
    store.newSession("600519", CN, null)  // null = 实时, 非回测

2b. 并行获取基础数据
    ├─ dataFeed.fetch(QUOTE, "600519", CN)  → 股票名 "贵州茅台"
    │     → TencentQuoteAdapter.fetch()
    │     → 腾讯行情 HTTP → 解析 GlobalQuote
    │
    └─ klineRepo.query("600519", CN, from, to)
          → KlineStore 本地 binary 读 250 天 K 线
          → 如不足: DataFeed.collect(KLINE, ...) 直播补全
          → mootdx-kline / BaiduKLineClient / db-kline

2c. 计算技术指标 (纯本地, 不调用外部 API)
    ├─ TechnicalSummary.compute(bars)  → 技术面摘要
    ├─ WeeklySummary.compute(bars)     → 周线共振
    └─ RiskMetrics.compute(closes)     → 波动率/VaR/夏普

2d. 直播拉取 PE/PB (用于 PM prompt)
    quoteClient.fetchOne("600519", CN) → PE_TTM, PB

Step 3: 7 个分析师并行运行 (FlowDriver virtual-thread)
───────────────
每个分析师通过 DataSession 按需请求数据:

MarketAnalyst:         KLINE (来自本地 binary, 已就绪)
FundamentalsAnalyst:   FINANCIALS + INDUSTRY
    ├─ DataSession 无缓存
    ├─ FundamentalsCache.query("600519", today) → 无/过期
    ├─ DataFeed.fetch(FINANCIALS, "600519", CN)
    │     ├─ EastMoneyFundamentalsAdapter  (cred 8)
    │     │   → FundamentalsClient.fetch() → East Money HTTP
    │     └─ InfowayFundamentalsAdapter    (cred 7, 可选 API Key)
    │       → InfowayClient.fetchStatistics()
    ├─ 写入 FundamentalsCache JSONL
    └─ 返回给 Analyst → 构建 prompt 上下文

SentimentAnalyst:     NEWS + SENTIMENT
NewsAnalyst:          NEWS
PolicyAnalyst:        NEWS
LockupAnalyst:        NEWS + POLICY 🆕 (Cninfo 公告)
HotMoneyAnalyst:      FUND_FLOW + NEWS + SENTIMENT

Step 4: QualityGate → Manager → Debate → PM
───────────────
所有数据已就绪, 后续节点只读取 FlowContext 中的分析结果,
不再直接访问数据层。PM 最终从 DataSession 读 PE/PB 等值。

Step 5: 诊断完成
───────────────
├─ DiagnosisMemory.markPending() → 写 memory/{code}.json
├─ DiagnosisStore 追加 → history.jsonl
├─ 清理 Checkpoint
└─ 断开 SSE 连接
```

---

## 六、并发模型

### 6.1 三层并发

```
┌────────────────────────────────────────────────────┐
│ 第1层: HTTP 请求级                                  │
│ 每个 HTTP 请求一个虚拟线程 (Freeway 容器处理)         │
└────────────────────────────────────────────────────┘
        │
        ▼
┌────────────────────────────────────────────────────┐
│ 第2层: DAG 节点级 (FlowDriver)                      │
│ VirtualThreadPerTaskExecutor                        │
│                                                     │
│  7 个 Analyst ---[parallel]--- 互不等待              │
│  3 轮 Debate    ---[sequential]--- 每轮等待前一轮    │
│  2 轮 Risk      ---[sequential]--- 同上              │
└────────────────────────────────────────────────────┘
        │
        ▼
┌────────────────────────────────────────────────────┐
│ 第3层: 数据获取级 (DataFeed.collect)                 │
│ 同一个 Topic 的多个 Adapter 并行拉取                  │
│                                                     │
│  FINANCIALS 的请求进来:                              │
│  ├─ EastMoneyFundamentalsAdapter → HTTP (vthread)   │
│  └─ InfowayFundamentalsAdapter   → HTTP (vthread)   │
│  30s timeout, 先到先得, 取 credibility 最高          │
└────────────────────────────────────────────────────┘
```

### 6.2 线程安全设计

| 组件 | 线程安全策略 |
|------|------------|
| `KlineStore` | 文件级别无共享 (per-stock per-file), `FileChannel` 是线程安全的 |
| `*Cache` | No shared mutable state, `Files.writeString` append 原子操作 |
| `DataSession` | `ConcurrentHashMap` + 每诊断单线程访问 |
| `SearchCache` | `ConcurrentHashMap<String, SearchEntry>` |
| `DataFeed` | 无状态, 每次 `collect()` 创建新的 `ExecutorService` |
| `FlowContext` | 非线程安全, 但 FlowDriver 保证同一时刻单节点单线程写入 |

---

## 七、回测数据流 (Point-in-Time Replay)

回测模式是数据存取的关键约束 —— 所有数据查询必须携带 `asOfDate`：

```
诊断时间: 实时模式                   诊断时间: 回测模式
                                        │
today = 2026-07-05                      │
                                        │
Analyst 请求:                           Analyst 请求:
"给最新的基本面数据"                     "给 at 2026-01-15 的基本面数据"
                                        │
store.query(FINANCIALS, null)           store.query(FINANCIALS, "2026-01-15")
  ├─ 查 FundamentalsCache                ├─ 查 FundamentalsCache
  │   取最新一条                          │   取 reportDate ≤ 2026-01-15 的最后一条
  └─ 如无: 直播拉取                       └─ 如无: 返回空 (不直播!)
       (允许 fetch)                            (allowFetch = false)
```

实现机制：
- `DataSession` 持有 `backtestDate` 参数
- `LocalDataStore` 所有 `query()` 调用传入 `asOfDate`
- `DataSpec.cacheOnly()` 在回测模式下阻止直播拉取
- `SourceAdapter.fetch(topic, code, market, asOfDate)` 支持日期感知

---

## 八、SSE 事件流

数据采集和诊断过程通过 SSE 实时推送进度：

```
客户端 ← SSE (text/event-stream) ─── 服务端
                                            │
 │  ← event: data-collect     progress: 10% │  DataCollector.start()
 │  ← event: data-collect     progress: 50% │
 │  ← event: data-collect     progress: 100%│
 │                                           │
 │  ← event: node-progress    "技术分析中..."│  MarketAnalyst.analyze()
 │  ← event: node-progress    "基本面分析中" │  FundamentalsAnalyst.analyze()
 │  ← event: node-progress    "多空辩论第1轮"│  BullBearDebate
 │  ← event: node-progress    "组合经理决策" │  PM.finalDecide()
 │                                           │
 │  ← event: diagnosis-done   result: {...}  │
```

通过 `DiagnosisEvent.Listener` 回调 + `NodeEmitter.NODE_PROGRESS` 映射，
23 个 DAG 节点映射到 0-100 进度值。

---

## 九、容错设计

### 9.1 降级策略

| 故障场景 | 行为 | 影响 |
|---------|------|------|
| 某个 Adapter HTTP 超时 | DataFeed 跳过，30s 超时自动放弃 | 该源数据缺失，其他源继续 |
| 所有 Adapter 挂掉 | TopicNormalizer 返回空 DataItem | Analyst 触发 retry, 3次后使用 failMessage |
| 本地缓存文件损坏 | parse 异常被 catch，返回空列表 | 下次诊断重新直播拉取 |
| API Key 未配置 | InfowayAdapter.isEnabled()=false | 不参与采集，无影响 |
| K线数据陈旧 | DataFeed 自动触发收集 | 增加首次诊断延迟 ~5s |
| 诊断中断 | Checkpoint 保存 ctx 到 JSON | 下次诊断从断点恢复 |

### 9.2 优雅降级链 (Graceful Degradation)

```
最理想:    多源并行 → 取 credibility 最高
            │
降级1步:   主源失败 → failover 到次源
            │
降级2步:   所有直播源失败 → 读缓存 (即使过期)
            │
降级3步:   缓存也无 → Analyst 输出 "数据暂不可用"
            │
           PM 综合时降低该分析师权重
```

---

## 十、关键接口一览

### 10.1 SourceAdapter (生产者接口)

```java
interface SourceAdapter {
    String name();                          // 唯一标识
    Set<DataTopic> topics();                // 生产哪些 Topic
    Set<Market> markets();                  // 覆盖哪些市场
    List<DataItem> fetch(topic, code, mkt); // 核心方法
    default boolean isEnabled();            // 开关
}
```

### 10.2 DataSpec (消费者契约)

```java
record DataSpec(
    DataTopic topic,       // 要什么
    Freshness freshness,   // 要多新鲜
    int minItems,          // 最少要几条
    boolean allowFetch     // 允许直播吗
) {}
```

### 10.3 Analyst (消费者接口)

```java
interface Analyst {
    String role();                           // 角色名
    String label();                          // 中文标签
    List<DataSpec> dataSpecs();              // 数据需求声明
    void analyze(FlowContext ctx);           // 执行分析
    String summary();                        // 结果摘要
    String sentiment();                      // 情绪判断
}
```

### 10.4 LocalDataStore (数据中介)

```java
class LocalDataStore {
    DataSession newSession(code, market, btDate);
    List<DataItem> query(session, dataSpec);  // cache-or-fetch
    String querySearchCache(...);
    void putSearchCache(...);
}
```

### 10.5 Collector (定时采集)

```java
class DataCollector {
    int collectAll();       // K线 + 存储
    int collectOne(code);   // 单只
}

class SectorCollector {
    int collectAll();       // 板块快照
    void collectForStock(code); // 个股关联板块
}
```

---

## 十一、完整数据存取矩阵

| 访问模式 | 读取路径 | 写入路径 | 一致性保证 |
|---------|---------|---------|-----------|
| K线查最近250天 | `KlineStore.query()` → mmap → 二分搜索 | `DataCollector` → upsert | 文件锁 + 增量 upsert |
| 新闻查最近7天 | `LocalDataStore` → cache-or-fetch → `NewsCache.query()` | `EastMoneyNewsAdapter` → `append()` | 最终一致 |
| 基本面查最近4期 | `LocalDataStore` → cache-or-fetch → `FundamentalsCache.query()` | `EastMoneyFundamentalsAdapter` → `append()` | 最终一致 |
| 板块趋势查30天 | `SectorCache.query()` → JSONL 线性扫描 | `SectorCollector` → 每日15:30 `append()` | 每日快照 |
| 实时报价 | `DataFeed.fetch(QUOTE)` → 直播 (无缓存) | 不持久化 | 无状态 |
| 诊断记忆 | `DiagnosisMemory.getPastContext()` → 内存 Map | `markPending()` → JSON 文件 | 诊断结束时写 |
| 诊断历史 | `DiagnosisStore` → JSONL 线性扫描 | 诊断完成 → 追加 | 最终一致 |

---

## 十二、设计的核心原则

1. **本地优先** — 所有直播数据都缓存到本地 JSONL，下次优先读本地
2. **写一次读多次** — JSONL 是 append-only 的，不修改历史
3. **回测兼容** — 所有缓存带日期戳，支持 `asOfDate` 点回放
4. **优雅降级** — 任何外部源不可用时，系统继续运行，只是数据精度降低
5. **声明式契约** — Analyst 声明 `DataSpec`，数据层自动满足
6. **无共享状态** — 每个组件自己管理持久化，不依赖全局锁
