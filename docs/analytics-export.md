# DuckDB 分析层导出（Parquet 分区 + manifest）

> SQLite 仍是唯一真源；`analytics/` 是可随时全量重建的**只读派生分析层**。
> 不落共享 `.duckdb` 文件，DuckDB 仅作为导出/查询引擎；持久化格式 = Parquet 分区 + JSON manifest。
> 脚本：`scripts/analytics_export.py`；依赖：`scripts/requirements-analytics.txt`（`duckdb>=2.0,<3`，不进入 Java 主 jar）。

## 目录布局

默认根：`<DATA_DIR>/analytics/v1`（与 `DataLayout.dataDir()` 对齐，可用 `--out` 覆盖）。

```text
analytics/v1/
  kline_daily/year=2024/part-00000.parquet
  kline_index/year=2024/part-00000.parquet
  factor_daily/year=2024/part-00000.parquet
  kline_weekly/year=2024/part-00000.parquet
  kline_monthly/year=2024/part-00000.parquet
  fin_data_versions/year=2024/part-00000.parquet
  corporate_events/year=2024/part-00000.parquet
  stock_industry_history/year=2024/part-00000.parquet
  universe_history/year=2024/part-00000.parquet
  stock_master/part-00000.parquet
  stock_enrichment/part-00000.parquet
  trading_calendar/part-00000.parquet
  factor_panel/panel_version=v9/lag=lag90/revision=r2/year=2024/part-00000.parquet
  score_cache/strategy_id=aigu2/cache_version=v12/profile_fp=.../cache_variant=base/year=2024/part-00000.parquet
  custom_factor_panel/panel_key=<sha256>/year=2024/part-00000.parquet
  minute_bars/period=m15/year=2024/part-00000.parquet
  macro_series/part-00000.parquet
  research_reports/part-00000.parquet
  _manifest/
    kline_daily.json
    ...
  manifest.json                 # 全局清单（已发布数据集索引）
```

## 数据集与口径

| 数据集 | 分区 | 说明 |
|---|---|---|
| `kline_daily` | `year(trade_date)` | 原始 OHLCV（`adjust` 恒 NONE，不再导出该列） |
| `kline_index` | `year(trade_date)` | 基准指数日线（无成交额列） |
| `factor_daily` | `year(trade_date)` | 每日复权因子 `factor = qfq/raw` |
| `kline_weekly` | `year(trade_date)` | **物化视图**：由日线全历史按 ISO 周（周一起点）聚合；`trade_date`=该周最后交易日、`period_start`=周一、open/close 首末、high/low 极值、volume/amount 求和、`bars`=周内交易日数；每股日线 <20 根不派生 |
| `kline_monthly` | `year(trade_date)` | 月线物化：按自然月聚合（同上字段口径与 20 根门槛） |
| `fin_data_versions` | `year(report_date)` | 财报版本真源（含 `revision_id/visible_date/observed_date`） |
| `corporate_events` | `year(ex_date)` | 除权除息事件 |
| `stock_master` | 不分区 | 股票主数据（代码/名称/交易所/板块/地区） |
| `stock_enrichment` | 不分区 | 当前行业 + 概念标签快照（`concept_tags` 为 JSON 文本） |
| `stock_industry_history` | `year(effective_date)` | 行业 + 概念标签分类历史（PIT） |
| `universe_history` | `year(trade_date)` | 前向宇宙快照（名称/ST） |
| `trading_calendar` | 不分区 | 由 `kline_daily` 实际交易日派生的交易日历 |
| `factor_panel` | `panel_version, lag, revision, year` | 因子面板（原 `outputs/factor-panel/**/*.jsonl.gz`）：`trade_date, code, lq, st, bse, vg, mg, m20v, m20, m20s, growthReason, factors`；`factors` 为嵌套 STRUCT（字段随面板版本并集） |
| `score_cache` | `strategy_id, cache_version, profile_fp, cache_variant, year` | 评分缓存（原 `outputs/score-cache/*.jsonl`）：按文件名解析策略/版本/画像指纹/变体/日期，字段含 `code,name,industry`、各评分列（含 `entryTimingScore`）与嵌套 JSON 列 `valuationFactorsJson/scoreCoverageJson/missingFactorsJson/factorContributionsJson` |
| `custom_factor_panel` | `panel_key, year` | 自定义因子面板（原 `factors/values/panels/<64hex>/<YYYY-MM-DD>.json`）：`trade_date, code, score`；`panel_key` 为 `CustomFactorPanelStore` 的面板 key 目录哈希 |
| `minute_bars` | `period, year` | 分钟线（原 `store/minute/{period}/{code}/{YYYY-MM-DD}.jsonl.gz`）：`trade_date, code, time, open, high, low, close, volume, turnover_pct` |
| `diagnosis_outcomes` | `year` | 诊断复盘 outcome 账本（从 `HOME/diagnosis/memory/*.json` + `calibration-history.jsonl` 派生；排除 pending，去重）：`ticker, invest_style, market, date, decision, direction, confidence, position, raw_return_pct, alpha_return_pct, direction_hit, holding_days` |
| `macro_series` | 不分区 | 宏观序列（`macro_series` 表）：`series, period, value, yoy, mom, unit, source, as_of` |
| `research_reports` | 不分区 | 研报元数据（`research_reports` 表）：`info_code, code, title, org, analysts, rating, rating_change, publish_date, industry, eps_this, pe_this, eps_next, pe_next, pdf_url, source, fetched_at` |

**不在导出时固化 QFQ**：只导出 raw + `factor_daily`，前复权在 DuckDB 查询侧按
`raw(t) * f(t) / f(asOf)` 计算（与 `KLineStore` 同一口径）。

## Manifest 与原子发布

- `_manifest/<dataset>.json`：单数据集完整清单
  - `schemaVersion`、`generatorVersion`、`generatedAt`、`status`（成功发布 = `complete`）
  - `columns`（规范化后的列名/类型）、`partitionBy`（`["year"]` 或 `[]`）
  - `watermark`（该数据集最新业务日期）
  - `rowCount`、`sizeBytes`、`partitions[]`：每分区含 `key`、相对路径、`rows`、`bytes`、`sha256`
