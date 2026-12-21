# DuckDB 分析层真实库性能基准（P1-2）

> 环境：Windows / JDK 25 / DuckDB JDBC 2.0.1.0 / Python DuckDB 2.0.1 / 本机真实 `market.db`（2.1 GB）。
> 数据规模：`kline_daily` 8,713,335 行（12 个年分区）、`factor_daily` 7,910,739 行、`kline_index` 8,384 行、
> `kline_weekly` 1,845,396 行、`kline_monthly` 434,922 行、`universe_history` 11,066 行；
> 分析层核心 6 数据集导出约 **29.6s / ~210 MB**（全量含面板/评分缓存此前实测 ~76s / 587 MB）。

## 测试方法

- 导出分析层到临时目录（`kline_daily`/`factor_daily`/`kline_index`/`kline_weekly`/`kline_monthly`/`universe_history`）。
- 复制真实 `market.db` 到临时副本，避免基准读写污染原库。
- Java 基准通过 Store 公开入口（`KLineStore`/`AdjustmentFactorStore`）分别以
  `analytics.duckdb.enabled=false`（SQLite）与 `auto`（DuckDB，源指纹校验通过）运行；
  同一台机器同一份数据；表内为单次/中位数毫秒数。
- 内存用进程峰值工作集（Windows `GetProcessMemoryInfo`）观测同一 400 天批量查询。

## Java Store 读取结果

| 场景（Store 入口） | SQLite | DuckDB | 变化 |
|---|---:|---:|---:|
| `latestTwoCloses`（最新两日全市场） | 4 ms | 29 ms | DuckDB 慢 ~7x（小点查/索引场景 SQLite 更优） |
| `recentDailyCloses(30)` | 2,013 ms | 124 ms | DuckDB 快 **~16x** |
| `recentDailyBars(120)`（`/api/screen` 选股扫描） | 11,391 ms | 708 ms | DuckDB 快 **~16x** |
| `anchorFactors(asOf)`（全市场 PIT 锚） | 8,617 ms | 150 ms | DuckDB 快 **~57x** |
| `batchQuery(400d, QFQ, PIT)`（回测面板预热） | 50,868 ms | 6,504 ms | DuckDB 快 **~7.8x** |
| `factorCoverage(460d)`（回测启动因子覆盖校验） | 4,489 ms | 225 ms | DuckDB 快 **~20x** |
| `perCodeFactorRun(50 codes)`（原始 K 线 + 因子逐码读） | 414 ms | 2,367 ms | DuckDB 慢 **~5.7x** |
| 4 线程并发 100 codes（共享 reader/单连接） | 283 ms | 4,394 ms | DuckDB 慢 **~15.5x**，且并行无加速（连接串行） |

400 天批量查询（1,396,185 bars / 5,533 stocks）进程峰值工作集：
SQLite **4,543 MB** vs DuckDB **1,506 MB**（-67%）。

## 结论

1. **全市场聚合/批量读取收益明确**：回测 400 日面板、因子覆盖校验、横截面
   `recentDailyBars/Closes`、全市场因子锚对应查询在 DuckDB 下快 8–57 倍，且峰值内存约为
   SQLite 路径的 1/3。这些正是回测面板预热、`/api/screen`、数据 readiness 的热点。
2. **逐码 Parquet 查询是当前短板**：`queryRaw`/`factors` 每次按 code 对全部年分区
   `read_parquet` 扫描，DuckDB 每码 ~47ms（SQLite 索引 ~8ms）；因子运行 5,533 只股票的
   逐码读取会从 ~46s 放大到 ~4.4min。该路径目前不适合直接作为高频逐码读取默认入口。
3. **共享单连接会串行化并发读取**：4 线程 × 100 codes 的 DuckDB wall time ≈ 单线程总和，
   并行评分/回测中逐码查询会互相等待；需要连接/查询并行策略或批量预取。
4. **小点查保留 SQLite 优势**：`latestTwoCloses` 等小结果集/索引点查 SQLite 明显更快
   （29ms vs 4ms），虽然绝对值均很小。

## P1-2 识别的优化项（已由 P1-3 实施）

- `queryRaw`/`factors` 按 `[from,to]` 年份裁剪 `read_parquet` 文件列表（当前扫描全部年分区）；
  或提供按 range 批量预取（`Map<code,bars>` / factor map）供因子运行使用；
- 对因子运行/批量评分引入按 batch 的 DuckDB 内存物化/临时表或连接池；
- 评估小结果集/最新日期读取保留 SQLite 路径的混合路由（如 `latestTwoCloses`）。

## P1-3 优化后复测（range 裁剪 + 连接池）

实现内容：

- **年分区裁剪**：按查询日期范围追加 hive `year` 过滤，DuckDB 将其下推为 Parquet File Filter；
  `EXPLAIN ANALYZE` 实测 500 日逐码查询由 12 个年分区降为 `Scanning Files: 2/12`。
  `latestTwoCloses`/`recentDailyBars`/`recentDailyCloses` 额外按 manifest watermark 选择最近
  分区，命中数量不足时自动回退全量。
- **连接池并发**：`DuckDbAnalyticsReader` 由单连接 `synchronized` 改为
  `analytics.duckdb.connections`（默认 4，钳 1–8）有界惰性连接池，连接独立并行读 Parquet。
