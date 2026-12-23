# DuckDB 分析层：自动化与依赖方案

> 状态：**按需自动化已落地（2026-12-22）**；Python 导出 + Java 读取，本轮不移植导出器。
> 实施记录见 §6；§3.3 的 stale 指纹盲区补强仍未实施（当前按需检查依赖现有 `freshnessReport`）。
> 审计范围：`f87619d4..ba97dd98`（DuckDB 分析层与 Parquet 读取切换，20 个提交，109 个文件，+11,893 / −474）。

## 0. 结论摘要

- DuckDB/Parquet 分析层带来的批量读性能提升是真实的（项目基准 7–57×，峰值内存 −67%），但**导出一旦不跑，`auto` 会静默回退 SQLite，收益就等于零**。
- 运行时仍然只需要 JDK；**Python 只在“生成分析层”时需要**（以及仓库既有的研究脚本）。Parquet 读取由 Java 内嵌 `duckdb_jdbc` 完成。
- 决定：**先用 Python 导出器跑起来**，把它自动化到“用户只需要装 Python”：
  自动自举解释器/依赖、**按需触发**（不做定时任务/启动预热）、增量导出、失败静默降级。
- 彻底去 Python 的 Java 原生导出器**技术上可行**（关键能力已做原型验证），但本轮暂缓移植，记录方案与风险备查。

## 1. 背景：这次更新带来了什么

- 新增只读分析层 `<DATA_DIR>/analytics/v1`：Parquet 分区 + JSON manifest，SQLite 仍是唯一事务真源。
- `scripts/analytics_export.py` 导出 19 个数据集（含 diagnosis_outcomes 导出账本）；Java `DuckDbAnalyticsReader` 在 `analytics.duckdb.enabled=auto` 下经 `duckdb_jdbc` 优先读 Parquet。
- 15 个 Store 的读取入口切到分析层（K 线/指数/因子/财务/事件/主数据/富化/行业/宇宙/面板/评分缓存/自定义面板/分钟线/宏观/研报），
  manifest 校验失败、stale 或查询异常时回退 SQLite / JSONL / gz。
- 配套：源指纹新鲜度、sha256 分区校验、原子发布、增量导出、连接池 + 年分区裁剪、因子运行批量预取、`/api/metrics.analytics` 指标。
- 同批还有 schema 收敛（`fin_data_versions` 为真源、`factor_coverage` 拆分、`stock_master` / `stock_enrichment` 入库）、
  Windows 兼容修复与回测终态竞态修复。

### 1.1 已测到的收益（项目自带基准，Windows / JDK 25 / 2.1GB 真实库）

| 场景 | SQLite | DuckDB | 变化 |
|---|---:|---:|---:|
| `recentDailyBars(120)`（`/api/screen`） | 9,015 ms | 535 ms | ~17× |
| `anchorFactors(asOf)` | 6,799 ms | 120 ms | ~57× |
| 400 日 PIT `batchQuery` | 40,201 ms | 5,409 ms | ~7.4× |
| `factorCoverage(460d)` | 3,823 ms | 163 ms | ~23× |
| 400 日批量峰值内存 | 4,543 MB | 1,506 MB | −67% |

全市场因子运行预取约 172s → 11–13s；增量导出 22.2s 全量 → 2.0s 无变化 → 8.6s 单年。详见
[analytics-benchmark.md](analytics-benchmark.md)。

**不是全面提速**：点查/逐码查询更慢（`latestTwoCloses` 4→21ms；50 码因子读 166→1,223ms），
`factor.run.prefetchMinCodes=300` 以下仍走慢的逐码懒加载。适合批量/全市场聚合，不适合小点查。

### 1.2 审计发现的主要风险

1. **没有自动导出触发**：目前只有手动 `POST /api/admin/analytics/export`（以及 CLI）；scheduler 里没有任何引用。
   数据写入后源指纹变化 → stale → auto 回退 SQLite，直到有人重新导出。
2. **stale 判定是启发式**：源指纹是 `rows / watermark / max(updated_at) / sum(factor_version)` 聚合，不是内容哈希。
   - 例：`universe_history` 指纹只有 `COUNT(*) + MAX(trade_date)`，同日覆盖更新（改名/ST 变化）检测不到。
   - “源表缺失 / 无法计算指纹” 被当作可用（`freshnessError` 返回 null），`auto` 下可能读到旧 Parquet。
