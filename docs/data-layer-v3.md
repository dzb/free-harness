# 数据层 V3：事实/派生分层 × 覆盖账本 × 事件驱动因子

> 状态：覆盖账本（V3-B）与事件层（V3-D）已落地；因子主维护路径仍是比值法。
> 本文只写**现行契约**。

## 0. 要解决的结构性问题

只存"一行行情 / 一行因子"的模型无法表达三件事，任何修复都退化为全量重拉：

| 问题 | 后果 |
|---|---|
| 不可重建的事实与可推导数据混在一起 | 派生数据被逐行修补，口径被当普通列 |
| 没有覆盖账本 | 不知道"手里有什么"，陈旧判定只能靠墙钟窗口 |
| 没有差量入口 | "补本周"实际是全市场 MERGE |

V3 的目标：**把修复成本从"全量拉取"降到"账本定位 + 定向重建"**。

## 1. 分层原则（先钉死职责，再谈表）

| 层 | 内容 | 原则 |
|---|---|---|
| **事实层**（不可重建） | raw 日线、除权事件、行情快照 | 只写不修；写入前校验；损坏只能从源重拉 → 事实层重点是**防坏**（不变量 + 事务） |
| **派生层**（可推导） | 复权因子、复权价、周/月线、指标、价量资金流 | 一律可由事实层重建；**禁止逐行修补**，差错 = 删除 → 按源重算；物化带版本水印 |
| **账本层**（状态） | 每码覆盖区间、口径、因子/派生版本 | 每次写事实同步更新（增量维护）；丢失 → 一次全表聚合重建（一次性成本） |

推论：
- 修复动作的边界**由账本决定**：账本说该码 NONE 连续覆盖某区间，就绝不重拉；
  说因子只到某日，就只重算该日之后。
- 任何时候需要"全史拉取"，必须是账本声明该码**没有**这段（建库/首次建因子），而不是
  因为"不知道它有没有"。

## 2. Schema 设计

### 2.1 事实层：kline_daily（结构基本不变，不变量外置）

```sql
kline_daily(market, code, trade_date, open, high, low, close, volume, amount, adjust)
    PK(market, code, trade_date)
```

- 事实层只允许 `adjust=NONE` 一种写入（腾讯 day raw / hithink raw / Baidu raw 归一）。
- **口径不变量是结构级**：由账本 + 写入口共同保证（见 2.3）。存量 QFQ 双轨行视为
  "待迁移"状态，只允许通过原子切换清理，不允许新产生。
- 切换/整码替换 = **单事务**：`DELETE 旧行 + INSERT 全史新口径 + UPDATE coverage` 同一
  写锁内提交；提交前比对"新旧覆盖区间"，新窗口不得短于账本声明（增量窗口禁止驱动切换）。

### 2.2 事实层：除权事件（因子的事实源）

```sql
corporate_events(market, code, ex_date, dividend_per_share,
                 per_share_bonus, allotment_ratio, allotment_price,
                 source, created_at)
    PK(market, code, ex_date)

corporate_event_coverage(market, code, status, events, source, checked_at, note)
    PK(market, code)
```

- 事件是因子维护的**唯一写入面**：写入永远写事件；因子可由事件派生，也可由比值法定稿
  （见 2.3 的现状约束）。
- 事件来源可多路（hithink corporateActions / 官方 adjustment-factors dump / 巨潮分红
  送转公告 / 手动 POST），同一 ex_date 幂等覆盖，`source`/`created_at` 可审计；
  `corporate_event_coverage` 区分 COVERED / EMPTY / ERROR / UNKNOWN 覆盖状态。
- `created_at` / `checked_at` 统一 ISO-8601 UTC 文本（如 `2026-12-20T12:00:00.000Z`）。

### 2.3 派生层：因子 = 事件链派生 + 物化缓存

```sql
-- 派生缓存（= 现有 adjustment_factors，语义是“缓存”）
factor_daily(market, code, trade_date, factor)
    PK(market, code, trade_date)

-- factor(t) = ∏_{ex_date > t} adj（锚=最新）
```

- **重建**（唯一修复手段）：`DELETE (code)` + `INSERT`，由
  `generateFactorsFromEvents(localRaw, events)` 本地计算 —— **零外部行情请求**。
