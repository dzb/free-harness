# 数据层 V2 设计：通用数据模型 × 源收敛 × 复权因子

> 状态: 现行架构（CN 日线 raw + 复权因子；落点见 STORAGE.md 与 docs/data-layer-v3.md）

## 1. 数据需求矩阵（回测 / 评分 / 诊断）

| 数据类 | 回测 | 评分 | 诊断 | 口径/时效要求 |
|---|---|---|---|---|
| 日线 OHLCV | ✓ 必须 | ✓ 动量/52周/量能 | ✓ | **复权价（前复权为主）+ raw 并存** |
| 周/月线 | ✓ | ✓ | ✓ | 100% 由日线派生（口径跟随日线） |
| **复权因子**（分红/送转/配股事件） | ✓ 计算复权价 | 间接 | — | 事件流（ex_date 粒度） |
| 行情快照 | — | — | ✓ | 实时，≤15s 新鲜度 |
| 财报（利润表/ROE/增速） | — | ✓ 核心因子 | ✓ | 报告期序列 ≥16 期 |
| 估值（PE/PB/PS/PCF） | — | ✓ | ✓ | 快照（TTM/MRQ） |
| 资金流 | — | ✓ FLOW 因子 | ✓ | 日级 |
| 情绪 | — | ✓ SENTIMENT | ✓ | 文本/分数 |
| 信号（龙虎榜/涨停池/异动/热榜） | — | — | ✓ 游资分析师 | 日级/当日快照 |
| 行业/概念归属 | — | ✓ industry 字段 | ✓ | 慢变（日同步足够） |
| 新闻/公告 | — | — | ✓ | 当日文本 |
| 交易日历 | ✓ | ✓ | ✓ | 官方（已接 hithink 同步） |

## 2. 通用数据结构：多源填充的字段级模型

### 2.1 模型（延续现有 SourceAdapter/DataFeed 管道，明确字段粒度）

```java
/** 一个数据字段（如 "kline.daily"、"valuation.pe_ttm"）的多源填充结果。 */
public record MarketDataField<T>(
    String fieldId,            // "kline.daily.cn" / "valuation.pe_ttm" …
    String stockCode,
    T value,                   // 生效值：主源成功=主源值，主源失败=替补源值
    String source,             // 生效源标识（"tencent"/"hithink"/"eastmoney"…）
    int credibility,           // 生效源可信度 1-10
    Instant timestamp,         // 数据时间
    List<SourceCandidate<T>> candidates  // 全部源候选（含失败原因，可观测）
);

/** 单源候选：成功或失败都保留，供健康度观测与降级决策。 */
public record SourceCandidate<T>(String source, int credibility, T value,
                                 boolean ok, String error, long latencyMs);
```

### 2.2 填充语义（主源优先 + 替补兜底）

```
填充字段 fieldId:
  1. 按源注册序（主源 → 替补源 → 本地缓存兜底）并行采集
  2. 主源成功 → value = 主源值（credibility 最高者胜出，延续 TopicNormalizer 语义）
  3. 主源失败（限流/故障）→ 替补源自动顶上，消费方无感
  4. 所有候选保留在 candidates 中（/api/datafeed 健康观测用）
```

### 2.3 与现状的映射

| 现状 | V2 |
|---|---|
| `SourceAdapter`（19 个） | 不变（声明 topics/markets） |
| `DataFeed.collect()`（并行+credibility 合并） | 不变（已是"多源→单字段"管道） |
| `DataItem`（单源条目） | 保留；新增 `MarketDataField` 聚合视图（candidates 保留失败源） |
| 隐式 credibility 排序 | **显式主备配置**：`DataModule` 注册序 = 主→备（已隐含，文档化 + 收敛冗余源） |

## 3. 源收敛矩阵（主源 + 替补源，移除多余源）