3. **双读路径的维护成本**：`DuckDbAnalyticsReader` ~2,746 行，几乎把 15 个 Store 的查询语义各重写了一遍；
   两套 SQL 的语义漂移是结构性风险（有测试，但覆盖面要大）。
4. **新迁移是破坏性的且未包事务**：`DROP TABLE fin_data`、重建 `data_coverage` 中途失败只打 WARN 继续跑；
   崩溃落在 drop 与 rename 之间会留下空账本/缺表。应包事务或先备份。
5. **体积/内存**：`duckdb_jdbc 2.0.1.0` jar 约 81MB；默认 4 连接 × `memory_limit=1GB`；全市场预取实测峰值约 3.5GB。
6. 小事：`KNOWN_DATASETS` 漏了 `macro_series` / `research_reports`，这两类读的指标落 `unknown` 桶；
   文档说 Python 不可启动返回 503，实际是 POST 先 202、随后后台 job failed；CI 最终仍只由 `v*` tag 触发。

## 2. Python 依赖结论（已确认）

- **只运行 Web/TUI/HTTP**：不需要 Python。没有 manifest 时 `auto` 走 SQLite，行为与更新前一致。
- **读取分析层**：不需要 Python。Java 进程内 `duckdb_jdbc` 读 Parquet、校验、回退都在 Java。
- **生成分析层**：需要 Python 3 + `duckdb>=2.0,<3`（`scripts/requirements-analytics.txt`），由
  `scripts/analytics_export.py` 完成；`POST /api/admin/analytics/export` 是在后台 subprocess 调它。
- **既有的研究脚本**（因子 IC / 中性化 / 组合 / 暴露等）本来就是 Python；新增的 `analytics_read.py`
  对 duckdb 是惰性 import，缺包/读失败返回 None 并回退 SQLite——已验证无 duckdb 的 Python 仍跑得过
  `scripts/tests/test_factor_research.py`。
- 导出产物 `analytics/v1` 可以在**另一台有 Python 的机器**生成后拷给 Java 端读，所以 Python 只需要存在于
  “做导出的地方”，不必和 app 同机。

## 3. 方案 A（本轮采用）：自动化 Python 导出，做到用户无感知

**目标体验**：用户装好应用和 Python（其余什么都不用敲）。应用自动准备 duckdb 依赖、首次导出、
之后数据变化时定期增量导出；Java 端自动切换到 Parquet；任何一步失败都安静降级回 SQLite。

### 3.1 解释器 / 依赖自举

1. 探测解释器：`analytics.export.python` → `ANALYTICS_EXPORT_PYTHON` → `python3` / `python`（Windows）。
2. 试跑 `python -c "import duckdb"`；已装则直接用。
3. 缺包则自动在应用自己的数据目录创建 venv（如 `<DATA_DIR>/analytics/venv`），
   `pip install -r scripts/requirements-analytics.txt`（固定版本范围 `duckdb>=2.0,<3`）。
   **不要要求用户手动 pip install**。
4. 离线/内网：发行包附带对应平台的 wheel，改用 `--no-index --find-links <wheels>`；
   `requirements-analytics.txt` 已经是固定范围的单一依赖。
5. 失败（没有 Python、pip 失败、无网络）：记录日志与 `/api/analytics/status` 原因，
   按有限退避重试，不阻塞启动；继续 SQLite。

### 3.2 按需触发（不做定时）

**不做**每日调度任务、启动时预热、定时 watchdog。只在用户真正使用与「分析层相关」的重入口时，
才检查是否需要导出并异步启动。

| 触发入口（建议接入点） | 行为 |
|---|---|
| 回测提交（单策略 / 多策略）、`/api/batch/run`（批量评分） | 进入重计算前调用 `ensureAnalyticsReady(reason)`：manifest 缺失或 stale → 后台触发一次增量导出；本次请求继续走 SQLite，不等待 |
| 因子运行 `factor_run`（候选数达到预取阈值）、`/api/screen` 等扫描入口 | 同上 |
| 手动 `POST /api/admin/analytics/export` | 保留，行为不变 |

- 检查结果（manifest 有效性 / stale 集合）可短 TTL 缓存，避免每次请求都扫指纹；触发前先看单飞与
  冷却/退避状态（失败后不反复启动 Python）。