- `manifest.json`：全局清单
  - `format/layerVersion/generatorVersion/generatedAt`
  - `source`：源库文件名、大小、mtime 与源侧失效信号（`factorVersionMax` / `klineLatest` /
    `universeSnapshot` / `classificationLatest`，源表缺失时安全省略）
  - `datasets`：每个数据集指向 `_manifest/<name>.json`，并附行数/分区数/水位线/时间
- 原子性：
  - 数据集先写入 `.tmp-<dataset>-<rand>/`，成功后用目录 rename 替换旧目录（旧目录清理；
    `.old-*` 仅作替换窗口备份）；第二步 rename 失败时回滚 `.old-* → target`，下次导出
    开始时还会恢复中断留下的 `.old-*`；失败清理临时目录，旧数据与旧 manifest 尽量保持可用；
  - 每次写 manifest 走「临时文件 + `os.replace`」；读取方只信 `status=complete` 的条目；
  - 重导某个数据集时会清理该数据集已不存在的旧分区（如删掉某年数据后的陈旧年分区），
    全局 manifest 中其他数据集的条目保留。
- 只导 `--datasets` 子集时，全局 manifest 合并更新该子集，不重写其他条目。

## 用法

```bash
pip install -r scripts/requirements-analytics.txt
python scripts/analytics_export.py                               # 全量导出到 <DATA_DIR>/analytics/v1
python scripts/analytics_export.py --datasets kline_daily,factor_daily --out /path/to/analytics/v1
python scripts/analytics_export.py --datasets factor_panel,score_cache --outputs /path/to/outputs
python scripts/analytics_export.py --threads 4 --memory-limit 2GB
```

选项：`--db` 指定 `market.db`（默认 `harness_layout.market_db()`）；`--out` 指定输出根；
`--outputs` 指定 outputs 根（默认 `harness_layout.outputs_dir()`，因子面板/评分缓存来源）；
`--datasets` 逗号分隔数据集名；`--threads` / `--memory-limit` 约束 DuckDB 资源。

## 查询示例

```sql
-- 直接读 Parquet 分区（DuckDB CLI / Python）
SELECT year, count(*) FROM read_parquet('analytics/v1/kline_daily/year=*/*.parquet',
                                         hive_partitioning = true)
GROUP BY year ORDER BY year;

-- 前复权视图（按 asOf 锚定；不在导出层固化）
SELECT k.code, k.trade_date,
       k.close * f.factor / anchor.factor AS qfq_close
FROM read_parquet('analytics/v1/kline_daily/year=*/*.parquet', hive_partitioning=true) k
JOIN read_parquet('analytics/v1/factor_daily/year=*/*.parquet', hive_partitioning=true) f
  ON f.market = k.market AND f.code = k.code AND f.trade_date = k.trade_date
JOIN (
  SELECT code, factor FROM read_parquet('analytics/v1/factor_daily/year=*/*.parquet',
                                          hive_partitioning=true)
  WHERE trade_date = DATE '2025-12-31'
) anchor ON anchor.code = k.code;
```

## 边界与注意

- 分析层不进 `DataPack`；导入/替换 `market.db` 后重跑导出即可重建。
- 导出期间源库建议无写入（或接受快照内存在轻微跨表时间差）；脚本按 READ_ONLY attach SQLite。
- `stock_enrichment.concept_tags` / `stock_industry_history.concept_tags` 以 JSON 文本导出；
  需要展开时在 DuckDB 用 `json_extract` / `json_each` 查询。
- 因子面板 `factors` 以 STRUCT 导出，查询用 `factors.ROE`；新增因子字段在下次导出时由 `union_by_name` 自动并入 schema。
- 评分缓存 `custom/` 子目录未纳入 v1（文件名不含日期，无法按日期分区；脚本会打印提示）；旧 `v12` 等历史版本按原样导出并按 `cache_version` 分区隔离。
- 周/月线是从日线真源派生出的物化副本；若只重导 `kline_daily` 需同时重导 `kline_weekly,kline_monthly` 保持一致（全量导出默认自动包含）。

## Java 读取切换（回测 / 因子运行）

Java 侧通过 `free-harness-market` 的 `DuckDbAnalyticsReader` 读取分析层 Parquet（依赖
`org.duckdb:duckdb_jdbc`，仅读路径加载；写路径始终走 SQLite）：

- 开关：
  - `-Danalytics.duckdb.enabled=auto`（默认）— 分析层存在 `manifest.json` 时启用，否则用 SQLite；
  - `-Danalytics.duckdb.enabled=true|false` — 强制启停；
  - `-Danalytics.duckdb.dir=<path>` — 覆盖默认 `DataLayout.analyticsDir()`（`<DATA_DIR>/analytics/v1`）；
    reader、`AnalyticsExportService` 的 `--out`/status/venv 均走同一解析入口（显式 CLI `--out` 仍可覆盖）。
