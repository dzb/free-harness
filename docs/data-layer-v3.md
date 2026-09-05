# 数据层 V3：数据结构夯实 — 事实/派生分层 × 覆盖账本 × 事件驱动因子

> 状态: 设计稿（评审中，未动生产代码）| 日期: 2026-09-05 | 关联: data-layer-v2.md, STORAGE.md

## 0. 缘起：V2 落地后暴露的结构性问题（2026-09-04 事故复盘）

V2（raw + 每日因子）的方向正确，但存储结构只表达了"一行行情/一行因子"，
没有表达三样东西：**什么是不可重建的事实、可推导数据怎么廉价重建、我手里到底有什么**。
2026-09-05 前夜把它们一次性引爆：

| # | 现象 | 结构根因 |
|---|---|---|
| 1 | 约 1000+ 只股票被"切换"截断到最近 640 根（2019-2023 行被物理删除） | 口径是不变量却只是普通列；切换顺序（先删后增量写）无事务保护、无覆盖比对 |
| 2 | 缺因子代码触发数千次 qfq 全史比值同步，挤占限流/写锁 → 全市场维护从 ~46min 恶化到小时级、数轮重试 | 因子是全密度物化却被当"事实"逐码修补；无事件层兜底、无并发闸门 |
| 3 | 09-02 被杀的重建留 2500 只半成品，三天无人发现；每次修复都只能"全市场扫一遍再跳过新鲜的" | 无覆盖账本；陈旧判定用墙钟窗口而非交易日缺口 |
| 4 | "补本周数据"退化为数轮全市场重拉 | 无差量入口：增量请求首页不带起点（腾讯返回最近 640 根），"增量"实际全量 MERGE |

V2-E 文档原话"全市场因子回填 — 由日常采集自然完成（switchToRaw 逐只切换时自动
生成因子，5000 只 ≈ 2h 后台任务）"——没有账本与不变量支撑，"自然完成"变成了
链式事故。V3 的目标：**把修复成本从"全量拉取"降到"账本定位 + 定向重建"**。

## 1. 分层原则（先钉死职责，再谈表）

| 层 | 内容 | 原则 |
|---|---|---|
| **事实层**（不可重建） | raw 日线、除权事件、行情快照 | 只写不修；写入前校验；损坏只能从源重拉 → 事实层重点是**防坏**（不变量 + 事务） |
| **派生层**（可推导） | 复权因子、复权价、周/月线、指标、价量资金流 | 一律可由事实层重建；**禁止逐行修补**，差错 = 删除 → 按源重算；物化带版本水印 |
| **账本层**（状态） | 每码覆盖区间、口径、因子/派生版本 | 每次写事实同步更新（增量维护）；丢失 → 一次全表聚合重建（一次性成本） |

推论：
- 修复动作的边界**由账本决定**：账本说该码 NONE 连续覆盖 2019-12-02→09-04，就绝不重拉；
  说因子只到 08-27，就只重算 08-28 之后。
- 任何时候需要"全史拉取"，必须是账本声明该码**没有**这段（建库/首次建因子），而不是
  因为"不知道它有没有"。

## 2. Schema 设计

### 2.1 事实层：kline_daily（结构基本不变，不变量外置）

```sql
kline_daily(market, code, trade_date, open, high, low, close, volume, amount, adjust)
    PK(market, code, trade_date)      -- 现状保留
```

- 事实层只允许 `adjust=NONE` 一种写入（腾讯 day raw / hithink raw / Baidu raw 归一）。
- **口径不变量改为结构级**：由账本 + 写入口共同保证（见 2.3）。存量 QFQ 双轨行视为
  "待迁移"状态，只允许通过 V3-C 的原子切换清理，不允许新产生。
- 切换/整码替换 = **单事务**：`DELETE 旧行 + INSERT 全史新口径 + UPDATE coverage` 同一
  写锁内提交；提交前比对"新旧覆盖区间"，新窗口不得短于账本声明（增量窗口禁止驱动切换）。