- 触发后立即返回，**不阻塞当前请求**：本次用 SQLite 路径；导出完成后 Java reader 自动 reload manifest，
  后续读取 / 下一次使用切到 Parquet。如希望首次重任务等待导出完成，可作为二期选项（默认不等）。
- 复用现有 `AnalyticsExportService.trigger(...)`：异步、单飞（运行中重复触发 409）、`MaintenanceGuard.withLease`、
  超时/退出码/输出尾巴上报。
- 按需入口应避开正在进行的采集/回测写库高峰（或延后到写结束再触发）；
  `MaintenanceGuard` 只保证 DataPack 导入等待，不阻止普通采集写入。
- 只需要 `analytics.automation.enabled`（建议默认开启，可关）与失败退避/冷却秒数；不需要「调度周期」配置。

### 3.3 正确性：先补上 stale 盲区

自动化只解决“什么时候跑”，不解决“指纹看不出来变化”。建议二选一（优先 1）：

1. **写入侧失效**：在每个被导出的数据集写入时标 dirty / bump 一个单调 epoch（例如 `data_coverage.updated_at` 已有，
   但 `universe_history` 没有）；按需入口只看 epoch，不再只靠聚合指纹。
2. **文件级变化兜底**：按需入口比较 `market.db`（含 WAL）的 mtime/size；有写入就强制对所有源表数据集
   失效并重导（代价更高，但简单可靠）。
3. 至少要把 `freshnessError` 的“无法计算指纹”在 `auto` 下从 fresh 改为 stale（fail-closed）。

按需模式只在下次使用入口时发现变化；数据改了但一直没有新入口调用时不会触发导出——这是不做定时的取舍。

### 3.4 验收

- 新装机器上只有 Python（无 duckdb）：首次使用重入口 → 后台自动建 venv/装包并触发导出 → manifest 生成后
  下一次读走 Parquet，`/api/analytics/status` 显示 datasets fresh；全程无用户命令、无需重启。
- 没有 Python 或安装失败：应用照常使用（SQLite），状态接口与日志说明原因，无反复告警风暴。
- 写入新数据/手工改库后，下次使用重入口时检测到 stale → 触发重导 → 后续读取恢复 Parquet。
- 导出失败/manifest 损坏 → 自动回退 SQLite，不丢读、不阻塞请求。
- 测试覆盖：自举成功/失败、按需入口命中/stale 重导、冷却不重复触发、单飞 409、维护窗口 503、超时/非零退出、指标。
- 与正在运行的采集 / 回测错峰测试。

## 4. 方案 B（暂缓）：Java 原生导出器，去掉 Python

### 4.1 可行性（已做最小原型验证）

用仓库当前版本 `duckdb_jdbc 2.0.1.0` + JDK 25 在内存 DuckDB 上实测通过：

| 导出器依赖的 DuckDB 能力 | Java 侧结果 |
|---|---|
| `ATTACH sqlite (TYPE sqlite, READ_ONLY)` | 成功（读取 SQLite 表） |
| `COPY (...) TO '*.parquet' (FORMAT PARQUET, COMPRESSION ZSTD)` | 成功 |
| `read_parquet(..., hive_partitioning=true)` | 成功 |
| `parquet_file_metadata(...)` | 成功 |
| `read_json_auto('*.jsonl.gz', union_by_name=true)` | 成功（面板/评分缓存/分钟线用） |
| `DESCRIBE`、窗口函数、`hash(t)`、`arg_max` | 成功 |

`analytics_export.py` 的 DuckDB SQL 几乎可以 1:1 在 Java `Statement.execute` 重放；其余部分（manifest JSON、
sha256、目录遍历、gzip 解压、原子 replace、硬链接/复制、增量复用）都是 Java NIO/`MessageDigest`/现有 `JsonUtils` 能做的，
没有 Python 专属生态依赖。

### 4.2 代价与注意点

- 需要完整移植约 1,466 行 Python 导出器：manifest 格式、源指纹算法、分区级增量指纹、硬链接复用、原子目录替换、
  输出型数据集（因子面板/评分缓存/自定义面板/分钟线）都要对齐；并加 golden 对照测试
  （同一 SQLite：Python 导出 vs Java 导出的 rowCount/watermark/查询结果一致）。
