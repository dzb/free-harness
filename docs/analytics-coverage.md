# 分析层读取覆盖与剩余 SQLite 读取面（P2 梳理）

> 目标：逐层盘点 14 个已导出数据集在 Java/Python 中的实际读取路径，区分
> **已切 Parquet**、**已导出但读取仍走 SQLite/JSONL**、以及**应保留 SQLite 的真源/账本/运维写入面**。
> 结论用于排定 P2 切换优先级，不代表所有 SQLite 读取都需要替换。

## 1. 已切到 Parquet（Java `DuckDbAnalyticsReader`）

| 数据集 | 读取入口 | 覆盖方法（主路径） |
|---|---|---|
| `kline_daily` / `kline_weekly` / `kline_monthly` | `KLineStore` | `query`/`queryRaw`（raw/QFQ/HFQ/PIT）、`batchQuery`（含 PIT QFQ）、`anchorFactors`、`latestDate`、`earliestDate`、`latestDatesByCode`、`coverageBounds`、`recordCount`、`latestTwoCloses`、`recentDailyBars`、`recentDailyCloses`、`latestTradeDate`、`maxTradeDate`、`countDistinctCodes`、`factorCoverage`/`factorCoverageStart`、`amountMap` |
| `factor_daily` | `AdjustmentFactorStore` | `factors(code, market)`、`factors(code, market, from, to)`、`factorsByRange`、`count`、`hasFactors`（经 factors）；`MarketFactorDataProvider` 预取/因子图走这些入口 |
| `fin_data_versions` | `FundamentalsStore` | `queryRows`、`queryRowsByCode`、`loadAllRows`、`queryHistory`（含 Strict）、`query`、`coverageRows`、`quarterEnds`、`earliestDate`、`latestReportDate`、`count`、`totalCount`、`latestHasPublishDate`、`missingPublishDateCount`、`latestFetchedAt`、`replayCoverage` |
| `kline_index` | `IndexKLineStore` | `query`、`latestDate`、`recordCount` |
| `universe_history` | `UniverseHistoryStore`（及 `StockInfoIndex.allCnCodes(asOf)` 经其历史快照） | `latestOnOrBefore`、`firstSnapshotDate`、`lastSnapshotDate`、`coverage`（gaps） |

这些 Store 在读取失败/数据集缺失/stale 时均回退原 SQLite 路径并记录 WARN 与指标
（`/api/metrics.analytics`、`/api/data/stats.analytics`）。

## 2. 已导出但 Java 读取仍走 SQLite / 文件（P2 候选）

| 数据集 | 当前读取面 | 现状与影响 | 优先级 |
|---|---|---|---|
| `corporate_events` | `CorporateEventStore.events` / `count`（`ValuationService` 股息率、`/api/data/events`、因子事件查询） | 小表（约 5.8 万行）逐码查询走 SQLite；`corporate_event_coverage` 是采集账本未导出，应继续 SQLite | P2 中 |
| `stock_enrichment` | `StockEnrichmentStore.get/loadAll/count/fingerprintMaterial`；`StockInfoEnricher.warmup/loadCacheFromStore`；`SectorHeatService` 分类加载 | 启动预热/行业板块热力读取仍走 SQLite；已导出 `stock_enrichment`，可加批量 Parquet 读取（单次全表扫描） | P2 中 |
| `stock_industry_history` | `IndustryHistoryStore.industryAt/snapshotAt/conceptHistory/coverage/fingerprintMaterial`；`StockInfoEnricher` / `SectorHeatService` 历史分类 | PIT 行业/概念历史读取走 SQLite；已导出，适合加按日期/全量 Parquet 方法 | P2 中 |
| `stock_master` | `StockInfoIndex.loadFromDb()`（启动全量加载约 5.5k 行） | 导出但只有启动一次性全表装载，收益低；可作为 P2 低优先级对齐项 | P2 低 |
| `factor_panel` | `FactorPanelStore.load/exists`（`outputs/factor-panel/**/*.jsonl.gz`） | 导出 Parquet 已存在，但 Java 读的是 JSONL.gz 文件；需评估读 Parquet 与写出/修订号/原子文件语义的兼容；`FactorPanelStore` 仍写文件 | P2 高（数据量大） |
| `score_cache` | `ScoringSignalProvider.loadScoreCache/saveScoreCache`（`outputs/score-cache/*.jsonl`） | 导出 Parquet 已存在（`custom/` 子目录未导出）；Java 读 JSONL 文件；切换前需先解决 **输出型数据集的新鲜度/失效校验**（当前 `DuckDbAnalyticsReader.currentSourceFingerprint` 对 outputs 返回 null，auto 模式无法判断 stale） | P2 高（需先补 freshness） |
| `trading_calendar` | 无 Java 表读取面（`TradingCalendar` 使用内置 CN 日历 + HiThink 同步；`trading_calendar` 供研究/SQL 使用） | 仅导出派生数据集，Java 无 SQLite 读取点 | 保持现状 |

### 输出型数据集补充

- `CustomFactorPanelStore` 读写 `factors/values/panels/**/*.json`（自定义因子面板，按日期单值 JSON）；
  当前导出脚本只导出 `outputs/factor-panel` 标准面板，未包含该目录；它属于应用写路径缓存，
  暂不纳入 Parquet 读取切换，除非新增导出数据集。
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
| `validate_distribution_proxy.py` | 直接 `sqlite3` 读 `kline_daily`（分钟线验证研究） | 可纳入 P2 可选切换（研究辅助脚本，非主链路） |
| `walk_forward.py`、`ablation_runner.py` | 通过 HTTP API / runtime port 调应用 | 不直接读库，无需切换 |
| `compare_backtests.py`、`pm_eval.py` | 读回测/评估输出 JSON/JSONL 文件 | 不直接读 SQLite，无需切换 |
| `audit_data_consistency.py` | 直读 SQLite 全表做真源一致性审计 | **必须保留 SQLite**（审计真源，不能走派生层） |
| `backfill_cn_kline_sina*.py`、`backfill_cn_index_sina.py`、`rebuild_factors_from_events.py` | 写前水位/重叠校验/因子重建，直接 SQLite | **必须保留 SQLite**（写路径/回补工具） |
| `analytics_export.py` / `analytics_read.py` | 分析层导出与读取入口 | 不适用（自身） |

## 6. P2 建议顺序

1. **输出型新鲜度先补齐**：为 `factor_panel` / `score_cache` 在 Java/Python 读取侧增加输出源清单
   指纹校验（与导出器 `sourceFingerprint` 对齐），否则 Parquet 读取无法判断相对 JSONL/gz 是否 stale；
   然后切换 `FactorPanelStore` / `ScoringSignalProvider` 的**读**路径（写仍保留原子文件）。
2. **市场元数据读切换**：新增 `DuckDbAnalyticsReader` 的 `corporate_events`、
   `stock_enrichment`、`stock_industry_history` 方法，切换 `CorporateEventStore.events/count`、
   `StockEnrichmentStore`、`IndustryHistoryStore`、`SectorHeatService` / `StockInfoEnricher`
   的批量/单码读取，保持 SQLite 回退与账本不变。
3. **低优先级/可选**：`StockInfoIndex.loadFromDb`（`stock_master` 一次性装载）、
   `validate_distribution_proxy.py`；其余输出文件/账本读取保持现状并记录边界。