- 已切换读取入口（其他读取路径保持 SQLite；任一次 DuckDB 读取失败自动回退 SQLite 并 WARN）：
  - `KLineStore.query*`（raw / QFQ / HFQ / PIT asOf）、`batchQuery`、`anchorFactors`
  - `AdjustmentFactorStore.factors`（含 `factors(code, market, from, to)` 区间重载）
  - `StockInfoIndex.loadFromDb`（`stock_master` 启动一次性全量装载；失败回退 SQLite）
  - `CorporateEventStore.events/count`（`corporate_events`；`coverage` 采集账本仍 SQLite，
    `upsertEvents` 合并基于 SQLite 真源）
  - `StockEnrichmentStore.get/loadAll/count`（`stock_enrichment`，`StockInfoEnricher`/`SectorHeatService`
    经此读取）
  - `IndustryHistoryStore.industryAt/snapshotAt/conceptHistory/coverage/fingerprintMaterial`
    （`stock_industry_history`，`StockInfoEnricher`/`SectorHeatService` 经此读取）
  - 输出型数据集：`FactorPanelStore.exists/load` 优先读 `factor_panel` Parquet（仍用 `.ok`
    marker 校验标定/宇宙指纹，分析层 stale/失败回退 JSONL.gz）；`ScoringSignalProvider`
    标准策略评分缓存优先读 `score_cache` Parquet（含嵌套 JSON 字段还原），继续写 JSONL
    文件；自定义画像 `score-cache/custom/` 不在 v1 导出仍走文件
  - 自定义因子面板：`CustomFactorPanelStore.read/has` 优先读 `custom_factor_panel` Parquet，
    输出清单 stale/失败回退 JSON 文件；写/清理仍走原文件路径
  - 分钟线：`MinuteStore.load/dates` 优先读 `minute_bars` Parquet；输出清单 stale/失败回退
    原 `.jsonl.gz` 文件，写入/合并仍以文件真源为准
  - 宏观/研报元数据：`MacroStore.query`、`ResearchReportStore.query` 优先读对应 Parquet，
    失败/不可用回退 SQLite；`macro_fetch`/`research_report_fetch` 抓取缓存表仍 SQLite
  - `FundamentalsStore.queryRows` / `loadAllRows` / `queryHistory` / `query`
  - `IndexKLineStore.query` / `latestDate`
- 覆盖链路：因子运行（`MarketFactorDataProvider` → KLineStore/FundamentalsStore/AdjustmentFactorStore，
  因子按 `rangeStart-lookbackDays .. rangeEnd` 区间读取）、回测面板与评分
  （`BatchFactorPipeline`/`ScoringSignalProvider`/`KLineMarketDataAccess` 经同一 Stores 读取）。
- 分析层数据集：`kline_daily`、`kline_weekly`、`kline_monthly`、`factor_daily`、
  `kline_index`、`fin_data_versions`、`corporate_events`、`stock_master`、`stock_enrichment`、
  `stock_industry_history`、`universe_history`、`trading_calendar`、`factor_panel`、
  `score_cache`、`custom_factor_panel`、`minute_bars`、`macro_series`、`research_reports`、`diagnosis_outcomes`。
  口径：**导出 19 = 读取型 18 + 导出账本 `diagnosis_outcomes` 1**；后者只导出/审计，不进入
  Java/Python 读取型 `KNOWN_DATASETS`。缺失的数据集/输出清单 stale 时对应读取自动回退
  SQLite/JSON/JSONL/gz。
- 注意：`auto` 模式下只要 `manifest.json` 存在就优先 Parquet；`market.db` 更新后需重跑导出
  （或临时设 `analytics.duckdb.enabled=false`），避免读到旧快照。
### 因子运行按 range 批量预取（P1-4）

- `DefaultFactorRunService` / `FactorDslValidationService` 在 `beginRange` + 代码集合确定后调用
  `provider.prefetch(codes)`；`MarketFactorDataProvider.prefetch` 使用同一个 range
  （`rangeStart - lookbackDays .. rangeEnd`）一次性填充缓存：
  - K 线：`KLineStore.batchQuery(CN, DAILY, from, to, ADJUST_NONE)`（单次扫描，按 code 分组）；
  - 因子：`AdjustmentFactorStore.factorsByRange(market, from, to)` → `DuckDbAnalyticsReader.factorsByRange`
    （Parquet 单次 `year BETWEEN` 裁剪扫描；SQLite 回退单条范围查询）；
  - 基本面：`FundamentalsStore.queryRowsByCode()` → `DuckDbAnalyticsReader.queryRowsByCode`
    （`ROW_NUMBER() OVER (PARTITION BY code, report_date ORDER BY FIN_ORDER)` 去重最新修订，
    与逐码 `queryRows` 同口径；SQLite 回退从 `fin_data` 视图读）。
- 预取直接填充 `MarketFactorDataProvider` 的 bars/factorMaps/fins LRU 缓存；批量读取失败或
  返回空 K 线时不写入空缓存，求值阶段仍会按 code 懒加载回退（不因预取失败丢数据）。
- `factor.run.prefetchMinCodes`（默认 `300`）：候选代码数低于阈值时跳过整市场批量预取，
  继续逐码懒加载（实测约 31ms/码，阈值避免小样本运行被整市场扫描拖慢）；全市场/大批量
  因子运行（默认 universe 上限 6000）走高收益路径。


## 研究脚本读取切换

研究脚本通过 `scripts/analytics_read.py` 优先读取分析层 Parquet（DuckDB 只读）；
分析层不存在或对应数据集缺失时自动回退原有 SQLite / JSONL / gz 路径。

- 已切换脚本：
  - `factor_ic_study.py`：K 线（`kline_daily` + `factor_daily` QFQ 计算）、因子面板
    （`factor_panel` 数据集）、当前行业（`stock_enrichment`）、行业历史（`stock_industry_history`）。
  - `factor_neutral_ic.py`：复用同一读取层（bars / panel / industry）。
  - `factor_portfolio_study.py`：bars / panel / 行业 / 基准指数 `kline_index`。
  - `factor_exposure_report.py`：面板 `ASSET_SCALE`（`factor_panel`）与市场状态指数
    （`kline_index` 最近 60 根）；显式 `--panel` / `--scores` 语义不变。
- 面板来源优先级：显式 `--panel-dir` 始终读 gz 目录（保证旧夹具可复现）；未指定时若
  `factor_panel` 数据集存在则读 Parquet，否则回退 `factor_panel_dir()` gz。
  Parquet 分区组（`panel_version/lag/revision`）优先匹配 `runtime/factor-panel.revision`，
  否则取排序最后的一组。
- 环境覆盖：`HARNESS_ANALYTICS_DIR`（或 `ANALYTICS_DUCKDB_DIR`）可覆盖默认
  `<DATA_DIR>/analytics/v1`；Java 侧解析顺序为 `-Danalytics.duckdb.dir` → 同名 env →
  `ANALYTICS_DUCKDB_DIR` → 默认，因此同一 shell 导出对 Java 与研究脚本生效。