### 2.2 事实层：除权事件（升级为因子唯一事实源）

```sql
corporate_events(market, code, ex_date, kind, dividend_per_share,
                 per_share_bonus, allotment_ratio, allotment_price,
                 source, verified, updated_at)
    PK(market, code, ex_date)
```

- 结构已有（V2-F）。V3 把它从"可插拔替补"提升为**因子维护的唯一写入面**：
  写入永远写事件，因子由事件派生（见 2.3）。
- 事件来源可多路（hithink corporateActions / 巨潮分红送转公告 / 手动 POST），
  同一 ex_date 幂等覆盖，`source`/`verified` 可审计。

### 2.3 派生层：因子 = 事件链派生 + 物化缓存（替代"比值法逐码补"）

```sql
-- 派生缓存（= 现有 adjustment_factors，语义重新定位为“缓存”）
factor_daily(market, code, trade_date, factor)
    PK(market, code, trade_date)

-- 可选：变化点视图（每码几十行台阶，供读路径 O(log n)）
-- factor(t) = ∏_{ex_date > t} adj（V2 定义，锚=最新）
```

- **重建**（唯一修复手段）：`DELETE (code)` + `INSERT`，由
  `generateFactorsFromEvents(localRaw, events)` 本地计算 —— **零外部行情请求**。
- 比值法（拉腾讯 qfq/同花顺 forward）降级为两个用途：
  ① 事件库**初始回填/缺失段**（一次性、限量、已带并发闸门）；
  ② 对事件源做**抽查校验**（误差阈值内接受，超标整码改回比值重建并标记事件源问题）。
- 前复权锚"最新"意味着新除权会整体缩放历史因子：在事件层只需**追加一条事件**，
  因子缓存按"事件版本"整码失效重建（1641 行 INSERT，毫秒级本地操作），
  不做逐日 UPDATE 修补。
- 派生层写入口统一打版本水印（factor_version），存入账本。

### 2.4 账本层：data_coverage（新增核心表）

```sql
CREATE TABLE IF NOT EXISTS data_coverage (
    market            CHAR(2)   NOT NULL,
    code              CHAR(6)   NOT NULL,
    period            VARCHAR(8) NOT NULL,     -- DAILY / WEEKLY / MONTHLY
    adjust            VARCHAR(4) NOT NULL,     -- 事实层恒为 NONE
    first_date        DATE,                    -- NONE 覆盖起点（应 ≥ 上市日/2019-12-01）
    last_date         DATE,                    -- NONE 覆盖终点（应 = 最近交易日）
    bars              INT,
    factor_first_date DATE,                    -- 因子缓存覆盖（派生层）
    factor_last_date  DATE,
    factor_version    BIGINT,                  -- 派生水印：事件/raw 变化后 +1
    updated_at        TIMESTAMP,
    PRIMARY KEY (market, code, period, adjust)
)
```

- **写入挂钩**：`KlineStore.upsert/replace/deleteCode` 提交后在同一事务内更新本表
  （写入口唯一，采集/回填/修复自动带出账本）。
- **读取校验**：`queryRaw` 发现同码多 adjust（混口径）或与账本不一致 → 记
  `data_inconsistency` 告警事件并拒绝返回，取代现在的 `LOG.warn + 返回空`。
- 丢失重建：一次性 `GROUP BY market,code` 全表聚合（单次 ~1-2min，可接受），之后全部增量。

## 3. 维护与修复语义（差量账本驱动）

### 3.1 差量维护（调度/force/"补本周"统一路径）

```
1. 读账本 + 交易日历 → 落后名单 = { code | last_date < 最近交易日 }，且区分：
     - 差 1-N 天（增量）：last_date 缺最近交易日
     - 缺段/口径异常（账本 first_date 不符 / factor 缺段）
2. 增量类：对名单内每码发 (last_date − 冗余天数, 最近交易日] 精确窗口请求
   （源请求契约：首页必须带起点，禁止 start=null 的 640 根回退；返回根数 = 缺口天数）
3. 重建类：走定向重建（见 3.2），不混在增量里
```