| 数据类 | 主源 | 替补源 | 移除 |
|---|---|---|---|
| CN 行情 | 腾讯 tencent-quote | **hithink prices/snapshot（新增 HiThinkQuoteAdapter, cred 8）** | — |
| US 行情 | 腾讯（tencent-quote 已含 US） | 新浪 sina-quote | — |
| HK 行情 | 腾讯 | —（hithink 无 HK，接受单点） | — |
| CN 日线（读取） | 本地 db-kline | **hithink historical（新增 HiThinkKLineAdapter）** + Baidu | **Mootdx（半废，移除）** |
| US 日线 | 新浪 UsKLineClient | SinaKLineAdapter（同为新浪系，去重后留一） | SinaKLineAdapter 移除（与 UsKLineClient 同源重复） |
| HK 日线 | Yahoo yahoo-kline | —（接受单点） | — |
| 新闻 | 财联社 cailian-news | 东财 eastmoney-news | news-cache 保留（缓存层非源） |
| 财报 | 东财 eastmoney-fundamentals | fundamentals-cache（本地缓存） | — |
| 资金流 | 东财 eastmoney-fundflow | volume-price-fundflow（价量推导） | — |
| 情绪 | 东财 guba | —（无免费替代，接受） | — |
| 信号 | **hithink-signals（cred 8）** | eastmoney-signals | — |
| 概念归属 | 东财 concept-blocks | — | — |
| 行业归属 | 东财 f127（StockInfoEnricher） | — | — |
| 公告 | 巨潮 cninfo | —（官方权威，接受） | — |
| **复权因子** | **hithink corporate-actions** | 腾讯 qfq/raw 比值推导（自算 fallback） | — |
| 交易日历 | hithink trading-days | 静态节假日表 | — |

**移除清单**：`MootdxClient`/`MootdxKLineAdapter`（TDX 公共服务器实测空返回，测试全 skip）、`SinaKLineAdapter`（与 UsKLineClient 同源重复）、`TickFlow*`（免费层实测空返回；完整服务需 key，保留文件不注册）。19 → 16 适配器。

## 4. 日线：原始数据 + 复权因子

### 4.1 存储（双轨过渡）

```sql
-- ① 日线存 raw（adjust=NONE），腾讯 day 接口（已验证可用）
kline_daily (market, code, trade_date, open, high, low, close, volume, amount, adjust=NONE)

-- ② 新增复权因子事件表（新）
CREATE TABLE IF NOT EXISTS adjustment_factors (
    market           CHAR(2)       NOT NULL,
    code             CHAR(6)       NOT NULL,
    ex_date          DATE          NOT NULL,   -- 除权除息日
    dividend_per_share DECIMAL(12,4),          -- 每股现金分红（税前）
    per_share_bonus  DECIMAL(12,4),            -- 每股送转比例
    allotment_ratio  DECIMAL(12,4),            -- 配股比例
    allotment_price  DECIMAL(12,4),            -- 配股价
    PRIMARY KEY (market, code, ex_date)
)
```

存量 QFQ 数据保留（腾讯 qfq 历史），新写入一律 raw + 因子；`hasAdjust` + 混口径告警机制继续兜底双轨。

### 4.2 因子来源（实测修正：每日因子比值法）

> **实测发现（2026-08-22）**：hithink `corporate-actions` 事件流**不完整**
> （600183 于 2025-09-25 实际除权跳空 1.01 元/股 ≈ 每股 1.0 分红，事件流只返回
> 0.4；契约明确不返回配股）→ 事件流不可作为唯一因子源。
> 同花顺官方 forward 与腾讯 qfqday 逐日对比**完全一致**（18.16/18.00 等），
> 确认两者均为标准算法。

- **主源：每日因子比值法** — `factor(t) = qfq(t)/raw(t)`（切换时用存量 qfq 与
  新拉 raw 生成，零额外请求），分段台阶自动涵盖分红/送转/配股全部事件，
  与腾讯 qfq / 同花顺官方 forward 实测 100% 一致（640/640 日，价差 0）。
- 全量：hithink `adjustment-factors` Parquet dump（含配股，Phase 2/V2-E）
  可直接灌入同一张每日因子表，因子源与行情源解耦。
- `corporateActions()` 保留为观测/校准工具，不作为写入源。

### 4.3 复权计算（读取侧）

```java
// KLineStore 新增口径参数查询：读 raw bars + 因子 → 本地计算前复权/后复权
List<KLineBar> query(code, market, period, from, to, adjust)   // NONE 直读 / QFQ 前复权 / HFQ 后复权

// 前复权（QFQ）：asOf=null 以最新交易日为锚，历史价 × 累计因子
// 后复权（HFQ）：以最早数据为锚
// 周/月线：仍由日线派生（deriver 跟随日线口径，天然兼容）

// B6 PIT 重载：评分/回测必须用 asOf 锚定
query(code, market, period, from, to, adjust, LocalDate adjustAsOf)
batchQuery(market, period, from, to, adjust, LocalDate adjustAsOf)
// QFQ + asOf：raw(t) × f(t) / f(asOf)（t ≤ asOf；未来除权事件在分子分母抵消）
// 存量非 NONE（QFQ/HFQ）行无法重锚：adjustAsOf 非空时显式抛 AdjustmentMismatchException
```

### 4.4 消费方改造