- 比值法（拉腾讯 qfq/同花顺 forward）承担两个用途：
  ① 事件库**初始回填/缺失段**（一次性、限量、带并发闸门）；
  ② 对事件源做**抽查校验**（误差阈值内接受，超标整码改回比值重建并标记事件源问题）。
- 当前**定稿口径**：二手事件源无法高保真重放腾讯 qfq，因此主因子 = 腾讯 qfq/raw
  比值逐日全密度；事件层（官方 dump 优先）用于除权观测、审计与门控重建。
- 前复权锚"最新"意味着新除权会整体缩放历史因子：在事件层只需**追加一条事件**，
  因子缓存按"事件版本"整码失效重建（毫秒级本地操作），不做逐日 UPDATE 修补。
- 派生层写入口统一打版本水印（factor_version），存入账本。

### 2.4 账本层：data_coverage + factor_coverage

```sql
CREATE TABLE IF NOT EXISTS data_coverage (       -- K 线覆盖账本（按周期）
    market            CHAR(2)   NOT NULL,
    code              CHAR(6)   NOT NULL,
    period            VARCHAR(8) NOT NULL,     -- DAILY / WEEKLY / MONTHLY
    first_date        DATE,                    -- NONE 覆盖起点
    last_date         DATE,                    -- NONE 覆盖终点
    bars              INT,
    updated_at        TIMESTAMP,
    PRIMARY KEY (market, code, period)
)

CREATE TABLE IF NOT EXISTS factor_coverage (     -- 因子覆盖账本（日频）
    market            CHAR(2)   NOT NULL,
    code              CHAR(6)   NOT NULL,
    first_date        DATE,                    -- factor_daily 覆盖起点
    last_date         DATE,
    factor_version    BIGINT    DEFAULT 0,     -- 派生水印
    updated_at        TIMESTAMP,
    PRIMARY KEY (market, code)
)
```

- 两本账领域分开：`data_coverage` 只记录 K 线事实层（NONE）覆盖，`factor_coverage`
  记录因子缓存覆盖与版本水印（语义日频，不随 WEEKLY/MONTHLY 重复）。
- 旧库的 `adjust` 维度与 `factor_*` 列由 `KLineStore` 构造时自动迁移（因子行转入
  `factor_coverage`，重建 `data_coverage`）。K 线明细表仍保留 `adjust` 列作为存量
  QFQ/HFQ 双轨标记。
- **写入挂钩**：`KLineStore.upsert/replace/deleteCode` 提交后在同一事务内更新本表
  （写入口唯一，采集/回填/修复自动带出账本）。
- **读取校验**：`queryRaw` 发现同码多 adjust（混口径）或与账本不一致 → 记
  `data_inconsistency` 告警事件并拒绝返回。
- 丢失重建：一次性 `GROUP BY market,code` 全表聚合（单次 ~1-2min），之后全部增量。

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

- backfill/force 不以"全市场全扫"为默认形态；全市场形态只用于建库。
- 重建进程被杀留下的半成品：账本 last_date 与真实缺口不一致 → 当日告警，不再静默。

### 3.3 陈旧判定

一律 `last_date < TradingCalendar.adjustToLastTradingDay(now)`，不使用"now−3 天"墙钟窗口。

## 4. 源请求契约

- 腾讯/同花顺分页接口：**增量首请求必须携带 (start, end] 精确窗口**；仅当该码账本为空
  （真建库）才允许"最近 640 根"式请求。
- 每码请求预算与并发闸门（因子同步 3 并发）扩展为通用"后台修复闸门"，源风控时
  整体路由到替补源（hithink ↔ 腾讯），不做逐码试错 + 600s 静默长睡。

## 5.5 数据覆盖与缺口（`GET /api/data/coverage` / `data_status`）

覆盖报告是「我知道什么、缺什么」的只读面，真源 = `CoverageService`（HTTP 端点与
agent 工具共用同一份实现）。