### 3.2 定向重建（派生层与事实层修复的统一入口）

```
repair(target, what, since):
  target  = 单码 / 名单（默认读账本不一致清单，不再全市场扫）
  what    = raw_segment | factor_rebuild | derive_periods
  raw_segment:   账本说缺 → 全史窗口拉取 → 事务内 replace + 账本更新
  factor_rebuild:事件层本地重算 → factor_daily 整码替换 + 水印 +1
  derive_periods:日线账本变化段 → 周/月线局部重派生
```

- backfill/force 不再以"5533 只全扫"为默认形态；全市场形态只用于建库。
- 09-02 那类"被杀留半成品"：账本 last_date 与真实缺口不一致 → 当日告警，不再静默三天。

### 3.3 陈旧判定

一律 `last_date < TradingCalendar.adjustToLastTradingDay(now)`，废除"now−3 天"墙钟窗口。

## 4. 源请求契约（防止 V2 的接口语义事故重演）

- 腾讯/同花顺分页接口：**增量首请求必须携带 (start, end] 精确窗口**；仅当该码账本为空
  （真建库）才允许"最近 640 根"式请求。
- 每码请求预算与并发闸门（已有因子同步 3 并发）扩展为通用"后台修复闸门"，源风控时
  整体路由到替补源（hithink ↔ 腾讯），不做逐码试错 + 600s 静默长睡。

## 5. 迁移路径（分期落地，逐期可验收、可回滚）

| 阶段 | 内容 | 验收 |
|---|---|---|
| **V3-A（本文档）** | 设计稿评审 | — |
| **V3-B** | `data_coverage` 表 + 写入口挂钩 + 一次性初始化 + `queryRaw` 不变量告警 | 账本与全表聚合一致；混口径/截断当日报警 |
| **V3-C** | collectIncremental / force / backfill 改账本差量 + 源窗口契约（首页带起点） | "补本周"= 落后名单内精确增量，分钟级；存量 QFQ 切换走事务全史 |
| **V3-D** | 因子双层：事件源质量评估（hithink corporateActions + 巨潮）→ 事件写入 + 本地重建上线；比值法转校验 | 缺因子不再触发 qfq 风暴；除权日因子经事件链维护 |
| **V3-E** | 调度/运维命令迁移；repair 入口统一 | 全市场日常维护 ≤ 30min；任何缺口当日可见 |

- V3-B/C 是纯增量改造（加表/改路径），不重建数据，风险低，可先行；
- V3-D 前先完成事件源质量评估（2026-08-22 已实测 corporateActions 不完整：600183
  0.4 vs 真实 1.01），评估不达标则事件层暂以"观测/手动"形态上线，比值法保留但不再全市场。

## 6. 验收标准（以后不应再出现的症状）

- "补本周数据" = 账本定位落后名单 → 精确增量 → **≤ 30 分钟完成**，无需全市场轮扫；
- 截断/口径错乱/重建中断 → 账本不一致当日告警，修复走定向重建（触及 N 只而非全市场）；
- 因子缺口 → 事件法按除权日补齐（单日数十次事件请求），比值法仅抽查校验；
- 重建进程被杀 → 进度在账本/进度文件中，续跑从断点差量继续（不再"再扫一遍全市场"）。


## 8. 落地状态（2026-09-05）

- **V3-B（覆盖账本挂钩）已实现并上线**：KlineStore 写入口（upsert/replace/deleteCode）
  与 AdjustmentFactorStore（因子派生缓存 + factor_version 水印）提交后维护 `data_coverage`；
  DataCollector 的 stale/force 名单改读账本（未初始化回退全表 GROUP BY）；
  落后清单查询 `GET /api/data/coverage[?asOf=]`。
- **存储引擎已切换 SQLite**（见 commit 23fce207/67fe1ff5）：V3 表结构建表 + H2 数据迁移
  + ISO 日期统一；H2 旧库保留作只读备份。
