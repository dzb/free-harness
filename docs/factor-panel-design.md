# 因子面板设计（Factor Panel）

> 状态：**Phase 3 已实现（默认开启）**（2026-11-25）· 目标：让多策略回测/参数扫描共享一份历史因子面板，
> 把"每个策略、每次调权都重新算全市场因子"的成本降下来。
>
> 现状与瓶颈见 [factor-panel-design.md#一现状](#一现状与瓶颈)；
> 实现入口规划为 `FactorPanelStore` + `BatchFactorPipeline` 的 panel 分支。

---

## Phase 1 实施记录（2026-11-25）

- 开关：Phase 1 默认 `factor.panel.enabled=false`（Phase 3 起改为默认 `true`），关闭时行为与性能不变；打开后按日惰性填充。
- 等价性（2025 Q1，57 个交易日）：`off` 314.5s / `on` 冷启动 316.1s / `on` 面板热命中 **17.5s**；
  三者 metrics 与逐日 records（NAV/持仓/委托）**完全一致**。
- 面板体积：约 1.1 MB/日（gzip，5000+ 行稳定因子+门禁快照）。
- 代价：冷启动多算全市场稳定因子（Q1 仅 +1.6s），换来后续策略/调权接近免算。

## Phase 2 实施记录（2026-11-25）

- 预构建 API：`POST /api/admin/factor-panel/build`、`.../build/progress`、`.../status`；
  实测 2025-01-02→01-03 两日 **39.6s**（约 19.8s/日）。
- 多策略编排：先按各策略 `scoreRefreshInterval` 求评分日期并集（首日 + 每 interval-1 个交易日），
  再逐策略 `BacktestRunService.execute`；面板关闭时明确退化为顺序运行。
- **2025 H1 四策略验收**（117 个交易日，union 35 个评分日）：
  - 冷启动：面板 35/35，`panelMs=664,956`（11.08min），总 `763,559`（12.73min）；
    逐策略 value 12.5s / momentum 31.1s / garp 18.5s / aigu 36.6s。
  - 逐笔一致性：四策略各跑单策略（清分数缓存、面板热）对比冷启动多策略结果，
    **metrics 与全部 records 完全一致**。
  - 调权重（`-Daigu.weight.chipProfit=0.04→0.05`，分数缓存清空）：面板热命中
    `panelMs=2,354`（2.35s），总 **113,523ms（1.89min）**；value/momentum/garp
    结果与冷启动**完全一致**（权重不影响它们），AIGU 由 +7.91% 变为 +8.53%、
    91→89 笔；AIGU 单策略同权重复跑与多策略结果**完全一致**。
- **完整窗口实测（2025-01-01 → 2026-10-31，129 个评分日）**：
  - 冷启动：面板 129/129，`panelMs=2,410,297`（40.17min），总 `2,795,851`（46.60min）；
    逐策略 value 72.8s / momentum 100.0s / garp 90.7s / aigu 122.1s。
    结果：value +29.85% / momentum -23.25% / garp -0.87% / aigu +52.67%。
  - 四策略单跑 vs 多策略：metrics 与全部 records **完全一致**（value/momentum/garp/aigu）。
  - 调权重（AIGU 0.04→0.05，分数缓存清空）：面板热命中 `panelMs=8,402`（8.4s），
    总 **393,280ms（6.55min）**；value/momentum/garp 与冷启动**完全一致**，
    AIGU +52.67%→+48.85%、Sharpe 1.65→1.58、回撤 9.04%→10.68%、254→240 笔；
    AIGU 单跑同权重与多策略**完全一致**。
  - 面板体积：129 个日文件，135MB（约 1.05MB/日）。
- 21 个月四策略冷启动 46.6min、面板热后 6.55min；当时面板构建是瓶颈（~20s/日批量 K 线）。
  **跨日期批量复用已由下方 Phase 3 的滚动 `KLineWindow` 落地（17.2×）；本条不再作为待办。**

## Phase 3 实施记录（2026-11-25）

- **滚动 K 线窗口**（`BatchFactorPipeline.ensurePanels`）：不再逐日重载 400 日全市场，
  首日一次装载 400 日，之后只查 `(loadedThrough, date]` 的增量（通常 5–20 个交易日），
  裁掉 400 日以前的数据再构建面板；`ensurePanel`（单日惰性路径）保持不变。
- **数据修订号**：`FactorPanelRevision`（`runtime/factor-panel.revision`，原子写），
  深补 K 线/财报、数据包导入、复权因子重写（手工事件接口与每日事件同步）后自动递增，
  旧面板目录整体失效；读取侧只认当前修订号。
- **观测**：`FactorPanelMetrics`（命/未命中、构建次数/耗时/行数、错误）接入
  `/api/metrics.factorPanel` 与 `/api/admin/factor-panel/status.stats`，进程内累计、重启清零。
- **默认开启**（2026-11-25）：`factor.panel.enabled` 缺省 `true`，要回旧路径显式设 `false`。
  同时加**面板资格**：只服务已收盘的历史交易日（`asOf < 今天(CN)`）——当日 K 线未定稿，
  若固化成面板，盘后修正/收盘价落地后旧面板会与实时重算分叉，而修订号只覆盖深补/导入/复权重写。
- **完整窗口实测（2025-01-01 → 2026-10-31，129 个评分日，r1）**：
  - 面板：129/129，**140,003ms（2.33min）**，668,860 行，0 错误，136MB；
    对比 Phase 2 逐日重载 **2,410,297ms（40.17min）→ 17.2×**（18.7s/日 → 1.08s/日）。
  - 四策略：value 80.5s / momentum 119.0s / garp 102.7s / aigu 144.5s，
    总 **586,697ms（9.78min）**，对比冷启动 46.60min **4.8×**。
    （本轮策略段与编译/测试并发，逐策略耗时略高于 Phase 2 的干净基线。）
  - 等价性：四策略 metrics 与**全部 records 逐笔一致**；
    r0 逐日面板与 r1 滚动面板 **129/129 语义一致**（规范化 JSON 逐行比对，仅行序/键序不同）。
  - 面板统计：hits 357 / misses 129 / hitRate 73.5% / errors 0。
- 内存：滚动窗口常驻全市场 400 日 K 线（约 220 万根），6g 堆实测稳定。
- 不做：逐日 stamp（修订号已覆盖失效语义）、定长二进制格式（gzip 1.09MB/日、读取 <1s，收益不足）。
- B6（2026-12-18）：面板版本 v9；`FactorPanel` 增加 universe 指纹（成员+名称+ST+来源），marker 记录并校验 calibration/universe/size/sha；`save` 只捕获一次 revision 并拒绝跨修订写入；滚动窗口按 `anchor(old)/anchor(new)` 因子比值重锚全部旧 code（停牌/无重叠不混锚）；增量 gap 只追加 loadedThrough 之后的新 bar。
- **运维清理（2026-11-26）**：启动 + 每日 `cleanup` 自动删除旧公式版本/旧修订目录，
  并按 `factor.panel.maxBytes`（默认 5GB）最旧优先裁剪；回测/采集运行中跳过。详见 §8.3。

## 一、现状与瓶颈

### 1.1 现在的回测评分链路

```
BacktestPipeline.runDay(date)
  → ScoringSignalProvider.computeScoresAsOf(date)
      ① 磁盘分数缓存 outputs/score-cache/<strategy>_v<ver>_<date>.jsonl
         命中 → 直接返回，完全不碰因子
      ② 未命中 → BatchFactorPipeline.computeAsOf(date, strategy, lag)
           a. 一次批量查 400 自然日 QFQ K 线
              （约 5000 只 × 260 根 ≈ 130 万行，~20s，峰值内存数 GB）
           b. FactorCache（进程内 LRU，键 code+date+lag，约 3 个日期）
           c. FactorEngine.compute 逐股算 30+ 因子（虚拟线程并行）
           d. 最终 StockScore 排名写回磁盘分数缓存
```

实测（2026-11-25，v12）：21 个月单策略冷启动 **~30 分钟**；分数缓存热后 **~100 秒**。
四个内置策略各跑一次冷回测 ≈ 2 小时，其中绝大部分是重复的因子计算。

### 1.2 为什么分数缓存解决不了多策略/调权

分数缓存键是 `策略 + 日期 + SCORE_CACHE_VERSION + profileFp + calibration + dataRevision + universe(含名称/ST) + taxonomy(sectors/news/fundflow/industry) + publishLag`，存的是**最终排名**：

- 换策略 → 缓存不可用（门禁、权重、行业标准化都不同）
- 只改权重/因子方向 → 缓存必须作废（本次 v11→v12 就是一次全量冷启动）
- 多策略 → 同一日期的 K 线被重复批量加载 N 次

真正可共享的是**中间层**：同一 `(date, code, lag)` 的原始因子强度。
这就是因子面板。

---

## 二、目标与非目标

### 目标

1. **多策略共享**：同一日期、同一基本面滞后下，因子只算一次，四个策略复用。
2. **调权不重算**：只改 `ScoringProfile` 权重/因子方向时，面板仍有效，只重算分数。
3. **冷启动可控**：单策略首次回测仍按需填充；面板热后，第二至第 N 个策略接近秒级。
4. **正确性优先**：严格 as-of，不引入前视；数据回填/财报修订能让面板失效。
5. **可运维**：版本、修订号、状态、清理、重建都是一等能力。

### 非目标

- 不替代分数缓存（分数缓存仍是"同策略重复回测"的最快路径）。
- 不把面板做成实时行情快照；它只服务回测/历史评分。
- 不在第一阶段做列式存储/分布式；单机文件即可。

---

## 三、总体架构

```
                    ┌─────────────────────────────────────────┐
Backtest (策略A) ──▶│ ScoringSignalProvider                    │
Backtest (策略B) ──▶│   ① 分数缓存命中？→ 返回                 │
Backtest (策略C) ──▶│   ② 否 → BatchFactorPipeline              │
                    │        ③ 面板命中？→ 读因子 + 补瞬时因子   │
                    │        ④ 否 → 批量K线 → 算稳定因子 → 写面板│
                    │        ⑤ 门禁/排序/分数缓存               │
                    └─────────────────────────────────────────┘
                                      │
                                      ▼
                    ~/.free-harness/outputs/factor-panel/
                      v1/lag90/rev<hash>/2025-01-02.jsonl.gz
```

关键点：**面板在分数之前、门禁之后的位置不参与策略逻辑**。它只保存"客观因子强度"，
不保存任何策略权重、排名或买卖判断。

---

## 四、数据模型

### 4.1 面板行

```java
/** 一只股票在一个交易日的稳定因子与门禁快照。 */
public record PanelRow(
    String code,
    Map<Factor, Float> stableFactors,  // 0-100，只存实际算出的因子
    boolean liquid,                    // UniverseFilter.isLiquid
    boolean st,                        // 名称 ST
    boolean bse,                       // 北交所
    boolean valueGatePass,             // GateRules.valueQualityPass
    boolean momentumGatePass,          // GateRules.momentumQualityPass
    int stableAvailable                // stableFactors.size()
) {}
```

门禁布尔值必须进面板：否则为了判断 `liquid`/`qualityGate` 仍要回查 K 线和财报，
面板就失去"不再批量装载 130 万行"的意义。

### 4.2 稳定因子 vs 瞬时因子

`FactorEngine.compute` 目前把两类因子混在一起算。面板只存**只依赖
`(asOf, bars, fundLines)` 的稳定因子**，瞬时因子在评分时现算并合并：

| 类别 | 因子 | 来源 | 面板 |
|---|---|---|---|
| 稳定 | MOMENTUM / PRICE52W / VOLUME / VOL_PRICE_DIV / REVERSAL / ACCUMULATION / COUNTER_STRIKE / SUPPLY_EXHAUST / ROADMAP / CHIP_PROFIT / OVERHEAD_PRESSURE | K 线 | ✅ |
| 稳定 | PE / PB / PS / ROE / GROSS_MARGIN / NET_MARGIN / STABILITY / DEBT / CURRENT_RATIO / EPS_GROWTH / REV_GROWTH / REVENUE_SCALE / ASSET_SCALE（估算市值，前复权价）/ CASH_QUALITY / EQUITY_MULTIPLIER / TRUE_PROFIT / SECTOR_EARNINGS | 财报 + 当日可用的前复权收盘价 | ✅ |
| 瞬时 | SENTIMENT | `NewsCache.query(code, asOf)` | ❌ 现算 |
| 瞬时 | FLOW | `FundFlowCache.query(code, asOf)` | ❌ 现算 |
| 瞬时 | SECTOR_HEAT / MOMENTUM_LEADERSHIP | `SectorHeatService.getStockSectorHeatValue(code, asOf)` | ❌ 现算 |

为什么分开：

- 新闻/资金流/板块缓存是**可重建的派生数据**，可能在回填或重抓后变化；把它们冻进面板
  会让"面板正确"依赖"缓存永不更新"，很难解释。
- 这三类都是按 `(code, date)` 的缓存查询，成本远低于重算 30 个因子；现算不心疼。
- 面板命中时仍需要一次 `StockIdentity` 查询（名称/行业），但这是内存索引，不是 DB 批量。

### 4.3 面板键与版本

```
PanelKey = (FACTOR_PANEL_VERSION, publishLagDays, asOf, dataRevision)
```

- `FACTOR_PANEL_VERSION`：因子公式/门禁口径的代码版本，手工递增（类似
  `SCORE_CACHE_VERSION`，但**不含策略权重**）。
- `publishLagDays`：当前四个策略都是 90；未来不同策略可各自成目录，互不污染。
- `asOf`：交易日。
- `dataRevision`：历史数据修订号，见第七节。

**权重不属于面板键**——这是本设计最重要的收益：`ScoringProfile` 调权不再触发面板重建。

---

## 五、存储格式

### 5.1 目录

```
$DATA/outputs/factor-panel/
  v1/                          # FACTOR_PANEL_VERSION
    lag90/                     # publishLagDays
      r20261125-3/             # dataRevision
        2025-01-02.jsonl.gz
        2025-01-03.jsonl.gz
        ...
```

- 按日一文件，便于惰性填充、原子写入、按日期删除。
- 文件名只含日期，修订号在父目录；换修订号即整目录失效，旧目录由清理任务删除。
- 放在 `outputs/`（用户级、可再生）而不是 app 级 market.db，避免污染主库、便于单独清理。

### 5.2 行格式（第一阶段 JSONL.gz）

每行一只股票：

```json
{"c":"600519","f":{"MOMENTUM":62.1,"ROE":88.4,"CHIP_PROFIT":97.2},"lq":1,"st":0,"bse":0,"vg":1,"mg":1}
```

- 短键降低体积；读取端按 `FACTOR_PANEL_VERSION` 解析，未知键忽略。
- 缺失因子不写（对应 `StockFactors.has` 语义）。
- 文件头不写 schema；版本由目录承担。

体积估算：5000 只 × 约 20 个稳定因子 × 短键 JSON ≈ 1.5–2.5 MB/日，
gzip 后约 0.3–0.6 MB/日；4 年约 500–900 MB。单机可接受。
若后续需要更快，可升级为定长二进制（code + bitmask + float[]，约 0.6 MB/日未压缩）；
第一阶段先用 JSONL，正确性和可调试性优先。

### 5.3 原子写

1. 写 `2025-01-02.jsonl.gz.tmp`
2. `fsync` 后 `ATOMIC_MOVE` 到正式名
3. 读取端只认正式名；半成品永不冒充完整面板。

---

## 六、读写路径

### 6.1 读

```java
Optional<FactorPanel> panel = factorPanelStore.load(asOf, lag);
if (panel.isPresent()) {
    // 1) 用 panel 行做门禁过滤（liquid/st/bse/valueGate/momentumGate）
    // 2) 对每只股票合并瞬时因子（news/flow/sector）
    // 3) def.score(factors) → StockScore → 现有分数缓存
} else {
    // 走现有 BatchFactorPipeline 冷路径，算完写面板
}
```

面板命中时**不再调用 `KLineStore.batchQuery`**；这是省内存/省时间的关键。

### 6.2 写（惰性填充）

冷路径在 `BatchFactorPipeline.computeAsOf` 内完成：

1. 批量 K 线 + 财报 → 计算稳定因子 + 门禁布尔值
2. 组装 `FactorPanel`（全部行）
3. 原子写面板
4. 继续算分数

这样不需要单独的"预计算任务"才能用面板；第一次回测自然把面板填出来。

### 6.3 多策略

- 顺序跑四个策略：第一个策略填充面板，后三个直接命中（同一日期/ lag）。
- 不同策略的重仓日（调仓日）可能不同：按**并集日期**惰性填充，未命中的日期各自冷一次。
- 第二阶段可加 `POST /api/admin/factor-panel/build` 预构建指定日期区间；
  多策略 job 先构建并集，再并行/串行跑策略。

---

## 七、失效与数据修订

面板最大的正确性风险是"数据变了，面板还是旧的"。设计三层失效：

### 7.1 因子版本

任何 `FactorEngine` 公式、因子枚举、门禁规则变更 → 递增 `FACTOR_PANEL_VERSION`。
旧目录不再读取，由清理任务删除。

### 7.2 数据修订号 `dataRevision`

一个单调递增的字符串（如 `r20261125-3`），存放在
`$DATA/runtime/factor-panel.revision`，由以下事件递增：

- 深补/回补（`/api/data/backfill` 完成，或 `collect?force=1` 覆盖历史区间）
- 数据包导入（`/api/admin/import-datapack`）
- 财报历史修订（`fin_data` 中 `publish_date <= asOf-lag` 的行被更新）
- 手工执行 `POST /api/admin/factor-panel/invalidate`

**日常 15:30 追加当日 K 线不递增**：它只新增 `date > 旧面板 asOf` 的数据，
不影响已生成的历史面板。

### 7.3 逐日数据指纹（可选第二阶段）

如果担心漏 bump，可为每个日期存一个轻量指纹：

```
stamp(asOf) = hash(
    max(trade_date <= asOf),
    count(kline rows in [asOf-400, asOf]),
    max(publish_date <= asOf-lag),
    count(fin rows with publish_date <= asOf-lag)
)
```

读取时对命中日期重算 stamp；不一致则重建该日。
代价是每天两次 count（可缓存/由覆盖账本提供），换来"漏 bump 也能自愈"。
第一阶段先用 revision 号，stamp 作为后续加固。

### 7.4 手工兜底

- `POST /api/admin/factor-panel/invalidate?from=&to=`：删除区间文件并 bump revision。
- 文档明确：绕过应用直接改 `market.db`/`fin_data` 时，必须手工失效。
- 面板损坏（gzip/JSON 解析失败）：记 warn、删除该文件、按冷路径重算；**绝不因面板失败而失败回测**。

---

## 八、接口与运维

### 8.1 配置

| 键 | 默认 | 说明 |
|---|---|---|
| `factor.panel.enabled` | `true`（Phase 3 起默认开启；`=false` 回旧路径） | 仅历史交易日用面板，当日实时计算 |
| `factor.panel.dir` | `DataLayout.outputsDir()/factor-panel` | 存储根 |
| `factor.panel.version` | 代码常量 | 公式版本 |
| `factor.panel.maxBytes` | `5 GB`（`0` = 不按大小裁剪） | 当前修订总占用上限；超出按日期**最旧优先**裁剪（同一日期跨 lag 一起删） |

### 8.2 API

| 接口 | 用途 |
|---|---|
| `GET /api/admin/factor-panel/status` | 版本/修订号/日期范围/文件数/占用/命中率 |
| `POST /api/admin/factor-panel/build?from=&to=&lag=90` | 异步预构建；单飞；进度可查；当日不建 |
| `GET /api/admin/factor-panel/build/progress` | 构建进度 |
| `POST /api/admin/factor-panel/invalidate` | 递增数据修订号（整体失效，不是区间） |

### 8.3 清理（2026-11-26 落地）

启动时（`backtest.factor-panel.cleanup` 异步钩子）与每日 `cleanup` 任务各跑一次
`FactorPanelStore.cleanup(maxBytes)`：

1. 删除非当前公式版本（`v1` 之外）的目录；
2. 删除当前版本下**非当前修订号**的全部 lag 目录（回填/导入/手工失效后的旧修订）；
3. `maxBytes > 0` 时按日期从旧到新删除当前修订的日文件，直到占用 ≤ 上限
   （同一日期跨 lag 一起删；约 1.1MB/日，5GB 约够 12 年交易日）；
4. 清理超过 1 天的 `.tmp-*` 半成品。

边界：
- **回测/面板构建/采集运行中直接跳过**（`skipped=回测/采集运行中`），不删正在读的文件；
- 只删文件，不改修订号；被裁掉的日期下次回测按需重建，只影响当次构建耗时；
- `cleanup` 的结果（freedBytes/removedFiles/removedDirs/prunedDates/keptBytes）写入日志；
  `status` 增加 `maxBytes` 便于对照。

---

## 九、性能预期

以 2025-01→2026-10（约 440 个交易日，约 60 个调仓评分日）估算：

| 场景 | 现状 | 面板后 |
|---|---|---|
| 单策略首次冷回测 | ~30 min | ~30 min（首次填充面板，不变） |
| 同策略重复回测（分数缓存热） | ~100 s | ~100 s（不变） |
| **改权重后重跑** | ~30 min（分数缓存作废） | **~1–3 min（面板命中，只重算分数）** |
| **四策略冷跑** | ~2 h（4×30 min） | **~30–40 min**（面板只填一次） |
| 四策略热跑 | ~7 min | ~2–3 min |
| 单日面板读取 | — | 约 50–150 ms/日（JSONL.gz，5000 行） |
| 磁盘 | 0 | 约 0.3–0.6 MB/日，4 年 0.5–1 GB |

最大的收益不是"首次"，而是**调参/调权/多策略**——这正是把回测做成卖点的场景。

---

## 十、实现拆分（建议按 PR 推进）

### Phase 1：面板存储 + 惰性填充（1 个 PR）

- `FactorPanel` / `PanelRow` / `FactorPanelStore`（读、写、key、revision）
- `FactorEngine` 拆分 `computeStable` / `applyTransient`
- `BatchFactorPipeline` 增加 panel 分支：命中跳过 `batchQuery`，未命中算完写面板
- 开关 `factor.panel.enabled`，默认 false 灰度
- 单测：
  - 面板 round-trip（因子/gates 完全一致）
  - 面板命中 vs 冷算的 `StockFactors` 逐字段一致
  - 无前视：面板构建后，asOf 之后的数据不进入
  - 版本/修订不匹配 → 重建
  - 损坏文件 → 回退冷算
- 等价性：同一回测开关前后交易/收益完全一致

### Phase 2：预构建 + 多策略编排

- `FactorPanelBuildService`（日期区间、单飞、进度）
- API / 运维文档
- 多策略 job（或脚本）先构建并集日期，再跑策略
- 性能基准脚本/测试

### Phase 3：加固与优化（已完成，见 §Phase 3 实施记录）

- ✅ 数据修订号自动递增（回填 / 数据包导入 / 复权因子重写），替代逐日 stamp
- ✅ 滚动 K 线窗口：129 个评分日的面板构建 2.33min（原 40.17min）
- ✅ 命中率/构建耗时指标接入 `/api/metrics` 与面板 status
- — 定长二进制格式：暂不做（gzip 1.09MB/日、读取 <1s）
- — 日更批量评分接面板：保持按需惰性路径，无额外收益

---

## 十一、风险与对策

| 风险 | 对策 |
|---|---|
| 前视/错口径 | 面板只从 `(asOf, lag)` 构建；单测断言"asOf 后数据不进入"；与冷算逐字段对比 |
| 数据回填后面板过期 | `dataRevision` 自动 bump + 手工 invalidate + 可选逐日 stamp |
| 新闻/资金流/板块缓存变化 | 瞬时因子不进面板，评分时现算 |
| 磁盘膨胀 | 日文件 + 修订目录；`maxBytes` 清理；gzip |
| 面板构建仍要批量 K 线 | 第一阶段接受（首次成本不变）；第二阶段可做按日期区间的滚动批量 |
| 版本碎片 | 只保留当前 `FACTOR_PANEL_VERSION` + 当前 revision；CI/启动日志打印版本 |
| 并发构建/读取 | 原子写；同 key 单飞锁；回测本身已由 `BacktestGuard` 串行 |

---

## 十二、验收标准

1. **正确性**：同一配置、同一数据修订下，`factor.panel.enabled=true/false` 的回测
   交易明细与最终收益**逐笔一致**。
2. **性能**：
   - 权重变更后的 21 个月回测从 ~30 min 降到 **≤3 min**；
   - 四策略冷跑从 ~2 h 降到 **≤40 min**；
   - 单日面板读取 ≤200 ms。
3. **可运维**：status 接口能回答"面板覆盖哪些日期、版本/修订号、命中率、占用"；
   invalidate 后下一次回测自动重建。
4. **可回退**：关闭开关即回到旧路径，无数据迁移。

---

## 十三、与现有缓存的关系

| 缓存 | 键 | 存什么 | 何时失效 |
|---|---|---|---|
| FactorCache（内存） | code+date+lag+dataRevision+calibration | StockFactors | 每轮回测 resetRunCaches；LRU 3 个日期 |
| **FactorPanel（新）** | version(v9)+lag+date+revision + marker calibration/universe | 稳定因子+gates | 公式版本/数据修订/标定旋钮/宇宙(成员+名称+ST)变化 |
| ScoreCache（磁盘） | strategy+date+scoreVersion(v19)+profileFp+calibration+dataRevision+universe+taxonomy+sectors/news/fundflow 指纹+lag | 最终 StockScore 排名 | 策略权重/排序逻辑/标定/宇宙/分类或瞬时输入变化 |

三层各司其职：面板解决"多策略/调权"，分数缓存解决"同策略重跑"，内存缓存解决"同日多策略"。
`SCORE_CACHE_VERSION` 与 `FACTOR_PANEL_VERSION` **独立递增**：调权只 bump 前者，改公式两者都 bump。

---

*设计稿版本：2026-11-25 · 对应代码基线 `AiguFramework` + v12 评分因子*