- **日线**：只读覆盖账本 `data_coverage`（一码一行 first/last/bars），用交易日历推算
  `first_date → last_date` 之间**应有交易日数**，与实际 `bars` 比对；缺口带
  `scope=internal` 与 `kinds.internal/lateStart/withoutLatestBar` 分类，上市前/退市后
  不冒充内部缺口；
  差 > `max(5, 1%)` 判缺口。全市场聚合只报「疑似缺口：应有 N 根，实有 M 根」，
  不逐股扫明细；**单码查询**才逐段定位（按日历枚举应有交易日 − 实际存在集合，
  相邻缺失合并成段）→ `gaps.segments[{from,to}]`。
- **基本面**：按连续季报判定——首尾之间的应有季数 vs 实际不同 `report_date` 数，
  上市前的 pre-IPO 报告期不计入应有季度（以日线首笔交易日为上市起点），
  缺季即缺口；单码查询列到具体缺失季度。全市场汇总额外给出
  `latestReport` / `latestReportCovered` / `latestReportTotal`，并分为
  `kinds.missingQuarter` 与 `kinds.staleLatestReport`，避免把“最新报告期只有少数
  公司披露”误读成全市场已覆盖。
- **新闻/资金流/公告**：源端是滚动窗口，只报**实际能到 XXXX-XX**（`note` 字段写明），
  抽样上限 `MAX_CACHE_FILES=500` 个文件，超出标 `truncated:true`——不假装扫全量、
  也不假装成功。
- **体积**：缺口清单只给前 `MAX_GAP_ENTRIES=20` 条 + 总数 `gaps.total`（对齐
  `/api/boot/status` 的精简做法），全市场响应保持在 KB 级。
- **agent 工具**：`data_status`（只读，可选 `code`/`topic`）与 `backfill_data`
  （`{code|all, phases, since}`，异步启动深补；写操作，需 HITL 审批）。`data_status` 传 `code` 时每个 topic 行下补
  「最早 X，缺口 N 段」。`backfill_data` 的 `since` 早于地板
  （`collect.kline.earliest`，默认 2015-01-01）→ **明确报错**，不静默钳制；
  放宽到默认窗口（`collect.historyYears`）以外时写审计日志（谁/范围/时间）。

## 5.6 数据源健康台账（`market.health.SourceHealth`）

"哪个源最好最快"必须是**代码可测量的事实**——agent 看不到延迟和限流，只能凭运气选源。

- **登记**：`record(source, op, ok, latencyMs, note)`；source ∈
  `tencent|sina|eastmoney|eastmoney-datacenter|eastmoney-news|hithink|baidu|local-db|ddg|deepseek-search`。
  每 (source, op) 维护**滚动窗口 50 次**：`successRate` / `p50Ms` / `p95Ms` /
  `consecutiveFails` / `lastOkAt` / `lastErrorAt` / `recoveryWindowMs`。
- **东财按独立可达性拆分**（2026-11-21 本机 curl 实测）：`eastmoney`=push2/push2his、
  `eastmoney-datacenter`=datacenter-web（财报/事件）、`eastmoney-news`=searchapi/so（新闻搜索）。
  实测依据：东财阻断是**单接口签名级**（host + path + 查询参数），同 host 同路径换参数即可一封一通：
  `push2his .../kline/get` 被封、同 host `trends2/get`/`fflow/daykline/get` 正常；
  `push2[delay] .../clist/get?fs=m:90+t:2`（行业板块）被封、同路径 `fs=m:90+t:3`（概念板块）正常；
  datacenter-web/searchapi 全程 200。登记分开 + (source, op) 分槽，按实际可达性判断——
  一个接口签名不通，不能把同 host 的其它接口判死。
- **可用性** `available(source, op)`：连续失败 ≥ 3 或限流冷却中 → false。
  冷却**复用既有** `TencentRateLimiter.remainingCooldownMs()`，不另造计时。