- 边界：`audit_data_consistency.py` 属真源审计脚本，继续直读 SQLite 账本/事实表，
  不经分析层；研究脚本输出 meta 增加 `panelBackend`（`parquet`/`gz`）便于核对。

## 后端 API 读取切换

经同一 `DuckDbAnalyticsReader` 委托，以下只读 API / 服务的行情类读取优先走分析层
Parquet（写接口、账本、运维元数据仍走 SQLite；读取失败自动回退 SQLite）：

- 行情/K 线/指标/筛选：
  - `GET /api/quote/{code}/kline`、`GET /api/cn/indicator/{code}/{name}` → `KLineStore.query`
  - `GET /api/quote/{code}`、`/api/quotes/batch` 的本地财报/估值补齐 → `FundamentalsStore.queryRows` / `fin_data`
  - `GET /api/screen` → `KLineStore.latestTwoCloses` / `recentDailyCloses` / `recentDailyBars` / `latestTradeDate`
  - 基本面筛选工具 → `KLineStore.latestTwoCloses` + `FundamentalsStore.loadAllRows`
- 数据状态/新鲜度/覆盖/就绪：
  - `GET /api/data/stats` → `maxTradeDate` / `countDistinctCodes` / `count`
  - `GET /api/data/freshness` → `latestDate`
  - `GET /api/data/coverage` 的基本面部分 → `FundamentalsStore.coverageRows` / `quarterEnds`
  - `GET /api/data/readiness` → `KLineStore.query` / `FundamentalsStore.queryHistory`
  - 新增委托：`latestTwoCloses`、`recentDailyBars`、`recentDailyCloses`、`latestTradeDate`、
    `maxTradeDate`、`latestDate`、`earliestDate`、`latestDatesByCode`、`countDistinctCodes`、
    `recordCount`，以及 `FundamentalsStore` 的 `coverageRows` / `quarterEnds` / `earliestDate` /
    `latestReportDate` / `count` / `totalCount` / `latestHasPublishDate` / `missingPublishDateCount` /
    `latestFetchedAt`。
- 有意留在 SQLite 的部分：K 线/因子覆盖账本（`data_coverage` / `factor_coverage`，采集一致性
  真源）、`corporate_events` 事件与因子覆盖审计、账户/自选/预警、会话/记忆/文档 RAG、研究报告/
  宏观缓存、分钟数据等运营与小表读写。

## 剩余只读路径切换（覆盖账本/因子审计之外）

以下此前仍直读 SQLite 的查询已全部改为经 `DuckDbAnalyticsReader` 优先读 Parquet
（缺失/异常回退 SQLite）：

- `KLineStore`：`coverageBounds`（回填守卫最早/最晚交易日）、`factorCoverage`（回测
  起点因子覆盖校验）、`factorCoverageStart`、`amountMap`（成交额映射）；连同上一轮的
  `query*` / `batchQuery` / `anchorFactors` / 横截面统计，除 `hasAdjust` 的 SQLite 存量
  双轨标记检查外，K 线读取均走分析层。
- `AdjustmentFactorStore.count`（`/api/data/factors/{code}` 的 factorCount）。
- `IndexKLineStore.recordCount`（指数行数统计）。
- `FundamentalsStore.replayCoverage`（回测/调度元数据里的可回放范围），以及上一轮的
  明细/汇总读取。
- `UniverseHistoryStore`：`latestOnOrBefore`、`firstSnapshotDate` / `lastSnapshotDate`、
  `coverage` 的缺失交易日判定（PIT 宇宙快照读取）。

**仍有意保留在 SQLite**：`data_coverage` / `factor_coverage` 覆盖账本、`hasAdjust`
（存量 QFQ/HFQ 双轨安全标记）、`CorporateEventStore` 事件与因子同步/审计（覆盖账本与
因子审计面）、`StockEnrichmentStore` / `IndustryHistoryStore` 写后立即读的同步元数据、
账户/会话/记忆/文档/研究报告/宏观等运营与小表。

## 导出口径守卫：K 线必须 raw（adjust=NONE）

- `analytics_export.py` 在写任何数据集之前，只要选中了依赖 `kline_daily` 的数据集
  （`kline_daily` / `kline_weekly` / `kline_monthly` / `trading_calendar`），会先检查
  `src.kline_daily` 是否存在 `adjust IS NOT NULL AND adjust <> 'NONE'` 的行。
- 存在存量 QFQ/HFQ 双轨行时：导出直接失败并给出数量/样例，**旧 manifest 与旧 Parquet
  保持不变**（避免分析层把存量复权价当 raw 再乘因子造成二次复权）。
- 同时上述 SQL 都带 `AND (adjust IS NULL OR adjust = 'NONE')` 防御过滤，防止校验与导出
  之间的并发写入混入非 raw 行。
- 修复方式：先重采集/清理存量双轨行（确认 `KLineStore.hasAdjust` 迁移完成）再重跑导出。

## 周/月线物化口径对齐（P0）

- 分析层周/月线以**日线全历史 + raw（adjust=NONE）**为唯一来源，口径与 Java
  `TechnicalSummary.computeWeekly/computeMonthly` + `PeriodKLineDeriver` 对齐：
  - 周键：日期所在周的周一（`date_trunc('week')`）；月键：自然月首日；
  - `trade_date` = 该周期最后一个交易日；`period_start` = 周/月起点；
  - `open` = 首日开盘、`close` = 末日收盘、`high/low` = 周期极值；
  - `volume`/`amount` = 周期内日线求和、`bars` = 周期内交易日数；
  - 单股日线总数不足 20 根时整只股票不派生周/月线（与 `PeriodKLineDeriver`
    的日线窗口门一致）；节假日短周仍保留；
  - 非法 OHLC/成交量日线（空值）不参与聚合。
- Java 侧同步修复 `TechnicalSummary.aggregate` 原先固定返回 `amount=0` 的问题，
  改为合并日线成交额；新派生的 SQLite 周/月线行与分析层一致。