- `ATTACH sqlite` 依赖 DuckDB `sqlite_scanner` 扩展：原型首次使用时自动下载了约 41MB 到
  `~/.duckdb/extensions/...`。离线发行要带各 OS/架构扩展，或改用 `DuckDBAppender`/JDBC 把行灌入 DuckDB 临时表绕开。
- 建议作为**独立 JVM 子进程**（同一 jar 的隐藏子命令）跑，隔离内存/异常，不影响主服务；或者严格限制
  `memory_limit`/`threads` 并在应用内跑。
- Windows 下非空目录的原子替换语义与 POSIX 不同，要专门处理后备/回滚。
- 复杂度不低于继续维护 Python 导出器；只有在“不能装 Python / 不能联网 pip / 需要单 JDK 交付”时才值得做。

### 4.3 重新评估的触发条件

- 目标用户环境不允许 Python 或 pip；
- 自动自举 Python 依赖在真实用户环境失败率高、或安装体验不可接受；
- 导出成为高频热路径，需要复用 Java 侧连接/内存管理。

## 5. 决策与后续

- **本轮决定**：保留 Python 导出器；实现方案 A（依赖自举 + **按需触发** + 失效修正 + 验收）。**不做 Java 移植。**
- **不做定时**：不新增每日调度任务、不做启动预热 / 定时 watchdog；只在上述使用入口按需启动。
- 当前状态仍是手工导出；在方案 A 落地前，`auto` 模式只有在有人执行过导出后才会提速。
- 实施顺序建议：
  1. 解释器探测 + venv/duckdb 自举（含离线 wheel 与失败降级）；
  2. 按需入口（重计算前的 `ensureAnalyticsReady`）+ 单飞/冷却；
  3. stale 检查与写入侧失效（修 §1.2-2）；
  4. 观测/状态端点补齐、回归测试；
  5. （暂缓）评估 Java 导出器。

## 6. 实施记录（2026-12-22）

已落地：

- `AnalyticsPythonRuntime`：探测已有的可用 Python/venv；缺 duckdb 时自动创建
  `<DATA_DIR>/analytics/venv` 并 pip install requirements（支持 `analytics.export.wheelhouse`
  离线目录）；失败落为 job failed，不阻塞主流程。
- `AnalyticsExportService.ensureAnalyticsReady(reason)`：缺失 manifest → 全量导出，
  有 stale 数据集 → 只导出 stale 清单；TTL（默认 30s）/失败退避（默认 300s）/单飞；
  `status()` 增加 `automation` 与 `pythonRuntime` 状态节点。
- `AnalyticsWarmup` 进程内回调 + OpsModule RuntimeHook 注册；接入入口：
  `BacktestRunService.executePinned`、`BatchDiagnosisService.run`、
  `ScreenAbility.screenJson`、`MarketFactorDataProvider.prefetch`。
- 没有新增 SchedulerPlan 任务或定时器；没有启动预热。
- 测试：`AnalyticsPythonRuntimeTest`（4）、`AnalyticsWarmupAutomationTest`（3）；
  app 模块本地 `jeno test` 1240 tests / 0 failed / 1 skipped。

未做（仍开放）：

- ~~§3.3 的写入侧 epoch~~ **已补**：`analytics_source_revision` 触发器 + `|rev=` 纳入
  sourceFingerprint（Java/Python 导出与读取两侧）；`universe_history` 同日覆盖等
  in-place 写入可发现。仍保留“源缺失→保持可用”的既有契约（未改 fail-closed）。
- “首次重任务等待导出完成”的选项（默认不等，本次请求走 SQLite）。
- Java 导出器移植（方案 B）。

## 7. 参考资料

- [analytics-export.md](analytics-export.md)：分析层导出/读取设计、manifest、auto 过期判定、运维 API
- [analytics-benchmark.md](analytics-benchmark.md)：真实库基准与 P1–P6 复测
- [analytics-coverage.md](analytics-coverage.md)：分析层读取覆盖矩阵与边界
- `scripts/analytics_export.py` / `scripts/analytics_read.py` / `scripts/requirements-analytics.txt`
- `free-harness-app/src/main/java/com/jujin/harness/app/ops/AnalyticsExportService.java`（导出触发服务）
- `free-harness-market/src/main/java/com/jujin/harness/market/analytics/DuckDbAnalyticsReader.java`（Java 读取/校验/回退）
