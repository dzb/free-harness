# 分析层读取覆盖与剩余 SQLite 读取面（P2 梳理）

> 目标：逐层盘点 P2 收尾时 18 个读取型数据集在 Java/Python 中的实际读取路径，区分
> **已切 Parquet**、**仍需保留的 SQLite/JSON/JSONL/gz 回退或真源账本**。
> 2026-12-23 起新增的 `diagnosis_outcomes` 是诊断账本导出（不计入这 18 个读取型数据集），
> 当前分析层数据集总数为 19，见 [analytics-export.md](analytics-export.md)。
> 本轮读取切换已完成，本文同时作为覆盖矩阵与收尾记录；不代表所有 SQLite 读取都需要替换。

## 1. 已切到 Parquet（Java `DuckDbAnalyticsReader`）

| 数据集 | 读取入口 | 覆盖方法（主路径） |
|---|---|---|
| `kline_daily` / `kline_weekly` / `kline_monthly` | `KLineStore` | `query`/`queryRaw`（raw/QFQ/HFQ/PIT）、`batchQuery`（含 PIT QFQ）、`anchorFactors`、`latestDate`、`earliestDate`、`latestDatesByCode`、`coverageBounds`、`recordCount`、`latestTwoCloses`、`recentDailyBars`、`recentDailyCloses`、`latestTradeDate`、`maxTradeDate`、`countDistinctCodes`、`factorCoverage`/`factorCoverageStart`、`amountMap` |
| `factor_daily` | `AdjustmentFactorStore` | `factors(code, market)`、`factors(code, market, from, to)`、`factorsByRange`、`count`、`hasFactors`（经 factors）；`MarketFactorDataProvider` 预取/因子图走这些入口 |
| `fin_data_versions` | `FundamentalsStore` | `queryRows`、`queryRowsByCode`、`loadAllRows`、`queryHistory`（含 Strict）、`query`、`coverageRows`、`quarterEnds`、`earliestDate`、`latestReportDate`、`count`、`totalCount`、`latestHasPublishDate`、`missingPublishDateCount`、`latestFetchedAt`、`replayCoverage` |
| `kline_index` | `IndexKLineStore` | `query`、`latestDate`、`recordCount` |
| `universe_history` | `UniverseHistoryStore`（及 `StockInfoIndex.allCnCodes(asOf)` 经其历史快照） | `latestOnOrBefore`、`firstSnapshotDate`、`lastSnapshotDate`、`coverage`（gaps） |
| `custom_factor_panel` | `CustomFactorPanelStore` | `read`/`has` 优先 Parquet（`panel_key/year` 分区、输出清单新鲜度），stale/失败回退 JSON 文件 |
| `minute_bars` | `MinuteStore` | `load`/`dates` 优先 Parquet（`period/year` 分区、输出清单新鲜度），stale/失败回退 `.jsonl.gz` |
| `macro_series` | `MacroStore` | `query(series, limit)` 优先 Parquet，失败回退 SQLite |
| `research_reports` | `ResearchReportStore` | `query(code, from, org, limit)` 优先 Parquet，失败回退 SQLite |

这些 Store 在读取失败/数据集缺失/stale 时均回退原 SQLite 路径并记录 WARN 与指标
（`/api/metrics.analytics`、`/api/data/stats.analytics`）。

## 2. 原 P2 候选已全部完成切换

| 数据集 | 当前读取面 | 现状与影响 | 优先级 |
|---|---|---|---|
| `corporate_events` | `CorporateEventStore.events/count` | **已切换**：优先读 `corporate_events` Parquet，失败/不可用回退 SQLite；`coverage` 账本与 `upsertEvents` 合并仍用 SQLite 真源 | 已完成 |
| `stock_enrichment` | `StockEnrichmentStore.get/loadAll/count`（`StockInfoEnricher`/`SectorHeatService` 经此） | **已切换**：优先读 `stock_enrichment` Parquet，失败回退 SQLite；写路径仍 SQLite | 已完成 |
| `stock_industry_history` | `IndustryHistoryStore.industryAt/snapshotAt/conceptHistory/coverage/fingerprintMaterial` | **已切换**：优先读 `stock_industry_history` Parquet（按 asOf 做 year 裁剪），失败回退 SQLite；写/导入仍 SQLite | 已完成 |
| `stock_master` | `StockInfoIndex.loadFromDb()`（启动全量加载约 5.5k 行） | **已切换**：优先读 `stock_master` Parquet，失败/不可用回退 SQLite；仅启动一次性装载 | 已完成 |
| `factor_panel` | `FactorPanelStore.load/exists` | **已切换**：优先读 `factor_panel` Parquet（marker 校验 calibration/universe；输出清单新鲜度通过才用，否则回退 JSONL.gz；写路径仍写 JSONL.gz）；`CustomFactorPanelStore` 已单独切换 `custom_factor_panel` | 已完成 |
| `score_cache` | `ScoringSignalProvider` | **已切换**：标准策略评分缓存优先读 `score_cache` Parquet（含 `entryTimingScore` 与嵌套 JSON 字段）；写路径仍写 JSONL；`score-cache/custom/` 未导出继续文件读取 | 已完成 |
| `trading_calendar` | 无 Java 表读取面（`TradingCalendar` 使用内置 CN 日历 + HiThink 同步；`trading_calendar` 供研究/SQL 使用） | 仅导出派生数据集，Java 无 SQLite 读取点 | 保持现状 |