- **恢复窗口分源**（2026-11-21）：其它源 5 分钟；**东财（`source=eastmoney`）默认 6 小时**
  （`collect.eastmoney.banWindowMs`，钳 1 分钟–24 小时）。**封禁粒度按实测写死：单接口签名级**
  （host + path + 查询参数）——同一 host 同一路径换参数即可能一封一通：
  已实测被封 `push2his .../kline/get`（日线；换 secid/参数形态复现）与
  `push2[delay] .../clist/get?fs=m:90+t:2`（行业板块）；
  已实测正常 `trends2/get`、`fflow/daykline/get`、`clist/get?fs=m:90+t:3`（概念板块）、
  datacenter-web、searchapi。不是 IP 级、不是 host 级、不是子域级、不是「push2 家族」级。
  窗口按 `(source, op)` 分槽，只作用在被记录为失败的那个 op；参考项目曾记录更重的
  IP 级封禁（20+ 小时），是另一种封禁态（历史记录），6h→12h→24h 顺延同时覆盖两者；
  窗口到期后的首探仍失败 → 顺延（封顶 24h），探成功即回到 6h。
  **生产门禁当前只挂 `eastmoney|kline_day`**：不要给 push2/push2delay/datacenter/searchapi
  加共享熔断，实测同 host 其它接口是健康的，共享熔断会把它们一起判死。
- **腾讯 K 线三入口**（2026-11-21）：`web.ifzq.gtimg.cn` / `proxy.finance.qq.com/ifzqgtimg` /
  `ifzq.gtimg.cn` 同后端、限流独立；单入口约 600 次后返回空/501，**只冷却该入口 120s**
  再换下一个，三者都不可用才抛错。入口 501 是 WAF 限流**不是 IP 封禁**，不升全局熔断
  （否则另两个可用入口一起判死）。健康台账仍记 source=tencent，日志标注实际命中 host。
- **分钟线入口顺序**（2026-12-23）：`web.ifzq.gtimg.cn` 的 `mkline` 返回 301 →
  `web3.ifzq.gtimg.cn`（该域名 NXDOMAIN），另两个镜像仍直接 200。`TencentMinuteClient`
  先走 `ifzq.gtimg.cn` → `proxy.finance.qq.com/ifzqgtimg`，把 `web.ifzq` 留作末位兜底；
  冷却台账仍与日线共享（同一组网关，风控不分开算）。
- **埋点位置**（记录真实结果，不猜）：`TencentKLineClient`（day/qfq/index）、
  `SinaKLineClient.fetchDay`、`QuoteService`（实时单码/批量 + 新浪兜底）、
  `FundamentalsClient.fetch`（eastmoney-datacenter）、`MarketDataAbility` 新闻（eastmoney-news）、
  `SearchChain` 每个后端（deepseek/ddg，空结果也记失败）。
- **对外的两个面**：`GET /api/data/sources`（admin 读，每 (source,op) 一行）与
  只读工具 `data_status`（data-router 能力），后者描述要求 agent
  **回答里说明数据来自哪个源、是否降级**。
- **asOf 规则（2026-11-20 修）**：行情类 `asOf` 默认取行情时间戳；**成交量为 0 且成交额为 0
  （停牌/无成交）时改用本地 `kline_daily` 该码最后一根交易日**（单码索引查询）——腾讯对停牌股
  也回当前时间，不改的话永远"新鲜"。本地也查不到时退回时间戳，由 `SourceMeta` 判落后。
- **运维开关** `collect.tencent.disabled`（默认 false）：打开后报价与 K 线**跳过腾讯**
  （单码→新浪，批量→本地兜底），且不记腾讯健康样本（未服务 ≠ 成功）。
  用途：腾讯长期异常时强制降级、以及验证「非首选源」这条降级路径。
- **工具返回三件套**：`SourceMeta.of(serving, preferred, asOf, now, cooldown)` 纯函数判定
  `source/asOf/degraded(+reason)`；降级原因四类——换源（非首选）、数据落后、
  本地库/缓存兜底、源限流冷却。已接入 `get_quote` / `get_indicator` / `screen_stocks` /
  `compare_diagnoses`（其余工具随后续任务补齐）；`screen_stocks` 的 local 兜底会带
  `degradedReason:"实时快照为空，使用本地最近收盘（日期）"`。

## 5.7 数据源规范化（SourceSpec + BarNormalizer）

每接一个源就重新踩单位坑（688 股/手特例是活证据）。现在"源口径"是一份声明，
换算与入市校验集中在一处，写库路径只有一个闸门。