- 注意：历史存量 SQLite `kline_weekly/monthly` 由过去增量派生窗口写入，可能包含历史
  缺口/旧口径行（如 amount 为零的旧行）；分析层是从日线全量重算的权威派生视图，
  两者行数/旧行可能存在差异，若需以 SQLite 表为准应在全量重建后再比对，后续可评估
  下线 SQLite 周/月线表。

## Manifest 校验与损坏回退（P0）

- 全局 `manifest.json`（Java `DuckDbAnalyticsReader.fromEnvironment` / Python `analytics_read.py`）
  必须为合法 JSON、`format="free-harness-analytics"`、`layerVersion=1` 且含 `datasets`；
  不满足则整体停用分析层并回退 SQLite/旧数据源。
- 每个数据集访问前校验 `_manifest/<dataset>.json`：
  - `dataset` 名、`status=complete`、`schemaVersion=1`、`format=parquet`；
  - `partitionCount` 与 `partitions` 数量一致、`rowCount` 与各分区 `rows` 求和一致；
  - 每个分区的 `path` 必须位于分析层目录内、文件存在、`bytes` 等于实际大小、
    `sha256` 与文件内容一致；各分区 `rows` 合法。
  - 全局 manifest 条目需 `status=complete` 且 `rowCount/partitionCount` 与数据集 manifest 一致。
- 任一校验失败：该数据集视为不可用，记录 WARN（Java）或 stderr 提示（Python），
  所有读取自动回退 SQLite / JSONL / gz；未通过校验的数据集不会被 DuckDB 查询。
- Java 侧分区哈希结果按 `路径|大小|mtime|sha` 进程内缓存，避免多个 Store/reader 重复读大文件；
  Python 侧校验结果按 `(root, dataset)` 进程内缓存，并提供 `analytics_read.reset_cache()`。
- 覆盖测试：
  - Java `DuckDbAnalyticsReaderTest.corruptManifestOrPartitionFallsBackToSqlite`：
    `status=partial` 回退、同大小字节翻转导致 sha256 不匹配回退、其他合法数据集不受影响；
  - Python `test_research_parquet_read.py`：
    `status=partial` 与分区字节翻转均使 `load_bars` 返回 None / `dataset_available=False`；
    测试夹具与 strategy 测试夹具均改为生成真实带 bytes/sha256 的 manifest。

## auto 过期判定（P0）

- 导出时每个 SQLite 源数据集在 `_manifest/<dataset>.json` 写入 `sourceFingerprint`
  （统一结构 `{"rows","watermark","extra"}`，全部为字符串/`null`）：
  - K 线族：优先 `data_coverage(DAILY)` 的 `SUM(bars)/MAX(last_date)/MAX(updated_at)`，
    账本缺失/为空时回退 `kline_daily` 的 `COUNT(*)/MAX(trade_date)`；
  - 因子：优先 `factor_coverage` 的 `COUNT(*)/MAX(last_date)/SUM(factor_version)`，
    否则回退 `factor_daily`；
  - 财务：`fin_data_versions` 行数 + 最新观测日 + 最新可见日；
  - 事件/主数据/维度：对应表行数 + 最大业务日期/更新时间（`corporate_events`、
    `stock_master`、`stock_enrichment`、`stock_industry_history`、`universe_history`、
    `kline_index`、`macro_series` 行数+MAX(as_of)、`research_reports` 行数+MAX(fetched_at)+
    MAX(publish_date)）；
  - 输出型数据集（`factor_panel` / `score_cache` / `custom_factor_panel` / `minute_bars`）：
    `sourceFingerprint` 来自对应输出目录文件清单
    （`factor-panel/**` 且相对路径 4 段的 `YYYY-MM-DD.jsonl.gz`，`score-cache/*.jsonl`
    匹配命名规则，`factors/values/panels/<64hex>/YYYY-MM-DD.json`，或
    `store/minute/{period}/{code}/YYYY-MM-DD.jsonl.gz`；`rows`=文件数、
    `watermark`=最新日期、`extra`=按相对路径排序的 `rel|size|mtime_ns` 的 SHA-256）；
    输出/源目录缺失时视为无法校验（保持可用），
    目录存在但文件增删改则判定 stale。Java/Python 使用同一算法。
- **源表修订号（revision，补聚合指纹盲区）**：`market.db` 新增
  `analytics_source_revision(dataset PRIMARY KEY, revision INTEGER)`，由
  `AnalyticsSourceRevision.ensure(db)` / exporter 的 `_ensure_revision_tracking(db)`
  幂等安装。对 13 张源表（kline_daily / kline_weekly / kline_monthly / kline_index /
  factor_daily / fin_data_versions / corporate_events / stock_master / stock_enrichment /
  stock_industry_history / universe_history / macro_series / research_reports）各装
  INSERT/UPDATE/DELETE 触发器；任何写入都会把该 dataset 的 revision +1（同日期改
  `universe_history.name/is_st` 这类聚合指纹看不出的 in-place 写入也会被发现）。
  读取/导出侧在 `sourceFingerprint.extra` 末尾追加 `|rev=<n>`（`trading_calendar`
  复用 `kline_daily` 的 revision）；输出型数据集不追加（仍用文件清单 size/mtime 指纹）。
  旧 manifest 无 `|rev=` 时与当前指纹不相等 → auto 判 stale 一次；
  revision 表不存在（旧库/未装触发器的单测夹具）时不追加，保持旧行为。
- 读取侧（Java `DuckDbAnalyticsReader` 经 Store 传入 `Database`；Python `analytics_read.py`）
  在 manifest 校验后比较当前 `market.db` 指纹：
  - `analytics.duckdb.enabled=auto`（默认）：指纹不一致 → 数据集判定 stale，记录 WARN
    （Python stderr），读取回退 SQLite/旧数据源；
  - `analytics.duckdb.enabled=true`（显式强制）：仍使用 Parquet，但记录 stale WARN；
  - 源库文件/表缺失、无法计算当前指纹（含 outputs 根目录缺失）→ 视为“无法比对”，
    保持可用（支持源文件已删除、仅保留分析层的场景）；显式 `true` 强制模式不因 stale 回退。