- **V3-D（事件驱动因子）落地 + 事件源质量评估结论**：
  - 新增 `CorporateEventSyncService`：hithink corporate-actions → 事件表 → 事件法本地重建；
    **一致性门控**：事件法因子与当前比值因子对照 maxDiff≤0.0005 才允许重建覆盖；
  - **实测 corporate-actions 系统性失真**：600519 源返回 30 事件，事件法因子与官方
    比值口径 1641 日中 1590 日分歧、最大差 0.166 → 门控拒绝覆盖（只记录事件观测）。
    与 2026-08-22 600183 事故一致 → **在事件源达标前，事件层仅作观测/手动复权
    （POST /api/data/factors/{code} body=事件 / mode=ratio），比值法（腾讯 qfq 优先、
    冷却回退同花顺官方 forward）仍是因子主维护路径**；
  - 端点：`POST /api/data/events/sync?code=`（门控重建）、`GET /api/data/events/audit?code=`
    （事件源质量评估）；收盘调度对自选股做事件同步（发散只写事件不覆盖）。


### 稀疏台阶化可行性评估（2026-09-05 实测）

用户提出"设计上有事件就不需要全密度每日因子"。落地尝试（factor_daily → factor_steps 变化点，
压缩+无损校验）**实证不成立于当前比值数据**：

- 腾讯 qfq/raw 比值在**最新无除权段恒定**（2026-07 实测 qfq==raw，ratio≡1）；
- 但**远史段存在 round 漂移**：600519 2019-12 相邻日 factor 0.768→0.778 等 ±1% 级抖动
  （全史 620 个 1e-2~1e-1 跳变）→ 比值因子并非理想除权台阶，1e-7/1e-4 阈值压缩率仅
  25~45%（每码仍 1000+ 台阶）。

结论：**变化点稀疏表示只在"事件法（除权参考价公式）生成的因子"上成立**（其数学本质
才是真台阶）；比值法（腾讯官方口径，含其 round 行为）必须保持逐日全密度以忠实复现。
而事件源（hithink corporate-actions）实测系统性失真（600519 事件法 1590/1641 日发散），
故在**可靠事件源（巨潮分红送转公告解析/官方确认）达标前**：主因子 = 腾讯 qfq/raw 比值
逐日全密度（权威口径），corporate_events 仅作门控观测；事件源达标后再启用"事件 → 稀疏台阶
存储"，届时全密度物化可退役。


### 可靠事件源尝试（2026-09-05 补充实测）

为启用"事件法 → 真台阶 → 稀疏因子存储"，评估了东财数据中心「分红送配」
（RPT_SHAREBONUS_DET：EX_DIVIDEND_DATE / PRETAX_BONUS_RMB=10股现金 / BONUS_IT_RATIO=10股送转合计，
600519 返回含 2026-06-26 除息等条目，字段质量良好）：

- 事件法（除权参考价公式，逐字复现 generateFactorsFromEvents）重放因子对照比值口径：
  600519 maxDiff 0.127 / 1532 日发散，002594/000858/601318/601899/600036 同 FAIL；
- 三层根因：① 事件列表不全（600519 东财仅 27 条、2019-12 后仅 9 次可用，实际 ~13 次）
  → factor 累积偏低；② 窗口锚：库内 raw 自 2019-12 起，重建"绝对因子"需上市以来全史
  raw + 全史事件（早于窗口的事件决定首日基准 0.77 量级）；③ 送转/含税与腾讯 qfq
  内部折算口径的细节差异不可控。

结论更新：**任一二手事件源（hithink corporate-actions / 东财分红送配）均无法高保真重放
腾讯 qfq 口径**（分别 16% / 6~55% 发散）。"事件驱动取代逐日比值"路径关闭；
维持 ①主因子=腾讯 qfq/raw 比值逐日全密度（与官方 100% 一致，权威口径）；
②corporate_events/事件层降级为除权日"变化检测与观测"（不再自动覆盖因子）；
③若未来要换独立权威源：直接用**同花顺官方复权因子 Parquet dump（V2-E）**整包
灌入（同为官方口径，非二手重建），或把 raw 全史前移至上市日 + 官方公告级事件库。