- **区间因子读取**：`AdjustmentFactorStore.factors(code, market, from, to)` 重载 +
  `MarketFactorDataProvider` 按 range 读取因子，逐码查询只触及所需年份。

同一份真实库副本（2.1 GB）与同一导出（核心数据 + 面板/评分缓存）复测：

| 场景 | SQLite | DuckDB（4 连接） | 变化 |
|---|---:|---:|---:|
| `latestTwoCloses` | 4 ms | 21 ms | DuckDB 慢 ~5x（小点查仍 SQLite 更优） |
| `recentDailyCloses(30)` | 1,597 ms | 127 ms | DuckDB 快 **~12.6x** |
| `recentDailyBars(120)`（`/api/screen`） | 9,015 ms | 535 ms | DuckDB 快 **~16.9x** |
| `anchorFactors(asOf)` | 6,799 ms | 120 ms | DuckDB 快 **~56.7x** |
| `batchQuery(400d, QFQ, PIT)` | 40,201 ms | 5,409 ms | DuckDB 快 **~7.4x** |
| `factorCoverage(460d)` | 3,823 ms | 163 ms | DuckDB 快 **~23.5x** |
| `perCodeFactorRun(50 codes, range 因子)` | 166 ms | 1,223 ms | DuckDB 慢 ~7.4x（仍待后续优化） |
| `perCodeFactorsFull(50 codes)` | 214 ms | 904 ms | DuckDB 慢 ~4.2x |
| `parallel4x100codes`（4 线程） | 93 ms | 918 ms | DuckDB 慢 ~9.9x |

并发连接池效果（同一查询/同一数据）：DuckDB 单连接（`connections=1`）4 线程 ×100 codes
**2,354 ms** → 4 连接 **918 ms**（约 **2.6x** 加速）；单连接时期该场景为串行总和。
range 裁剪效果：`perCodeFactorRun(50)` 从 P1-2 的约 2.4s（未限制因子区间、扫描 12 年）
降至约 1.2s；`EXPLAIN ANALYZE` 确认逐码查询只打开命中的 2 个年文件。

结论：批量/全市场聚合路径已获得 7–57 倍收益，并发读取瓶颈通过有界连接池明显缓解；
逐码查询因 Parquet 行组按年组织、每码仍需扫描命中年文件内的相关行组，绝对延迟仍高于
SQLite 索引点查（因子运行逐码约 24ms/码 vs SQLite 约 3ms/码）。后续若要让因子运行全面
切 DuckDB，可考虑按 code 前缀做二级分区/聚簇或 range 批量预取（一次查询取一批 code）。

## P1-4 批量预取复测（因子运行读取）

实现：`DefaultFactorRunService` / `FactorDslValidationService` 在 `beginRange` 后调用
`MarketFactorDataProvider.prefetch(codes)`，按同一 range 一次批量读取 K 线、因子、基本面并填充
provider 缓存；默认 `factor.run.prefetchMinCodes=300` 以下走原逐码懒加载。

真实库副本（2.1 GB；范围 `2025-10-01..2026-11-25`、lookback 500 天 →
实际读取 `2024-05-19..2026-11-25`，5,533 只代码 / 3,146,054 根 K 线）：

| 指标 | 结果 |
|---|---:|
| 直接 `batchQuery(NONE)`（K 线全市场范围） | 6.2–6.5 s |
| 直接 `factorsByRange`（因子全市场范围） | 3.1–3.2 s |
| 直接 `queryRowsByCode`（基本面批量） | 2.0 s（本机库缺 `fin_data_versions` 表，走 SQLite `fin_data` 回退） |
| `prefetch(all 5533 codes)` 总耗时 | 11.1–12.7 s |
| 预取后 `value(100 codes)` | 0–1 ms |
| 预取后尾部 `value(100 codes)` | 0 ms |
| 懒加载 `value(100 codes)` | 3.1–3.5 s（约 31 ms/码） |
| 懒加载全市场 5,533 只推算 | ~172 s |

结论：全市场因子运行的数据读取阶段由逐码约 172s 降到一次批量约 11–13s（读取约 **15x** 加速，
每次运行节省约 160s）；预取后缓存命中求值几乎零等待。实测全市场预取常驻内容（3.1M bars +
5533 只因子/基本面）进程峰值工作集约 **3.5 GB**（含 JVM/DuckDB），内存占用需预留余量；
小样本（<300 只）继续走逐码懒加载，避免整市场扫描开销。

## P1-6 增量导出复测

真实库（2.1 GB）导出 `kline_daily`（8.71M 行 / 12 年分区）+ `factor_daily`（7.91M 行 / 12 年分区）：

| 场景 | 耗时 | 行为 |
|---|---:|---|
| 首次全量 | 22.2 s | 写全部 24 个分区（含每分区 `sourceFingerprint`） |
| 无变化增量 | 2.0 s | 两个数据集全部 `skip ... unchanged`，不触碰 Parquet/manifest |
| 追加一条 2026-12-07 K 线 | 8.6 s | 只导出 `kline_daily/year=2026`，其余 11 年硬链接复用 |

`--full` 可强制全量重建；旧 manifest 缺分区指纹、分区文件缺失/大小不符时自动重导对应分区。