| 消费方 | 改动 |
|---|---|
| `FactorEngine` / `ScoringSignalProvider` / `BatchFactorPipeline` / `BatchScoreEngine` | query 显式传 `ADJUST_QFQ` + `adjustAsOf`（动量/52周/估值 PIT 复权价） |
| `KLineMarketDataAccess`（回测） | 显式传口径；回测口径策略可配置（默认 QFQ） |
| `DataHandlers`（图表） | 图表默认 QFQ（与现状一致） |
| `PeriodKLineDeriver` | 无改动（跟随日线口径） |

### 4.5 收益

1. **解除"腾讯 qfq 唯一写入源"单点**：任何能提供 raw 的源（腾讯 day / hithink / Baidu raw）+ 官方因子即可重建复权价
2. **口径自控**：前/后复权任意切换，不再依赖源的前复权行为（Baidu raw 标 QFQ 的妥协消失）
3. **回测更严谨**：历史回放可用当时真实分红事件（因子按 ex_date 生效），避免前复权"未来信息泄漏"

### 4.4 开放复权因子事件机制（V2-F）

复权因子事件的来源**可插拔**，任何来源可写事件表、即可完成某只股票的复权：

```
事件来源（任意）                   事件表              因子表              读取
├─ hithink corporate-actions  ──▶  corporate_events ──▶ adjustment_factors ──▶ 复权价
├─ hithink dump Parquet(含配股) ──▶  (开放 upsert)     (每日因子)           (raw × factor)
└─ 手动 POST /api/data/factors/{code} ──▶ 事件参数
```

- `CorporateEventStore`：事件表（market/code/ex_date/分红/送转/配股/来源/时间），
  幂等覆盖，可审计
- `AdjustmentFactorStore.generateFactorsFromEvents(raw, events)`：事件 + raw(P_prev)
  → 每日因子（除权参考价法，factor(t) = ∏_{ex_date > t} adj；除权日当天不含
  当天事件，与腾讯 qfq / 比值法语义一致）
- `AdjustmentFactorSyncService.syncFromEvents(code)`：事件表 → 因子表链路
- HTTP：`GET/POST /api/data/factors/{code}` — 查询事件 / 传事件参数立即复权
  （POST body: `[{"exDate":"2026-06-05","dividendPerShare":0.8,...}]`）

> 事件法（理论台阶，独立可解释）与比值法（逐日复现腾讯，默认精确路径）
> 互为独立推导路径，可交叉校验；差异通常 <0.0001（除权日当天腾讯内部
> 复权算法的舍入除外）。

### 4.6 股息率口径（ValuationService）

估值工具的「近 12 个月股息率」不是只读东财 `RPT_SHAREBONUS_DET`，而是：

1. **本地 `corporate_events`**（hithink/手动/官方 dump，已核验的除权事件）；
2. **东财分红明细**（远端历史记录）；
3. 按 `ex_date` 合并去重：同日记录本地字段优先、缺失字段由远端补全；
4. 只统计 `ex_date ∈ [asOf-12个月, asOf]` 且 `dividend_per_share > 0` 的现金分红；
5. `股息率 = 近 12 个月每股现金分红合计 / 现价 × 100`，保留 2 位小数。

这样做的原因：东财接口的「实施分配」记录会漏掉中期分红（例如 2026-09-24），
只查远端会把股息率算少；本地事件层已经过复权/因子链路核验，作为优先来源。
未来除权日不进入窗口，避免把已公告未实施的分红提前计入。

边界：只计现金分红，不计送转/配股；同一除权日以本地为准；接口失败时退化为
本地事件（或空），不阻断估值快照；事件来源质量由 `corporate_events` 的
source/coverage 账本审计。

## 5. 实施阶段

| 阶段 | 内容 | 验收 |
|---|---|---|
| **V2-A（本次）** | 设计文档 + `adjustment_factors` 表 + `KLineStore.query(adjust)` 复权计算 + `HiThinkClient.corporateActions()` | 编译 + 117 测试绿 |
| **V2-B** | 因子同步服务 + 腾讯 day(raw) 写入改造（DataCollector/DataBackfillService） | 新数据 NONE 入库 + 因子表有数据 |
| **V2-C** | 消费方显式口径（评分/回测/图表） | 评分/回测结果与 QFQ 存量一致 |
| **V2-D** | 源收敛：移除 Mootdx/SinaKLineAdapter、新增 HiThinkQuoteAdapter/HiThinkKLineAdapter | 16 适配器、健康检查全绿 |
| **V2-E** | 全市场因子回填 — **由日常采集自然完成**（V2-B switchToRaw 逐只切换时
  自动生成因子，5000 只 ≈ 2h 后台任务）；hithink dump Parquet 降级为可选
  （官方事件含配股，未来可灌入同一每日因子表替换比值源）| 全市场 NONE+因子 |