### 官方 adjustment-factors Parquet dump 实证（2026-09-05）

同花顺官方整包 dump **可获取**（GET /api/dump/market-dumps/adjustment-factors/download-url →
`a_share_adjustment_factors_event_none_all_<date>.parquet`，295KB/全市场，字段
thscode/ex_date_ms/dividend_per_share(每股)/per_share_bonus(每股送转)/allotment_ratio/price，
600519 30 条精确、与公告一致，含配股 000001 案例）：

- 事件重放（除权参考价公式逐字复现）对照腾讯 qfq/raw 比值：600519 maxDiff 0.107、
  bigDiff 1561/1641；7 样本全部 FAIL；
- 差异结构：factor_ratio/factor_event 随年份单调收敛（2019≈0.91 → 最新 1.0），
  非恒定基准偏移 → 腾讯 qfq 存在**窗口外基准/再投资维度口径**，纯除权事件表
  重放无法复现（与 corporate-actions/东财结论一致：三层口径障碍）。

结论：官方 dump = **可靠权威事件数据**（可作 corporate_events 的权威来源：
除权检测/审计/比值因子的除权日校准），但**不能作为逐日因子重建源**。维持：
主因子=腾讯 qfq/raw 比值逐日全密度（与官方 forward/腾讯双 100% 一致，唯一已验口）；事件层
（官方 dump 优先）用于除权观测与审计。稀疏台阶仍不可行（比值含 round 漂移；事件法
口径无法等价）。

### 官方 dump 事件层落地（2026-09-05 实施，commit 496c8ed9）

- **导入端点**：`POST /api/data/events/import`（body: source + events[]，幂等覆盖同
  code+exDate，仅写 corporate_events、不触发因子重建）；
- **同步脚本**：`scripts/sync-adjustment-factors.sh` — 拿预签名 URL → 下载官方
  adjustment-factors parquet（295KB 全市场）→ duckdb 转 CSV（ex_date_ms→北京时间
  ISO 日期）→ python 组 JSON → POST 导入；
- **实测导入**：57,110 事件 / 5,420 代码（source=hithink-dump），600519=30 条精确
  （最新 2026-06-26 每股派 28.02423），区间 1991-02-26 ~ 2026-09-14（含已公告未来
  除权日，利于前瞻除权检测）；audit 对照仍为预期发散（maxDiff 0.166 / 1590 日），
  事件层只作观测/校准，因子维持比值逐日 —— 与上节结论一致。
- 下一步（见 §7 开放问题 5）：比值因子在官方 dump 除权日上的一致性校准（事件日前 ±1 日
  factor 台阶应为 1/复权系数，可机器核验腾讯比值口径的除权日正确性）。

## 7. 开放问题

1. 事件源（hithink corporateActions / 巨潮分红送转）的历史完整度与字段质量 — V3-D 前置评估；
2. 因子读路径：物化 `factor_daily` 缓存 vs 事件链读时计算（事件少时更快），是否双轨；
3. `data_coverage` 与现有 backfill progress.json / scheduler.json 的关系（后者保留为任务状态，
   前者是数据状态，二者职责分离）；
4. H2 单库容量：900 万行明细 + 900 万行因子 + 账本后的维护窗口是否仍需分库/归档，
   由 V3-B 初始化耗时实测决定。
5. **比值因子除权日一致性校准**：corporate_events 现为官方权威事件层（57,110 条/5,420 码，
   hithink-dump），可机器核验腾讯比值口径在每个除权日前后的台阶（factor 应跳变到
   1/(1+bonus+allo×ap/(P_prev−div+allo×ap)) 附近）——把"事件层"从审计观测升级为对主因子的
   自动化除权日正确性巡检，属既有比值口径的防御，不改变存储方案。