- 缓存：Java 按 Store/reader 实例在 `hasDataset` 首次调用时校验并缓存（正/负结果）；
  Python 按 `(root, dataset)` 进程内缓存，`analytics_read.reset_cache()` 可清除。
- 测试：
  - Java `staleSourceFingerprintFallsBackInAutoModeAndForcedOverrideWorks`：
    auto stale 回退空 SQLite、显式 true 强制读 Parquet、补齐同指纹后 auto 恢复读 Parquet；
  - Python `test_stale_source_fingerprint_falls_back_to_old_source`：
    源库指纹变化 → `load_bars` 返回 None，面板数据集不受影响；源库缺失时保持可用。

## 导出触发与运维闭环（P0）

后端新增 `AnalyticsExportService`（`app.ops`）与运维路由（`OpsModule`，均经 `AdminAuth`）：

- `GET /api/analytics/status`
  - `analytics.duckdb.enabled` 当前值、分析层/market.db/outputs 路径；
  - `maintenance`（active/reason/inFlight）；
  - `exporter`（脚本路径与存在性、Python 解释器、超时）；
  - `manifest` 概要（format/layerVersion/generatorVersion/generatedAt/source 信号/
    各数据集 status、rowCount、partitionCount、watermark、generatedAt、manifest 路径；
    JSON 损坏时返回 `valid=false`）；
  - `freshness`：经 `DuckDbAnalyticsReader.freshnessReport()` 逐数据集比较 manifest
    `sourceFingerprint` 与当前 `market.db`（`fresh` / `stale` / `unknown`，不触发哈希校验）；
  - `job`：当前/最近一次导出任务（state/exitCode/error/outputTail 等）。
- `POST /api/admin/analytics/export`
  - 可选 query `?datasets=a,b` 或 body `{"datasets":["kline_daily","factor_daily"]}`；省略 = 全量；
  - 异步单飞（同一时间只允许一个任务；运行中重复触发返回 409）；
  - 202 返回任务状态；导出在后台虚拟线程执行，外层包 `MaintenanceGuard.withLease`：
    - DataPack 维护窗口 `enter()` 会等待在途导出 lease 排空；
    - 维护进行中触发返回 503（`retryAfter: 30s`）；
  - 导出脚本缺失/Python 不可启动返回 503（`ExporterUnavailableException`）；
  - 任务失败记录退出码/错误/输出尾部（保留 4000 字符），旧 manifest/Parquet 不受影响。
- 命令解析与配置：
  - 脚本：`-Danalytics.export.script=<path>` 或 `ANALYTICS_EXPORT_SCRIPT`；
    默认按 `scripts/analytics_export.py`、工作目录、代码源相对路径（开发态仓库 / 发行包
    `free-harness/scripts/`）查找；
  - Python：`-Danalytics.export.python=python3` 或 `ANALYTICS_EXPORT_PYTHON`；
    缺省 Linux/macOS 用 `python3`，Windows 用 `python`；
  - 超时：`-Danalytics.export.timeoutSeconds=1800`（默认 30 分钟，超时杀进程并 FAILED）。
- 发行包：`scripts/build-release.sh` 把 `analytics_export.py` / `analytics_read.py` /
  `harness_layout.py` / `requirements-analytics.txt` 打进 `free-harness/scripts/`；
  `dist/README.md` 补充 `pip install -r scripts/requirements-analytics.txt` 与 API 用法。
- 数据变更联动：DataPack 导入/换库后源指纹变化会让 `auto` 读取判定 stale 并回退 SQLite；
  触发导出或手动运行脚本后恢复分析层读取。
- 测试：`AnalyticsExportServiceTest` 覆盖单飞与参数透传、导出期间维护护栏 lease 与
  维护拒绝/排空超时、非零退出码/超时状态上报、脚本缺失 503 语义、manifest 概要解析
  （合法/损坏）。

## 共享 reader / 连接生命周期（P1）

- **共享实例**：`DuckDbAnalyticsReader.fromEnvironment(db)` 按
  `analyticsDir 绝对路径 + sourceDb 身份 + auto/forced 模式` 做进程内共享缓存；
  `KLineStore` / `FundamentalsStore` / `AdjustmentFactorStore` / `IndexKLineStore` /
  `UniverseHistoryStore` 共用同一 reader 与同一 DuckDB 有界连接池，不再每个 Store
  各起一个引擎。
- **懒加载与动态 manifest**：auto 模式启动时 manifest 尚不存在也会创建共享 reader
  （`hasDataset` 返回 false 回退 SQLite）；运行中导出任务生成/更新 manifest 后，
  `hasDataset` 检测全局 manifest 的 size/mtime 变化自动重新解析并清空数据集校验缓存，
  不需要重启即可切到新分析层。
- **校验缓存**：
  - manifest 结构/sha256 校验按数据集 manifest 的 `size/mtime` 缓存，文件变化即重验；
  - 源指纹新鲜度按 `analytics.duckdb.freshnessTtlSeconds`（默认 30s）缓存，
    `fresh` 与 `stale` 到期都会重算（避免每条查询都打 SQLite，同时 stale 可自愈）；
  - `DuckDbAnalyticsReader.resetSharedCache()` / `shutdownAll()` 可强制清理（测试/运维）。
- **连接参数（可配置）**：
  - `analytics.duckdb.connections`（默认 `4`，钳 1–8）— 有界惰性连接池大小；每个借出的连接
    独立并发读 Parquet，避免逐码/批量读取被单连接 `synchronized` 串行化；
  - `analytics.duckdb.memoryLimit`（默认 `1GB`，按连接生效）
  - `analytics.duckdb.threads`（默认 `2`，钳 1–16，按连接生效）
  - `analytics.duckdb.tempDir`（默认 `<analyticsDir>/tmp`，自动创建并 `SET temp_directory`）
  - 连接空闲时归还池中复用，应用停止/`shutdownAll()` 关闭全部空闲连接；使用中连接归还时关闭。