- **canonical（库内唯一口径，2026-11-20 实测）**：`adjust=NONE`；成交额=**元**；
  价格 2 位小数；成交量 = **非 688 手 / 688 股**（历史既定语义，见下方已知欠账）。
  判定单点 `Canonical.volumeUnitFor(code)`，别在别处重复 if。
  实测依据：600519 2024-11-18 `amount/(volume×100×close)=0.9997`；
  688981 同日 `amount/(volume×close)=1.0000`。
- **`SourceSpec`**：`(name, adjust, volumeUnit, amountUnit, priceScale, supportsZeroVolume, depth)`。
  每个 client 暴露 `spec()`：`tencent`/`sina` = `CANONICAL`（出口已规范化）、
  `eastmoney`/`tickflow` = `LOTS`（全板块手，688 需 ×100）、`baidu`/`hithink` = `UNKNOWN`
  （字段含义未核实 → **拒绝入市**，宁缺勿错）。
  能力声明：tencent/eastmoney=FULL、**tickflow=最近 2000 根（≈2019-01-18 起，`LIMITED_TICKFLOW_2000`）**、
  sina≈500、hithink≈420。深补路由优先级 **tencent → eastmoney → tickflow**（TickFlow 限额更严，
  只在前两者不可用时兜底）；`collect.backfill.source` 可强制指定某一路做验收。
- **`BarNormalizer`（入市闸门）**：`KLineIngestService.ingestNormalized` 内部调用，深补窗口/
  探针/东财/QFQ 全史/采集写入全部经过：
  1) 价 > 0；2) `high ≥ max(open, close)`、`low ≤ min(open, close)`；3) `volume ≥ 0`；
  4) `amount > 0` 时 `amount/(canonical股数×close)` 落在 ±15%（实测分布 0.994–1.005，
     用来抓万元/元、万股/手错位）；**amount==0 视为源未提供，只校验价与量**；
  5) 同批 `(code, trade_date)` 不得重复。
  不通过 → 该根丢弃、`normalizerRejected++`、日志采样前 5 条，**不写库**、不推进水位线；
  进度接口（工具 + HTTP）暴露 `normalizerRejected`。
- **TickFlow 深源（2026-11-21）**：`api.tickflow.org/v1/klines`，只支持"最近 N 根"（无 start/end
  分页）；count=2000 偶尔返回截断 JSON → 重试 3 次（500ms）→ 降级 count=1500 → 仍失败**抛错**
  （不返回空冒充无数据）；UNAUTHORIZED 明确报错。key 优先读配置（`config.json` 的
  `TICKFLOW_API_KEY`，经 SymbolSource），env/sysprop 兜底，**任何日志不输出 key**。
  实测口径：**必须显式 `adjust=none`**（默认 `forward` 是前复权，会把 qfq 价写进 NONE 库——
  实测 2020 年 raw 与库内逐值一致、qfq 差分红缩放）；成交量=手（688 亦然，由 normalizer ×100）、
  成交额=元（响应自带 amount 数组）、raw。
  已知坑：带项目默认 UA 的 Java 客户端会被 Cloudflare 发完响应头后卡住 body（curl 同 UA 正常）——
  TickFlow 专用简洁 UA，且整个交换（含 body）30s 墙钟超时。
- **已知欠账**：688 量为股，与其余板块不一致（新浪脚本时代的既定语义，腾讯/新浪两端都按此写入）。
  如需统一（全部改手），必须一次性迁移历史并重建因子，另行评估——**本轮不做历史迁移**。

## 5.8 数据源事实表（2026-11-21）

依据：参考项目 `~/Projects/a-stock-data/SKILL.md`（§1.2 腾讯 K 线、防封铁律、实测封禁案例）
+ 本项目 2026-11-20/21 实测。**只列已接入或已评估的源**；"未验证"绝不写成结论。