### 输出型数据集补充

- `CustomFactorPanelStore` 读写 `factors/values/panels/{64hex}/{date}.json`（自定义因子面板）：
  **已新增 `custom_factor_panel` 数据集并切换读取**（`read/has` 优先 Parquet，stale/失败回退 JSON；
  写/cleanup 仍文件路径）；按 `panel_key/year` 分区并纳入输出清单新鲜度校验。
- `score_cache/custom/*.jsonl` 文件名不含日期，导出器明确未纳入 v1；该子目录继续文件读取。

## 3. 已切 Store 内仍保留的 SQLite 读取（账本/元数据，合理）

| 位置 | 剩余 SQLite 内容 | 说明 |
|---|---|---|
| `KLineStore` | `data_coverage` 账本：`coverageRows`/`coverageRow`/`coverageMissingBefore`/`coverageLastDates`/`staleCoverageCount`/`rebuildCoverage`；`hasAdjust` schema 探测；写入/迁移 | 账本与写路径为真源，不导出为分析数据 |
| `AdjustmentFactorStore` | `factor_coverage` 账本更新/读取；`upsertFactors`/`deleteFactors`；`factors` 回退 SQLite | 写路径真源/覆盖率账本 |
| `FundamentalsStore` | `fin_data_versions` upsert/patch/迁移、legacy 迁移检测；分析读取失败回退 SQLite | 写路径真源 |
| `IndexKLineStore` / `UniverseHistoryStore` | 写入、DDL/迁移、分析读取失败回退 | 写路径真源 |

## 4. 必须保留 SQLite 的读取/写面（非分析层目标）

- **交易/账户/会话/诊断账本**：`accounts/*.db`、`sessions/`、`diagnosis/`、`backtest_runs`、
  `experiment` 配置/校准提案/失效票据、`diagnosis_memory`、`MemoryStore`、`ChatSessionStore`、
  `GoalStore`、`LoopTaskStore`、`ChatHitlStore`、`ToolAudit`、`Usage` 等（事务性/用户级/账本）。
- **采集/补数/迁移/运维**：`DataCollector`、`DataBackfillService`、`PeriodKLineDeriver`、
  `CorporateEventSyncService`、`AdjustmentFactorSyncService`、`TradingCalendar` 同步、
  `DataPackService`、数据库迁移/健康检查/覆盖率重建；TUI/HTTP 运维只读统计中直接查账本的部分。
- **文档 RAG / MCP / 长期记忆**：`documents` / `knowledge_chunks(FTS)` / memory shards；不是市场分析层。

## 5. Python 脚本覆盖

| 脚本 | 当前数据来源 | 结论 |
|---|---|---|
| `factor_ic_study.py`、`factor_neutral_ic.py`、`factor_portfolio_study.py`、`factor_exposure_report.py` | `analytics_read.py` 优先 Parquet（bars/panel/industry/index），失败回退 SQLite/gz | 已切换；仅保留 fallback |
| `validate_distribution_proxy.py` | `analytics_read.daily_rows` 优先 Parquet（原始 NONE 日线），失败回退 SQLite | 已切换 |
| `walk_forward.py`、`ablation_runner.py` | 通过 HTTP API / runtime port 调应用 | 不直接读库，无需切换 |
| `compare_backtests.py`、`pm_eval.py` | 读回测/评估输出 JSON/JSONL 文件 | 不直接读 SQLite，无需切换 |
| `audit_data_consistency.py` | 直读 SQLite 全表做真源一致性审计 | **必须保留 SQLite**（审计真源，不能走派生层） |
| `backfill_cn_kline_sina*.py`、`backfill_cn_index_sina.py`、`rebuild_factors_from_events.py` | 写前水位/重叠校验/因子重建，直接 SQLite | **必须保留 SQLite**（写路径/回补工具） |
| `analytics_export.py` / `analytics_read.py` | 分析层导出与读取入口 | 不适用（自身） |

## 6. P2 建议顺序