- **年分区裁剪（range pruning）**：所有按日期范围读取的 SQL 追加 hive 列 `year` 过滤
  （`queryRaw` / `queryIndex` / `batchQuery` / `anchorFactors` / `factorCoverage` /
  `countDistinctCodes` / `latestDatesByCode` / `universe*` / `factors` 区间重载等）；
  DuckDB 在 Parquet 扫描规划阶段将其转为 File Filter，只打开命中的 `year=YYYY` 文件
  （例如近 500 日逐码读取只扫描 2/12 个年分区）。`latestTwoCloses`/`recentDailyBars`/
  `recentDailyCloses` 使用 manifest watermark 年份限制最近分区，并在命中数量不足时回退全量查询。
- **生命周期**：`DataModule` 的 `data.cache.shutdown` RuntimeHook 在应用停止时调用
  `DuckDbAnalyticsReader.shutdownAll()`（关闭 JDBC 连接、清空共享/哈希缓存）；
  `AnalyticsExportService.status()` 的 `freshness` 通过 reader `manifestReady()` 判断
  有效性与逐数据集新鲜度。
- **测试**：
  - `DuckDbAnalyticsReaderTest.sharedReaderLifecycleDynamicManifestAndConfig`：
    同 root/db/mode 返回同一实例、manifest 后生成时自动 reload 读到 Parquet、
    `tempDir` 创建、`shutdownAll()` 后重建新实例、`close()` 幂等；
  - `DuckDbAnalyticsReaderTest.factorRangeConcurrentPoolAndSqliteRangeFallback`：
    `factors(code, market, from, to)` 区间结果、连接池 4 线程并发读正确性、
    SQLite 回退路径的区间因子读取；
  - 现有损坏/过期用例在修改源文件后调用 `resetSharedCache()` 以验证重新校验/恢复。

## 可观测性（P1-5）

分析层读取指标由 `DuckDbAnalyticsReader` 进程内维护（重启清零；测试/强制重载可调
`resetSharedCache()` 重置），统一暴露在：

- `GET /api/metrics` → `analytics` 节点
- `GET /api/data/stats` → `analytics` 节点（与 `/api/metrics.analytics` 同源，含 manifest 摘要）
- `GET /api/analytics/status` → 导出/新鲜度/任务运维态（既有接口）

`analytics` 结构：

```json
{
  "enabled": "auto",
  "analyticsDir": ".../analytics/v1",
  "reads": {
    "ok": 12, "failed": 0,
    "totalMs": 42.5, "avgMs": 3.54, "maxMs": 8.1,
    "byDataset": {
      "kline_daily": {"ok": 8, "failed": 0, "totalMs": 20.0, "avgMs": 2.5, "maxMs": 5.0},
      "factor_daily": {"ok": 4, "failed": 0, "totalMs": 22.5, "avgMs": 5.6, "maxMs": 8.1}
    }
  },
  "fallbacks": {
    "total": 2,
    "byReason": {"datasetInvalid": 1, "stale": 1, "queryError": 0},
    "byDataset": {"kline_daily": 1, "missing_dataset": 1}
  },
  "pool": {"readers": 1, "maxConnections": 4, "active": 0, "idle": 2},
  "manifest": {
    "path": ".../analytics/v1/manifest.json",
    "exists": true, "valid": true,
    "format": "free-harness-analytics", "layerVersion": 1,
    "generatorVersion": "...", "generatedAt": "...",
    "datasetCount": 19,
    "datasets": {"kline_daily": {"status": "complete", "rowCount": 8713335,
                                  "partitionCount": 12, "watermark": "2026-12-04"}}
  }
}
```

- **query 计数与延迟**：在 JDBC `PreparedStatement` 执行层（`executeQuery`/`execute`/
  `executeUpdate`）统计成功/失败、总耗时/平均/最大耗时、按 `read_parquet` 数据集归桶；
  查询失败在 `reads.failed` 与会话级 `fallbacks.byReason.queryError` 同时体现。
- **fallback 原因**：`manifestUnavailable`（无/无效 manifest）、`datasetInvalid`（manifest
  校验失败/数据集未登记）、`datasetUnavailable`（目录无 Parquet）、`stale`（auto 模式源
  指纹过期）、`queryError`（读取抛异常，调用方回退 SQLite）。
- **连接池**：共享 reader 数量、总最大连接数、当前借出（active）/空闲（idle）连接数。
- **manifest 摘要**：只读 manifest 元数据（不重算分区 sha256；完整校验仍在读取数据集时做）。

## 增量导出（P1-6）

默认增量（`--full` 关闭复用，强制全量重建）。核心原则：**源指纹未变的数据集不动，变化的简单分区数据集只重写变化的年分区，未变化分区硬链接复用，删除的年份清理掉。**

1. **数据集级跳过**：计算当前源 `sourceFingerprint`（与 Java/Python 读取侧同一组 SQL），与 `_manifest/<dataset>.json` 中上次记录一致且现有 Parquet 分区文件存在/大小匹配时，直接复用旧清单与 Parquet，日志 `skip <dataset>: unchanged`，不重写文件；全局 `manifest.json` 仍会刷新 `generatedAt`/`source`。
2. **年分区级复用**（`kline_daily`、`kline_index`、`factor_daily`、`fin_data_versions`、`corporate_events`、`stock_industry_history`、`universe_history`）：
   - 每个分区清单新增 `partitions[].sourceFingerprint = {"rows","watermark","extra"}`（该年 row 数、分区日期最大值、全列 `hash(struct)` 聚合）；
   - 全局指纹变化时按年计算新指纹，逐分区比较：指纹相同且旧文件大小匹配 → 硬链接（失败回退复制）复用；变化/新增年份只按年导出；已删除年份从新目录剔除；若仅全局指纹变化（如覆盖账本 `updated_at` 变化而数据未变），仅更新 manifest 的 `sourceFingerprint/generatedAt` 不换 Parquet；
   - 变化年份 ≤2 时按年扫描导出，≥3 时仍走单次扫描临时 Parquet 再拆分。