| 源（health source） | 端点 / 子域 | 限流特征 | 单位口径 | 深度 | 封禁 / 恢复 | 降级顺序 |
|---|---|---|---|---|---|---|
| 腾讯 K 线（`tencent`） | `web.ifzq.gtimg.cn` / `proxy.finance.qq.com/ifzqgtimg` / `ifzq.gtimg.cn` 的 `/appstock/app/newfqkline/get` | 三入口限流独立；单入口约 600 次后空 JSON / WAF 501；本项目 500ms+抖动配速 | 量：688/689=股，其余=手；当前不消费接口的成交额字段（`AmountUnit.NONE`，写库前 `mergeAmounts` 保留库内旧额） | 640 根/段、可分页全史（新接口忽略 start，按 end 回退并过滤 `[from,to]`）；无北交所 | **入口级**：失败入口冷却 120s，换下一个；三者都不可用才抛错 | → 东财 → TickFlow |
| 腾讯分钟线（`tencent`，op `minute_*`） | 三入口的 `/appstock/app/kline/mkline?param=<sym>,m5,,640`（优先 `ifzq` → `proxy`，`web.ifzq` 末位） | 与日线共用 `TencentRateLimiter` 与入口冷却台账 | 量=手；第 8 字段≈换手率×100；**不复权**、无成交额 | 单次 ≤640 根：m1≈2.7 日、m5≈13 日、m15≈40 日、m30≈80 日、m60≈160 日；无北交所 | 同腾讯日线（入口冷却 120s，三入口不可用才失败） | 旁路数据，无降级源 |
| 腾讯报价（`tencent`） | `qt.gtimg.cn/q=` | 500ms 闸 + 30/120/600s 熔断 | 股/手按板块（client 出口 canonical）、元 | 实时 | 限流 → 熔断（冷却期不发请求） | → 新浪 → 本地 |
| 新浪 K 线（`sina`） | `quotes.sina.cn`/`money.finance.sina.com.cn` | 1500ms 全局闸（惩罚敏感） | 量=股（688 同为股）；出口 `lotsFromShares` 转 canonical；无成交额 | ≈500 根（`LIMITED_500`） | 短时限流 | 深补不用它（深度不足） |
| 新浪报价（`sina`） | `hq.sinajs.cn/list=`（必须 `Referer: finance.sina.com.cn`） | 与 K 线共用 1500ms 闸；批量 ≤50 只/请求 | 量=股 → 手 | 实时 | 短时限流 | 报价第二源 → 逐码 |
| 东财 push2/push2his（`eastmoney`） | `push2his.eastmoney.com/api/qt/stock/kline/get`（`fqt=0`）、`push2.eastmoney.com`（资金流/列表/报价） | `EmRateLimiter` 1s+抖动，串行 | 量=手（688 也手，normalizer ×100）；额=元 | 全史；北交所 secid 约定未验证（客户端暂拒绝） | 2026-11-21 实测按**接口签名**封：`push2his .../kline/get` 与 `push2[delay] .../clist/get?fs=m:90+t:2`（行业）被封；同 host 的 trends2/fflow、同路径概念 `fs=m:90+t:3` 正常。更重的 IP 级封禁（参考项目 20+ 小时）是另一种封禁态。恢复窗口 6h→12h→24h，按 op 分槽，仅失败 op 在窗口内不发请求 | 深补第二源；被封 → 腾讯/TickFlow |
| 东财 datacenter（`eastmoney-datacenter`） | `datacenter-web.eastmoney.com/api/data/v1/get` | 1s+抖动（与 push2 共用配速器） | 财务/事件字段原样 | 全史季报/事件 | 独立可达：2026-11-21 上述接口被封时实测 200；5 分钟普通恢复窗口 | 东财接口被封时财报照常 |
| 东财搜索（`eastmoney-news`） | `searchapi.eastmoney.com` / `search-api-web.eastmoney.com` | 搜索接口，低频 | 新闻条目 | 滚动窗口 | 独立可达：2026-11-21 实测 200；5 分钟普通恢复窗口 | 新闻走缓存 |
| TickFlow（`tickflow`） | `api.tickflow.org/v1/klines`（`adjust=none`） | key 鉴权；count-only；偶发截断 JSON | 量=手（688 手，normalizer ×100）；额=元 | 最近 2000 根（≈2019-01-18 起）；无北交所 | UNAUTHORIZED 明确失败；5 分钟普通恢复窗口 | 深补第三源 |
| 百度 / 同花顺（`baidu`/`hithink`） | — | — | **字段口径未核实 → 拒绝入市** | ≈420–500 根 | — | 不入库 |