1. ~~输出型新鲜度先补齐 + 切换 `FactorPanelStore` / `ScoringSignalProvider` 读路径~~
   ——**已完成**：Java/Python 输出文件清单指纹校验已接入 auto 新鲜度；两个读取面优先走 Parquet，
   stale/失败自动回退 JSONL.gz / JSONL 文件。
2. ~~市场元数据读切换：`corporate_events` / `stock_enrichment` / `stock_industry_history`~~
   ——**已完成**：`DuckDbAnalyticsReader` 已实现对应方法并切换 `CorporateEventStore`、
   `StockEnrichmentStore`、`IndustryHistoryStore`（`SectorHeatService`/`StockInfoEnricher` 经 Store 生效）；
   SQLite 回退与采集账本保持不变。
3. ~~低优先级/可选：`StockInfoIndex.loadFromDb`（`stock_master` 一次性装载）、
   `validate_distribution_proxy.py`~~ ——**已完成**（两处均优先走分析层，保留 SQLite 回退）。
   其余输出文件/账本读取保持现状并记录边界。

## 剩余未切换 Store 读取面候选（P2-3 梳理）

| 候选 | 当前读取面 | 是否适合切分析层 | 建议 |
|---|---|---|---|
| `CustomFactorPanelStore` | `read/has` 读 `factors/values/panels/<64hex>/<date>.json` | 适合（纯派生面板缓存） | **本轮已切换**：新增 `custom_factor_panel` 导出数据集 + 输出清单新鲜度校验；写/cleanup 留文件 |
| `ScoringSignalProvider` 自定义评分缓存 | `outputs/score-cache/custom/v19_<sha>.jsonl` | 暂不适合 | 文件名为 hash，日期/画像维度已被哈希隐藏；v1 导出明确排除，继续文件读取 |
| `MinuteStore` | `store/minute/{period}/{code}/{date}.jsonl.gz` | **已切换**：新增 `minute_bars` 导出数据集（`period, year` 分区），`load/dates` 优先 Parquet，stale/失败回退文件；写入/合并仍以文件真源为准 | 已完成 |
| `MacroStore` / `ResearchReportStore` | SQLite 小表（宏观序列 / 卖方研报元数据） | **已切换**：新增 `macro_series` / `research_reports` 导出数据集，`query` 优先 Parquet，失败回退 SQLite；抓取缓存表仍 SQLite | 已完成 |
| `AccountStore` / `BacktestRunRepository` / `CalibrationProposalStore` | SQLite 账本/用户数据 | 不适合 | 事务性真源，必须保留 SQLite |
| `ChatSessionStore` / `GoalStore` / `LoopTaskStore` / `FactorRunStore` / `CustomScoringProfileStore` 等 | JSON/文件用户态与配置 | 不适合 | 用户会话/配置/运行账本，不是市场派生数据 |
| `JsonlDiagnosisStore` / `ThesisStore` / `ResearchNoteStore` / `ReportStore` | 诊断/研究产物文件 | 不适合 | 历史与研究正文真源，不纳入分析层 |

**本轮切换记录**：
1. `CustomFactorPanelStore`（`custom_factor_panel` 数据集）— 已实现导出、Java 读取、输出清单新鲜度校验、JSON 回退与回归测试。
2. `MinuteStore`（`minute_bars` 数据集）— 已实现导出、Java `load/dates` 读取、`period/year` 分区、输出清单新鲜度校验与 `.jsonl.gz` 回退。
3. `MacroStore` / `ResearchReportStore`（`macro_series` / `research_reports` 数据集）— 已实现导出、Java `query` 读取、源表指纹新鲜度校验与 SQLite 回退。

## 7. 收尾结论（P2 完成）

- P2 收尾的 18 个读取型分析层数据集均已接入导出与读取；后续新增的 `diagnosis_outcomes`
  仅作为导出账本。所有读取型市场/因子/面板/分钟/宏观/研报 Store 均已优先走
  Parquet，并保留 SQLite/JSON/JSONL/gz 回退（`auto` 模式按源表或输出清单指纹校验新鲜度）。
- **不再继续切换的剩余候选**：
  - `ScoringSignalProvider` 自定义画像评分缓存（`outputs/score-cache/custom/v19_<hash>.jsonl`）：
    文件名是 hash、无日期维度，且属于本地重算缓存；继续文件读取，不纳入 v1 导出。
  - 账户/会话/诊断/回测/实验/校准/审批/审计/记忆/Goal/Loop/文档 RAG 等账本与用户态 Store：
    事务性与用户级真源，按设计保留 SQLite/文件。
  - `TradingCalendar` 内置日历 + 采集同步，无 SQLite 表读取点；`trading_calendar` 仅作派生分析数据集。
- 结论：分析层读取切换工作收尾；后续新增读取面应按同一模式补数据集、输出/源指纹、回退与回归测试。