3. **派生数据集**（`kline_weekly`、`kline_monthly`、`trading_calendar`）：源指纹未变直接跳过；变化时整数据集重导（周/月线跨年边界与 20 根门槛依赖全历史，不做局部年复用）。
4. **输出型数据集**（`factor_panel`、`score_cache`、`custom_factor_panel`、`minute_bars`）：
   - 新增源文件清单 `sourceFingerprint`（文件相对路径 + size + mtime_ns 的 SHA-256、文件数、最新日期）；清单一致且旧 Parquet 有效时整数据集跳过；
   - 清单变化时仍读取当前输出文件生成 `_all.parquet`，但按分区 data hash 复用未变化组合的旧 Parquet（硬链接/复制），只重写内容变化的 `panel_version/lag/revision/year` 或 `strategy_id/cache_version/profile_fp/cache_variant/year` 分区。
5. **安全回退**：旧版 manifest 缺少分区 `sourceFingerprint`、分区文件缺失/大小不符时自动视为需要重导；`--full` 强制全量；`_assert_raw_kline` 守卫、原子目录替换与 manifest 原子写规则不变。

用法：

```bash
python scripts/analytics_export.py                         # 默认增量
python scripts/analytics_export.py --datasets kline_daily  # 只增量更新该数据集
python scripts/analytics_export.py --full                  # 强制全量重建
```

真实库（2.1 GB）`kline_daily + factor_daily` 实测：首次全量 22.2s → 无变化增量 2.0s（全部 skip）→ 追加 2026-12-07 一条 K 线后仅重导 `year=2026` 分区 8.6s。

## 按需预热与 Python 运行时自举（2026-12-22）

不做每日调度任务、不做启动预热、不做定时 watchdog；只在重计算入口真正用到分析层时检查一次。

### 入口

以下入口调用 `AnalyticsWarmup.request(reason)`（app 装配时经 OpsModule RuntimeHook 注册的回调
转给 `AnalyticsExportService.ensureAnalyticsReady`）：

- 回测：`BacktestRunService.executePinned`（同步回测 / 回测 job / 多策略共用路径）
- 批量评分：`BatchDiagnosisService.run`
- 因子运行：`MarketFactorDataProvider.prefetch`（仅达到 `factor.run.prefetchMinCodes` 阈值的大批量预取）
- 全市场筛选：`ScreenAbility.screenJson`（`/api/screen` 与 screen 工具共用）

未走这些入口的读取（如普通行情查询）不会主动触发预热；没有 manifest 时照旧回退 SQLite。

### 检查与触发

- `ensureAnalyticsReady(reason)`：manifest 缺失/无效 → 触发全量导出；manifest 有效但
  `freshnessReport()` 有 `state=stale` 的数据集，或有可修复的 `state=unknown`（dataset manifest
  缺失/损坏）→ 只触发这些数据集（`--datasets`）。“未绑定源数据库 / 源表缺失” 的 unknown
  不做反复重试。
- 触发后立即返回，本次请求走 SQLite 不等待。导出完成后 reader 自动 reload manifest，
  后续读取（无需重启）走 Parquet。
- 检查结果有 `analytics.automation.checkTtlSeconds`（默认 30s）TTL；导出失败后
  `analytics.automation.failureBackoffSeconds`（默认 300s）内不重复启动；同一时刻单飞。
- `analytics.automation.enabled` 默认 true，设 false/0/off 关闭。
- 导出仍复用原有单飞（运行中重复触发 409）、`MaintenanceGuard.withLease`、超时/退出码处理。
- 状态：`GET /api/analytics/status` 的 `automation` 节点（lastEnsureAt/lastEnsureReason/
  lastEnsureOutcome/lastTriggerAt/lastSuccessAt/lastFailureAt 等）与 `pythonRuntime` 节点。
  预检异常（脚本缺失、python 自举失败等）也记 `lastFailureAt` 并进入 failureBackoff。
- 后端语义一致：Parquet `queryRaw` 复用 `KLineStore.isValidBar`；`factor_daily` 的
  `factor>0` 口径在 SQLite 的 factors/factorCoverage/anchorFactors 也统一；`latestFetchedAt`
  先按 report_date 取最新修订再 MAX(fetched_at)；custom_factor_panel 非法日历日期文件名
  在 Java 指纹与 Python exporter 两侧都忽略。
- **边界**：聚合指纹的 in-place 盲区已由 `analytics_source_revision` 触发器 + `|rev=`
  兜底（含 `universe_history` 同日覆盖）；源库/源表缺失时仍按既有契约保持“无法比对→可用”
  （支持仅保留分析层的拷贝场景），未改为 fail-closed。

### Python 运行时自举

用户只需要装 Python 3（不需要手动 pip install）：

1. 依次探测配置的 `analytics.export.python`（或 `ANALYTICS_EXPORT_PYTHON`）→ 平台默认
   `python3` / `python` / `py`；已能 `import duckdb` 就直接用。
2. 缺 duckdb 时在 `<DATA_DIR>/analytics/venv` 建 venv，并
   `<venv>/bin/python -m pip install -r scripts/requirements-analytics.txt`（缺文件则装
   `duckdb>=2.0,<3`）；已有可用 venv 优先复用。
3. 离线：`-Danalytics.export.wheelhouse=<dir>` 或 `ANALYTICS_EXPORT_WHEELHOUSE`，或把 wheel
   放在 requirements 同目录的 `wheels/` / analytics 同级 `wheels/`，会自动改用
   `--no-index --find-links`。
4. 失败（无 Python、pip/venv 失败、无网络）：后台 job 记录 failed + 原因，自动退避，
   主流程继续 SQLite，不阻塞请求。状态见 `/api/analytics/status` 的 `pythonRuntime`。

自举只作用于导出进程，不需要修改用户全局 Python 环境。