**北交所**：腾讯只返回最新 1 根日线（区间/分钟线为空，参考项目 2026-09-20 实测）、TickFlow 不支持；
东财 push2 的 secid `m=0` 理论上覆盖北交所（参考项目提及 920982→m=0），但 **2026-11-21 本机
push2his 正处于封禁期（连接被重置）无法实测** → `EastmoneyKLineClient.supports` 暂保持拒绝，
待解封后按 `0.920xxx` 实测再放开。新浪 K 线 `bj` 前缀实测可用（≈500 根浅源）。

**东财封禁粒度**：2026-11-21 本机实测是**单接口签名级**（host + path + 查询参数），
不是 IP 级/host 级/子域级，也不是「push2 家族」级——同一 host 同一路径换参数即可一封一通：
已实测被封 `push2his .../kline/get`（日线）与 `push2[delay] .../clist/get?fs=m:90+t:2`（行业板块）；
已实测正常 `trends2/get`、`fflow/daykline/get`、`clist/get?fs=m:90+t:3`（概念板块）、
datacenter-web、searchapi。推论：**任何整域熔断都会误伤**；现有「(source, op) 分账 +
只封具体 op」是正确形态，`collect.eastmoney.banWindowMs` 只作用在被记录为失败的 op。
参考项目记录的「IP 级 20+ 小时」是另一种更重的封禁态（历史记录），不是本机当前状态。

**成交额**：腾讯 fqkline 响应无 amount（`AmountUnit.NONE`）；`KLineIngestService.mergeAmounts`
只在库内已有正额时用旧值覆盖，**不会把 0 写成新额**——深补/采集切到腾讯不会抹掉既有成交额。

## 5.9 分钟线（旁路数据，2026-11-26）

分钟线只用于**事后校验**（日线出货日代理的误报率）与诊断佐证，不参与回测/评分，
也不写 SQLite：

- 存储：`$DATA/store/minute/<period>/<code>/<date>.jsonl.gz`，按日一文件、原子写；
  重复抓取按分钟合并（新覆盖旧），分批拉取不会截断已存日期
- 源：腾讯 `mkline`，单次 ≤640 根（m5≈13 日、m15≈40 日、m30≈80 日、m60≈160 日）；
  不复权、量=手、无成交额；北交所无分钟线
- 入口：`GET /api/minute/{code}`（读）、`GET /api/minute/{code}/coverage`、
  `POST /api/minute/{code}/fetch`（显式触网拉取最近窗口）
- 开关：`-Dminute.store.enabled=false` 全局关闭
- 已知边界：腾讯没有历史分页，2025–2026 全窗口分时不可得；当前只能覆盖最近
  13–160 个交易日（视周期），因此**历史窗口的日线代理误报率无法回归**，
  只能用最近窗口做前瞻校验
- 已用它完成第一次校验（2026-11-26，120 事件 + 120 放量对照，m15）：
  `scripts/validate_distribution_proxy.py`，结论见 `docs/aigu-framework.md` §10 第 6 条

## 6. 验收标准（不应再出现的症状）

- "补本周数据" = 账本定位落后名单 → 精确增量 → **≤ 30 分钟完成**，无需全市场轮扫；
- 截断/口径错乱/重建中断 → 账本不一致当日告警，修复走定向重建（触及 N 只而非全市场）；
- 因子缺口 → 事件法按除权日补齐（单日数十次事件请求），比值法仅抽查校验；
- 重建进程被杀 → 进度在账本/进度文件中，续跑从断点差量继续。

## 7. 开放问题

1. 因子读路径：物化 `factor_daily` 缓存 vs 事件链读时计算（事件少时更快），是否双轨；
2. `data_coverage` 与 `backfill progress.json` / `scheduler.json` 的职责边界（后者是任务
   状态，前者是数据状态）；
3. SQLite 单库容量：明细 + 因子 + 账本后的维护窗口是否仍需分库/归档；
4. **比值因子除权日一致性校准**：corporate_events 现为官方权威事件层（57,110 条/5,420 码），
   可机器核验腾讯比值口径在每个除权日前后的台阶（factor 应跳变到
   1/(1+bonus+allo×ap/(P_prev−div+allo×ap)) 附近）——把事件层从审计观测升级为对主因子的
   自动化除权日正确性巡检，属既有比值口径的防御，不改变存储方案。
