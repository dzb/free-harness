# Free Harness 数据存储、回测引擎与策略因子审计

2026-12-06 · [审计基线 a81d2e7](https://github.com/dzb/free-harness/commit/a81d2e79659a8e5f8402d12ab0432dc80e38e621) · [三轮复核所用 main 2e7180e](https://github.com/dzb/free-harness/commit/2e7180ee02a76bdbc3a33f8a7ddef7fe5f623261) · Free Harness 0.1.10

**用于个人投研时，先确认三件事：历史日期能看见哪版财报，交易流水能否重建账户，以及收益是否包含信号日选中的全部仓位。** 三轮复核发现，财报面板行数正确仍可能缺季，相同的 GARP 策略可能因计算路径而改变候选资格，组合研究也可能因文件行序而少算一期。涉及旧库升级的用户还应优先核对 S3 的迁移边界。

| 固定的问题 | 对照条件 | 观察到的结果 |
| --- | --- | --- |
| 五月回测能看到哪份季报？ | 八月更正同一季报，分别从历史接口和批量预热入口读取 | 五月直查保留旧版 EPS，多日批量预热可能遗漏该季。仅切换到版本表又可能让九月的 16 行只覆盖 15 个季度。见 S1。 |
| 持仓的经济价值是否守恒？ | 已持仓股票每一股送一股，原始价格从 10 降至 5，零费用，无其他价格变化 | 引擎未增加持股，样例净值从 10,000 变成 5,000。 |
| 固定估值后，较高的财务组得分能否保持领先？ | 五只有完整因子的股票均通过价值类别门，依次比较无标签及同一首标签 | 两只股票原分 70.38、81.68，调整后分别为 42.97、37.23，排序翻转。见 F2。 |
| 投入相同的两只股票，组合收益能否复现？ | 成分、信号、价格与费用固定，有一只股票入场后缺三根行情；只交换首张面板两行 | 同样的退出价，报告可能为两期 +20.5604% 或一期 +9.8%。见 R3。 |

**审计范围。** 共 20 项编号发现，14 项 P1、6 项 P2。另列三项跨模块改进，涵盖数据库定位和运行成本。初审核对了产品基线的 967 个 Git 文件。复核时比较了两个提交的整树差异，后一次合并只新增本报告和 6 个复验文件，产品代码相同。审阅 SQLite 的数据布局和读写 SQL、JSON/JSONL 历史与索引、派生面板、回测生产入口，以及五个内置策略和三个 Python 因子研究命令。每项注明证据来自生产 SQL、Java 组件或原方法、完整 Python 命令，还是源码调用链。P1 表示可改变持久记录、净值、候选入选或研究结论。P2 表示条件受限的语义偏差、审计线索缺失或效率问题。没有用模拟样本估计线上频率、策略年收益或真实市场因子分布。

**第三轮定级。** F5 从 P2 调为 P1。同一历史回测可以因批量覆盖程度改变 GARP 财务资格，并将结果保存在同一缓存键；即使关闭诊股榜的平滑，这个问题仍然成立。B6 新增了会终止回测的反例，保留 P2，因为复现依赖稀疏指数历史；在三组控制以外，普通完整指数序列的发生频率未测。编号延续上一版，便于逐项核对。

**与前一日审计的关系。** 重新运行仓库既有的 12 月 5 日复验脚本，两项均返回 `PASS`。不同披露日的财报更正已能在历史直查中还原，重叠滚动窗口的复合收益字段也已置空。此次讨论的是批量读取、持仓期间公司行动和独立因子研究脚本等仍在运行的路径。[audit-replay-2026-12-05.py L22–93](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/docs/audit-replay-2026-12-05.py#L22-L93)

## 修复复核（2026-12-06，三轮复核后）

三轮复核提出的编号发现和跨模块改进均已落到当前 `main`。下表按当前实现和回归用例归档；原始审计证据仍保留基线 `a81d2e7`，本节不改变历史证据的结论。

| 项目 | 状态 | 当前实现与回归 |
| --- | --- | --- |
| S1 财报可见性/修订 | 已修复 | 版本表增加 `revision_id`、`observed_date`，旧表启动迁移；同公告日不同内容保留修订，实际观测后才对历史可见；`FundamentalsStoreTest`、`FundamentalsStoreMigrationTest`、`BatchFactorPipelineTest` |
| S2 复权覆盖账本 | 已修复 | 价格写入只更新价格列，因子边界/版本保留；全量重建从两张事实表计算；`KLineStoreTest` 覆盖价格先写/因子先写/重建 |
| S3 旧库迁移 | 已修复 | SQLite 主库与 WAL/SHM 一致迁移；拆库失败只清理本次新建文件；`DataLayoutTest`、`DatabaseSplitMigrationTest` |
| S4 全文检索修订 | 已修复 | JSONL/FTS 增加稳定 `_revision`，MATCH/LIKE 按修订合并，合并后才截断；结果带 `revisionCount`/`relatedRevisions`；`DiagnosisSearchIndexTest` |
| S5 回测结果文件 | 已修复 | 时间戳+UUID 文件名，`AtomicWrite` 原子发布，SHA-256 与文件同记录绑定；`BacktestResultWriterTest`、`BacktestRunRepositoryTest` |
| B1 公司行动 | 已修复 | 持仓送转/分红/配股在开盘成交与估值前入账，结果披露应用事件数/影响持仓/事件源可用性；`BacktestPortfolioTest` |
| B2 风控终止 | 已修复 | 输出请求/实际观察区间、停止原因和持仓；年化按实际观察期；定时入口同策略；`BacktestOutcomeTest` |
| B3 成交流水 | 已修复 | `Fill` 记录信号日/成交日/订单 ID/模型成交时间/实际数量/价格/金额/费用；JSON 由成交生成；`BacktestPipelineTest` |
| B4 减仓状态 | 已修复 | 减半成交后才标记，清仓/重建重置；加仓次数跨部分减仓保留；`BacktestPortfolioTest` |
| B5 现金缓冲 | 已修复 | 买入/加仓/回补统一受现金−净值×buffer 约束；同日竞争现金用例 |
| B6 基准读取 | 已修复 | 指数窗口按日缓存，稀疏历史按时间回溯；结果标注 `benchmarkRoles`，250 日查询/行数/堆增量回归；快照预填上限可配置；`KLineMarketDataAccessCacheTest` |
| F1 估值/分红周期 | 已修复 | PS 用 TTM 营收/EPS；股息优先实际近十二个月派息，无事件源才回退代理；价值门返回缺失/越界细分原因；`FactorEngineTest` |
| F2 同行估值 | 已修复 | PE/PB/PS 独立同行分位，按估值原因子惩罚；`IndustryScoreNormalizerTest` |
| F3 成长同比 | 已修复 | 只接受上年同一报告期，保留对比期/缺失原因诊断；`FactorEngineTest` |
| F4 板块领导力 | 已修复 | 个股/板块同窗口累计收益，概念标签按 `effectiveFrom` 回放；`SectorHeatServiceTest` |
| F5 评分入口一致 | 已修复 | 批量/串行 GARP 同财务门，去除诊股榜进程内 EMA，VALUE/AIGU 北交所过滤与批量一致；`BatchScoreSummaryTest` 及策略测试 |
| F6 缺失权重 | 已修复 | 缺失因子按中性计入分母，`scoreDetail`/`StockScore` 暴露覆盖率、缺项和逐因子贡献；`StockFactorsTest` |
| R1 IC 股票池/周期 | 已修复 | 剔除 ST/BSE/非流动，5/10/20 日标签独立，按市场共同日历推进；研究脚本 |
| R2 行业中性/规模 | 已修复 | 未知行业不分组，规模列明确为账面净资产代理；行业历史按 `effectiveFrom` 回放；研究脚本 |
| R3 组合缺失退出价 | 已修复 | 固定 1/N 权重，缺价仓位冻结权重并披露覆盖度，窗口按基准日历推进；研究脚本 |
| 跨模块：财报预读 | 已修复 | 面板首个缺失日才加载财报；`.ok` 完成标记让全热命中不解压整份面板 |
| 跨模块：研究路径 | 已修复 | 研究命令统一 `market_db()/cache_dir()`，元数据写入实际库路径、面板目录和区间 |
| 跨模块：回撤守护 | 已修复 | 读取已维护的 O(1) 回撤值，不再逐日重算完整指标快照 |

**本轮验证。** 全量后端测试 **1648 个通过，0 失败**，结构检查通过；研究脚本自动化测试 **5 项通过**（`python3 -m unittest discover -s scripts/tests`），CI 已新增 Python research job。修复后的 `main` 与基线证据的差异以本节和代码回归为准，不再用基线脚本的预期直接判断新结果。

**残余验收边界（逐项）。** 下列不是未实现的编号发现，而是当前实现仍无法满足的验收子项；在对应触发条件下才影响结果。

| 编号 | 残余边界 | 当前处理/影响 | 建议后续 |
| --- | --- | --- | --- |
| S1 | 迁移前同公告日旧修订已被旧主键覆盖，无法还原；未输出“可回放起始日”；冷/暖面板三入口对照测试仍不完整 | 迁移后新修订完整，历史旧版只能按已存行回放 | 增加 replayFrom/覆盖清单元数据，补单股-冷面板-暖面板对照 |
| B1 | 结果披露已应用事件数/影响持仓/事件源可用性，但无法区分“确实无事件”和“事件数据缺失” | 缺事件时静默不处理 | 引入事件覆盖清单/数据可用性标记 |
| B2 | 风控阈值固定 50%；排名入口已通过 `rankingEligible` 过滤 stopped/truncated，阈值仍未配置化 | 可排名列表不再混排，但不同入口无法自定义停止线 | 配置化 stop policy，按入口记录阈值 |
| B3 | `fillTime` 是日线引擎模型成交时间（09:30），不是真实日内成交回报时间；订单 ID 已补 | 日线回测可对账，分钟级时序不可复现 | 接入分钟/逐笔成交时间与真实回报 |
| B6 | 堆峰值只有 250 日测试上限（128MB），无运行时上报；快照预填默认 1,000 只 | 极端大样本/高并发下无生产告警 | 暴露 SQL/行数/堆指标，预填按部署配置 |
| F1 | 门禁细分原因已有方法，但批量入口未聚合“缺失/越界”统计 | 无法直接从运行摘要看拒绝构成 | BatchFactorPipeline 增加分类计数器 |
| F3 | 成长对比期/缺失原因只进 debug 日志，未持久化到面板或结果 | 面板/结果只能看到因子缺失，看不到原因 | 面板 Row 或结果诊断增加 growthReason |
| F6 | 逐因子贡献已暴露；仍无行业/规模/市场状态分层和同源因子重复暴露量化 | 无法回答“高分由哪一经济维度主导” | 生成分层诊断表与去重前后 Top-N 对照 |
| R2 | 行业历史从本版本开始记录；早于首条记录回退当前缓存；市值列仍是 ASSET_SCALE 账面净资产代理 | 历史早期行业归属可能不精确，市值暴露不是真实市值 | 补历史行业档案，改用当日市值口径 |
| R3 | 未输出“下次可用现金日” | 研究组合无法直接安排跨期资金 | 在 period 结果中增加 nextCashDate |
| S5 | 文件名使用 UUID，不是运行 ID/子运行 ID；内容哈希已绑定 | 结果文件可追溯，但无法仅凭文件名对齐 job | 用 job/run ID 命名或写入文件头 |
| 跨模块 | 面板 `.ok` 标记只校验文件大小，同尺寸损坏文件会被视为命中 | 极小概率复用损坏面板 | 标记加入内容摘要/行数校验 |



**数据边界。** 行业/概念标签历史从本版本开始记录；早于首条历史记录的日期回退当前缓存。`stock_info_history.jsonl` 未覆盖的历史迁移无法事后还原。

## 数据存储结构与一致性

`DataLayout` 将共享行情、机器级实验记录、操作系统用户的研究记录和每个投资账户的交易状态分开。备份或迁移时，需同时追踪数据库、对应的旁文件和数据库指向的外部产物。完整性问题集中在同一事实拥有多个表示的地方。财报同时有最新表和历史版本表，价格与复权共用覆盖账本的一行，回测摘要又指向独立结果文件。维护者需要能回答每份副本依据什么重建，以及重建后应当与哪一个查询逐项一致。 [DataLayout L305–316](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-kernel/src/main/java/com/jujin/harness/kernel/DataLayout.java#L305-L316) · [DataLayout L447–463](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-kernel/src/main/java/com/jujin/harness/kernel/DataLayout.java#L447-L463) · [AppDatabases L27–52](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/db/AppDatabases.java#L27-L52)

| 数据域 | 当前表示 | 恢复与核对单位 |
| --- | --- | --- |
| 证券行情和财报 | `market.db` 中的个股与指数 K 线、公司行动、日复权因子、财报版本与覆盖表 | 以市场、证券、交易日或报告期定位原始行。用每版实际可用时间重放。同一份原始数据应产生同一份派生覆盖和因子。 |
| 账户与研究 | 账户库保存状态与交易。用户目录保存逐股诊断 JSONL、按风格索引与诊断全文检索库 | 账户库按账户恢复，研究账本按独立决策修订恢复。全文与按风格的查询应能定位同一条原文。 |
| 策略实验与缓存 | 共享 `experiments.db` 保存运行摘要，用户 `outputs/backtest` 保存完整结果，因子面板另带版本与修订号 | 用运行 ID、输入版本和内容摘要验证完整结果。备份清单须覆盖文件与引用关系。需要重算时能说明使用了哪版输入。 |

### S1 · P1 · 同一季财报在逐股查询与批量历史面板中可见性不同

**证据。** 在当前生产 SQL 上写入 3 月 31 日季报，两次正式披露为 4 月 20 日 EPS 1 和 8 月 20 日 EPS 2。按 5 月 1 日、9 月 1 日查询版本表得到 1、2，仓库已有测试覆盖了这项修复。批量面板预装当前表，只收到 8 月这一行。给原 `historyLines` 方法传入该预装结果，5 月得到空列表，9 月得到 EPS 2。该样本仅有一个季度。存在其他季度时丢失的是该期财报。生成面板时会把由此得到的稳定因子写入面板。单股查询和跨日预热因此可能为同一策略提供不同输入。 [FundamentalsStore L96–119](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/FundamentalsStore.java#L96-L119) · [FundamentalsStore L313–327](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/FundamentalsStore.java#L313-L327) · [FundamentalsStoreTest L70–79](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/test/java/com/jujin/harness/market/store/FundamentalsStoreTest.java#L70-L79) · [FactorEngine L75–83](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L75-L83) · [BatchFactorPipeline L258–269](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L258-L269) · [BatchFactorPipeline L351–364](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L351-L364) · [BatchFactorPipeline L375–395](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L375-L395)

**16 个季度的对照。** 无修订时，逐股 SQL 和批量 SQL 加生产 Java 过滤方法均给出相同的 16 个季度。给 2024Q1 增加 8 月 20 日的更正，将 EPS 从 16 改为 99。查询 5 月 1 日时，逐股仍返回 16 季，批量只余 15 季；9 月 1 日两路均为 16 季，最新 EPS 均为 99。再单独模拟一个拟议修法：只把预读 SQL 换成版本表并按可见日倒序。5 月恢复，但 9 月批量出现同一季的 99 和 16，挤走 2020Q2，形成 16 行、15 个不同季度。必须先按截止日为每季选一版，再对不同季度取最近 16 个。单季的旧探针无法识别后一种错误。

**触发入口。** 默认启用面板的情况下，单日缓存缺失时走逐股版本查询；多日批量预热会先加载当前表，全局预载非空才走上述内存过滤。两路写同一日期、滞后和修订号的面板，先构建的内容可被另一入口复用。SQL 与 Java 过滤已复演，缓存分支依据源码核对。[FactorPanelStore L68–75](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorPanelStore.java#L68-L75) · [BatchFactorPipeline L216–234](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L216-L234) · [BatchFactorPipeline L254–301](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L254-L301) · [BatchFactorPipeline L375–395](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L375-L395)

**另两个版本边界。** 来源若沿用旧公告日，`visible_date` 相同，按现有主键替换，重放 5 月得到 EPS 2。上一轮随仓脚本已明确记录这个限制。本次新增证据是异日更正也会造成面板与单股读取分叉，以及补写日期时两表不同步。若初始公告日为空，再把同一行补成 4 月 20 日，补写只更新最新表。实测在同一进程内，最新表已记录日期，历史表仍为 null，在 90 天兜底期下，5 月 1 日仍读不到该期。初始化时现有迁入 SQL 可能补出一行，重启不应成为读写一致的前置条件。 [旧审计的同日更正对照](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/docs/audit-replay-2026-12-05.py#L63-L74) · [FundamentalsStore L53–86](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/FundamentalsStore.java#L53-L86) · [FundamentalsStore L134–148](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/FundamentalsStore.java#L134-L148) · [FundamentalsStore L191–199](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/FundamentalsStore.java#L191-L199) · [FundamentalsStore L418–433](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/FundamentalsStore.java#L418-L433)

**修复与验收。** 给单股和预热共用一个“截止日每季最后可见版本”的读取实现，批量入口可用一次排序扫描。修订标识、实际首次观测时间、来源公告日分开保存，同事务维护公告日期更正。将上述三组数据分别通过单股、冷面板和暖面板读取，对比每个季度的版本、数值及由它计算的因子。缺少真实历史版本的存量数据应标明可回放范围。

### S2 · P2 · 更新日线会清空仍然有效的复权覆盖和版本号

**证据。** 因子写入路径用 `UPDATE` 在已有日线覆盖行上写因子起止日期并递增版本。下一次普通未复权日线写入会删除整条覆盖行，只从价格明细重建价格字段。以生产 DDL 和 SQL 在内存 SQLite 重放，先写 1 月 3 日日线和当日因子，账本为 1 根价格、因子日期 1 月 3 日至 1 月 3 日、版本 1。新增 1 月 4 日日线后，账本为 2 根价格、因子起止日期均空、版本 0，而 `factor_daily` 仍有 1 行。全量重建有同样的覆盖重置。因子工具会同时给出实际行数、空日期和 0 版本，其缺口判断还要求 `factorFrom` 非空。此反例验证的是覆盖和版本报告，受测因子值仍在明细表中。 [AdjustmentFactorStore L93–116](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/AdjustmentFactorStore.java#L93-L116) · [KLineStore L643–653](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/KLineStore.java#L643-L653) · [KLineStore L1054–1065](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/KLineStore.java#L1054-L1065) · [KLineStore L1194–1206](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/KLineStore.java#L1194-L1206) · [MarketDataAbility L80–99](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/ability/MarketDataAbility.java#L80-L99)

**交换写入顺序。** 先写因子 0.7，覆盖更新命中 0 行。先有价格再写 0.8 时版本为 1；新增日线后回到 0，把同一天的因子更新为 1.2，版本再次为 1。两个不同事实由此取得相同版本号。可直接观察的后果是数据诊断和覆盖接口给出歧义记录；这个样本没有测得回测净值变化。[FactorEventHandlers L159–171](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/handler/FactorEventHandlers.java#L159-L171)

**修复与验收。** 可将价格与因子覆盖各自持有，或根据改动的事实表定向更新对应列。全量重建同一次提交中从两张事实表计算。分别按“先价格再因子”“先因子再价格”“只回填旧价格”“全量重建”执行。同一批事实最终应有相同边界，价格写入不应清零因子版本。因子起点未知与已覆盖应有不同的输出。

### S3 · P1 · 两条旧库升级路径可能遗落已提交行或删除既有目标库

**WAL 搬迁。** 生产连接开启 WAL。由旧 `store/sqlite`、`shared` 落点迁至当前布局时，对若干 SQLite 库使用只移动主文件的 `DataLayout.migrateFile`。在临时真实 SQLite 库中，将第一行做 checkpoint，提交第二行后结束写入进程以保留 WAL。复制整套文件作对照，重开可读两行。直接调用编译后的原迁移方法返回 true，新路径仅一行，旧路径仍有 WAL。这里没有并发写者。触发条件是旧路径存在、新路径不存在且旧 WAL 尚有已提交内容。正常干净关闭并完成 checkpoint 的库不呈现此反例。项目导出数据包时已有用 `VACUUM INTO` 生成一致副本的实现。 [AgentApp L192–206](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/AgentApp.java#L192-L206) · [DataLayout L638–655](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-kernel/src/main/java/com/jujin/harness/kernel/DataLayout.java#L638-L655) · [DataPackService L84–95](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/ops/DataPackService.java#L84-L95)

**拆库失败清理。** 旧 `harness.db` 存在，而 `market.db`、`registry.db` 任一不存在即尝试拆库。异常分支删除两个目的库及二者的 WAL/SHM。临时样本预置含独立数据的 `market.db` 和旧 `harness.db`，留空 `registry.db`。在缺少 JDBC 驱动的隔离类路径调用原 `needed/run`，得到 `needed=true`。进入异常回收后旧库保留，但本次运行前已经存在的 `market.db` 消失。该测试专门注入初始化失败，证明回收范围。触发频率未知。 [AgentApp L28–38](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/AgentApp.java#L28-L38) · [DatabaseSplitMigration L40–58](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/migration/DatabaseSplitMigration.java#L40-L58) · [DatabaseSplitMigration L61–75](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/migration/DatabaseSplitMigration.java#L61-L75)

**修复与验收。** 使用迁移独占窗口，在临时目的地生成 SQLite 一致快照，校验关键记录或内容摘要后发布，成功后才归档源文件。所有回滚动作只清理由本次迁移创建的文件。回归夹具包括已 checkpoint、仍有 WAL、一个目的库预先存在和中途失败重试。对照每行、源备份和已有目的库的摘要，验证可以重复运行且不会误删他库。

### S4 · P2 · 全文检索会把同日同股的相反研究意见合为一项

**证据。** 逐股 JSONL 能保留不同风格、指纹及编排的记录。全文表存有风格，但搜索结果对 MATCH 和 LIKE 都仅按“证券代码＋日期”去重。使用原 FTS5 DDL、入库和 MATCH SQL，为同一证券和日期分别写入 `value / BUY`、`momentum / SELL` 两条记录，正文都包含 CASHFLOW。实测 FTS 返回两行，按生产合并键只有一个不同键。先进入合并表的一行被保留，同日数据的排序没有稳定的修订先后规则。由此可知搜索入口可能漏掉另一条决策，原始账本仍可保留两条。 [JsonlDiagnosisStore L111–135](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/store/JsonlDiagnosisStore.java#L111-L135) · [JsonlDiagnosisStore L273–293](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/store/JsonlDiagnosisStore.java#L273-L293) · [DiagnosisSearchIndex L50–74](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/store/DiagnosisSearchIndex.java#L50-L74) · [DiagnosisSearchIndex L90–111](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/store/DiagnosisSearchIndex.java#L90-L111) · [SearchHandlers L17–31](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/ops/handler/SearchHandlers.java#L17-L31)

**检索数量边界。** 令关键词只出现在风格字段，最新两行是同股同日 X，较早一行是 Y。MATCH 先取两行，再合并，最终只显示 X。将上限改为三行才可见 Y。若正文也含关键词，LIKE 可以补回 Y。是否少返回另一只股票，取决于关键词命中哪些字段及合并前的截断位置。[DiagnosisSearchIndex L90–124](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/store/DiagnosisSearchIndex.java#L90-L124)

**修复与验收。** 为一条决策修订分配稳定标识并传给全文索引。两种检索算法命中同一修订时合并，两个真实修订分别列出。如产品需要“每股每日一条”，在结果中给出修订数、确切排序和展开入口。测试同日相反风格、同风格更正、相同修订同时命中 MATCH/LIKE，并在由 JSONL 重建后重复核对。

### S5 · P1 · 同秒完成的两个回测可共用一个完整结果文件

**证据。** 实验库按运行 ID 保存摘要与 `result_file`，但写入器只将精确到秒的时间戳作为文件名。固定时钟在同一秒，把标记 A、B 的两个受控结果依次交给原 `BacktestResultWriter.persist`。两次返回同一路径。再通过 A 的路径读取时已是 B。日志中仍有两行。这一条件无需线程竞争，多策略入口也会逐个调用同一写入器。执行的是生产写入器，时钟、结果对象和 JSON 适配为固定输入。实验表写入关系另由调用链确认。 [BacktestResultWriter L18–39](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/report/BacktestResultWriter.java#L18-L39) · [BacktestResultWriter L41–55](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/report/BacktestResultWriter.java#L41-L55) · [BacktestRunService L272–294](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/backtest/BacktestRunService.java#L272-L294) · [BacktestRunRepository L62–80](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/BacktestRunRepository.java#L62-L80) · [MultiBacktestService L132–152](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/backtest/MultiBacktestService.java#L132-L152)

运行 ID 在实验库中仍各自保有摘要，当前进程也会优先按 ID 返回内存结果。重启或淘汰后，数据库恢复的作业对象不回填完整 JSON，此时引用同一文件的两条历史记录无法分别核对交易明细。[BacktestRunService L338–356](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/backtest/BacktestRunService.java#L338-L356) · [BacktestRunRepository L63–86](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/BacktestRunRepository.java#L63-L86)

**修复与验收。** 使用运行 ID 命名完整结果，子策略使用各自的子运行 ID。以临时文件写完后发布，成功后再绑定摘要、文件、内容哈希，保留已过期或已归档状态。固定同一时钟顺序执行和并发执行两个不同策略，从历史记录回读各自的交易清单和摘要。至少一个结果和参数不同，方能识别指针误绑。

## 回测引擎

回测入口把策略、基准、起止日、初始现金和预热天数交给引擎。普通交易日依次完成昨收信号的次开成交、收盘估值、生成下一日指令和日终快照。当前实现已将执行价与净值切到原始价，预热期会丢弃订单，无开盘价时也会过滤成交。以下样本验证的是这个版本。复验直接编译生产引擎、管道、组合、默认 Broker、回撤守护、逐日记录和返回对象，使用内存日行情、工作日日历、顺序事件总线与空日志。为隔离价格和数量，除特别注明外均将费率设为零，各样本不依赖线上行情。[BacktestRunService L154–180](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/backtest/BacktestRunService.java#L154-L180) [BacktestPipeline L92–151](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestPipeline.java#L92-L151) [KLineMarketDataAccess L128–149](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/KLineMarketDataAccess.java#L128-L149)

### B1 · P1 · 原始价估值缺少持有期公司行动入账

当前开盘和收盘都取原始价格。仓库已有包含除权日、每股派息、送转比例及配股信息的事件表，但回测行情接口没有把持有期权益事件交给组合，日终只重标当前价格。已有公司行动的调整系数计算不能替代账户增加股数、应收股息或持续重算每股成本。[CorporateEventStore L59–69](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/CorporateEventStore.java#L59-L69) [MarketDataAccess L15–46](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/execution/MarketDataAccess.java#L15-L46) [KLineMarketDataAccess L134–147](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/KLineMarketDataAccess.java#L134-L147) [KLineMarketDataAccess L170–179](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/KLineMarketDataAccess.java#L170-L179) [BacktestPortfolio L257–274](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L257-L274) [BacktestPipeline L110–151](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestPipeline.java#L110-L151)

**回放。** 初始现金 10,000 元，以每股 10 元成交 1,000 股。将次日价格设为原价的一半，用已知每股送 1 股且无其他价格变化的情景作经济价值对照，下一日原始价为 5 元。实际期末仍为 1,000 股，净值从 10,000 降至 5,000 元。原价持续 10 元的对照净值是 10,000 元。回放给了生产管道固定原始行情，未模拟真实现金发放或外部事件采集。**验收。** 按证券、事件及权益归属日期应用公司行动，保留处理标识。有权益资格且事件为每股送一股时，应得到 2,000 股 × 5 元。给出相同的原始价格序列但没有送股事件时，仍应是 1,000 股 × 5 元。另测现金分红应收与到账、同一事件重复处理，以及除权后才建仓。对缺少历史事件的回测披露覆盖情况。此前已修复的历史开盘价口径应保留。

### B2 · P1 · 风控提前终止会得到完整区间的结果标签与年化

在受审的管道入口，传入事件总线时会挂载 50% 回撤守护，超过阈值后引擎提前跳出。日记录的最后日期可以读出实际观测终点，但顶层结果缺少独立的终止日期、原因和完成比例，年化却继续用请求起止日，短区间分母还有 0.1 年下限。异步作业仍以 `completed` 落库。标定器会把带指标的单元格当作成功。定时回测入口传空总线，同样的守护不会触发。[BacktestPipeline L73–82](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestPipeline.java#L73-L82) [DrawdownGuard L20–28](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/guard/DrawdownGuard.java#L20-L28) [BacktestEngine L75–101](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestEngine.java#L75-L101) [BacktestEngine L152–165](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestEngine.java#L152-L165) [BacktestResult L59–67](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestResult.java#L59-L67) [BacktestRunService L277–293](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/backtest/BacktestRunService.java#L277-L293) [ParameterCalibrationService L185–196](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/backtest/ParameterCalibrationService.java#L185-L196) [SchedulerModule L775–792](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/scheduler/SchedulerModule.java#L775-L792)

**回放。** 2025-03-03 产生信号、次日买入，随后每个工作日价格下跌约 9%、按分取整。两次初始现金都是 10,000 元，都在 03-14 停止，期末市值 4,700 元、持仓仍为 1,000 股、期间收益均为 −53%。仅把请求截止日从 2025-03-31 改到 2026-03-02，报告年化从 −99.95% 变为 −53.10%。相同三月样本关掉事件总线后确实走到 03-31。**验收。** 各入口显式选择并记录停止策略，输出请求区间、实际观察区间、终止原因、停止时持仓及其后处理假设。截断样本禁止与全期样本直接排名。比较上述两次运行，实际观察期相同的指标应一致。若产品选择把现金化延伸到期末，则必须有实际平仓和之后的日记录。

### B3 · P1 · 成交日流水可以写出前一天的信号价

买入按开盘成交价算股数、现金与成本，已执行列表却保存原 `Enter`。日记录从当日持仓取数量、从原指令取价格。退出指令序列化只留方向、代码和原因。加减仓流水也没有成交股数与成交价。日总费用存在，但单笔交易难以独立对账。[BacktestPortfolio L307–336](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L307-L336) [BacktestPipeline L110–133](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestPipeline.java#L110-L133) [DailyRecord L32–48](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/DailyRecord.java#L32-L48) [DailyRecord L52–79](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/DailyRecord.java#L52-L79)

**回放。** 前收信号价 10 元，次开 10.50 元，实际买入 100 股。零费率下现金 10,000→8,950 元，持仓均价 10.50。同一天 `orders[0]` 返回 `shares=100, price=10.0`。按流水复算的现金差 50 元。保持信号价不变，次开 10 元时余额 9,000 元、成本 10 元；次开 11 元触及该样本主板涨停时无持仓、余额 10,000 元。恢复默认买入费用，次开 10.50 元的成交费用为 1.3125 元，余额 8,948.6875 元，流水仍记 10 元。日记录的 fees 是金额，JSON 的 fees 是除以初始资金后舍入的 0.00013。**验收。** 每笔真正成交单独保留信号日期、成交时间、方向、实际数量、价格和成本，同原指令关联。按流水重建逐日现金和持仓，覆盖跳空、部分成交/取整、拒单与当日多笔订单。

### B4 · P1 · 减仓申请和持仓重建改变策略状态

跟踪止盈减半在生成指令时就把证券代码记为“已减”。缺开盘价时次日管道丢弃该单。完整清仓又只移除持仓，未清掉这项标记。另一路径中，按手加仓已会继承历史加仓次数，但部分减仓会创建一个新持仓，只恢复已减股数。原加仓次数随之归零。[BacktestPortfolio L215–236](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L215-L236) [BacktestPipeline L118–131](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestPipeline.java#L118-L131) [BacktestPortfolio L352–364](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L352-L364) [BacktestPortfolio L404–427](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L404-L427) [BacktestPortfolio L489–509](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L489-L509) [Position L47–64](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/execution/Position.java#L47-L64)

**回放。** 完整生产管道里，200 股持仓从峰值 14 元分两日收至 13.30、12.50 元，触发回撤减半，两日都未触及主板跌停。3 月 14 日有 12.45 元开盘的分支，到 3 月 17 日余 100 股；只去掉 14 日开盘、保留收盘，17 日恢复同价开盘的分支仍有 200 股。单独调用持仓风控方法还观察到，清仓后同代码重新建仓，原有减半标记仍抑制新周期的指令。另取一笔从 200 加到 300 股的仓位，再减出 100 股，加仓次数从 1 变为 0。**验收。** 跟踪减仓的状态区分待执行和已成交，并以一次持仓周期为范围。断言缺价后重新触发、部分成交、完全退出后重开，以及加仓上限在减仓后继续有效。

### B5 · P2 · 配置的现金缓冲没有在执行处约束买单

插件给出现金缓冲比例，普通回测和标定都传入组合构造器。组合保存该字段，却在入场时只检查交易金额与费用是否超过全部可用现金。价值插件默认 15%，成长插件默认 5%。策略上游的仓位计算、个股上限及整手约束可能恰好保留足够现金。执行层未能保证这一约定。[BacktestRunService L181–197](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/backtest/BacktestRunService.java#L181-L197) [ParameterCalibrationService L230–240](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/backtest/ParameterCalibrationService.java#L230-L240) [BacktestPortfolio L79–85](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L79-L85) [BacktestPortfolio L105–116](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L105-L116) [BacktestPortfolio L320–332](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L320-L332) [ValueTradeParams L54–61](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/value/ValueTradeParams.java#L54-L61) [GarpTradeParams L18–24](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/garp/GarpTradeParams.java#L18-L24)

**回放。** 初始现金 10,000 元，采用价值插件声明的单票上限 20%、现金缓冲 15%，费用为零。给组合发出五只股票各以 18 元买一手的确定指令，每只拟占 18%，全部成交后现金只剩 1,000 元、占 10%。将缓冲改成 0% 的对照得到完全相同的五笔成交和余额。这是执行层样本，未声称价值策略会在某个交易日产生这组信号。**验收。** 明确缓冲按什么时点的净值计算，以及止损、回补是否例外。测试 0%、20% 对照、同日两笔竞争现金、开盘跳空与手续费压线，从已成交现金余额断言。

### B6 · P2 · 稀疏指数历史的前收可用性受未来行数影响，同日还有重复宽区间读取

在新交易日、非预热、相关缓存刚开始该日的正常路径中，快照计算基准日收益时取两次指数区间，技术择时再载入一次，管道计算绩效基准又取两次。适配器的单次收盘查询从指数库读取目标日前 400 天至后 10 天，查询按日排序并将每行转换成 bar。相同指数时多个窗口高度重叠。另有一个按日期保留整份快照的缓存，每日预填至多 1,000 只的价格和停牌标记，直到下一次运行开始才清空。SQL 的排序和行转换以及快照缓存生命周期按源码核对。下述样本计数发生在存储方法边界，实际数据库耗时和峰值内存有待量测。[KLineMarketDataAccess L40–49](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/KLineMarketDataAccess.java#L40-L49) [KLineMarketDataAccess L81–108](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/KLineMarketDataAccess.java#L81-L108) [KLineMarketDataAccess L111–125](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/KLineMarketDataAccess.java#L111-L125) [KLineMarketDataAccess L212–232](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/KLineMarketDataAccess.java#L212-L232) [KLineMarketDataAccess L417–430](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/KLineMarketDataAccess.java#L417-L430) [BacktestPipeline L149–151](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestPipeline.java#L149-L151) [BacktestPipeline L224–232](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestPipeline.java#L224-L232) [IndexKLineStore L80–97](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/IndexKLineStore.java#L80-L97)

**新增运行对照。** 周一（2025-03-10）单日回测，指数只有上周五 100 与本周一 110 两行。生产管道查询前一自然日的可用前收，适配器向前查找的天数同时受整个查询窗口行数限制，未找到周五，回测抛出缺基准异常。仅在周二追加一行 110，周一就能通过，基准净值为 1.10。未来行的数量改变了过去价格是否可见；实际使用的前收仍是周五的 100。再移除周五记录，仅保留周一与周二，周一回测仍因缺前收失败。三组在存储适配边界各计得 5 次范围读取。回放运行的是交易日管道，使用受控内存存储，没有测 SQL 延迟或各服务的请求预检。[KLineMarketDataAccess L212–232](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/KLineMarketDataAccess.java#L212-L232) · [BacktestPipeline L224–233](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestPipeline.java#L224-L233) · [BacktestEngine L85–90](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestEngine.java#L85-L90)

**验收。** 冻结周一及之前的记录，无论追加多少未来行，周日向前查得的前收应为 100，周一基准净值应为 1.10；删除所有过去报价时保留缺基准行为。按指数 ID 和数据版本预读一个有界窗口，提供“当日有效值／向前最近有效值”两类查询。区分用于择时和用于绩效的指数。默认快照适配器用中证 500，而价值、成长及两版艾古插件报告的比较基准是中证 800。这可以是合理的设计，应在输出中让研究者知道各自作用。先在 250 日固定样本记录 SQL 次数、返回行数和峰值堆占用，再比较优化前后逐日信号、成交、基准收益和缺行情标记。[IndexCode L23–44](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/IndexCode.java#L23-L44) [KLineMarketDataAccess L52–67](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/KLineMarketDataAccess.java#L52-L67) [ValuePlugin L40–45](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/value/ValuePlugin.java#L40-L45) [GarpPlugin L39–44](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/garp/GarpPlugin.java#L39-L44) [AiguPlugin L49–54](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/aigu/AiguPlugin.java#L49-L54) [Aigu2Plugin L45–50](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/aigu2/Aigu2Plugin.java#L45-L50)

## 五个策略实际使用哪些因子

生产注册五个插件，共享 33 个因子和四套综合分。表内为 JVM 默认参数、因子全部可用时，各组占该策略**绝对权重总和**的比例。综合分以 50 为中心，带符号的权重决定加减方向，分母只累计存在的因子。下表描述预筛的设计暴露，真实持仓还受候选池、信号、时机与仓位限制。 [BuiltinStrategyModule L15–22](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BuiltinStrategyModule.java#L15-L22) · [Factor L11–71](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/Factor.java#L11-L71) · [ScoringProfile L14–52](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/ScoringProfile.java#L14-L52) · [ScoringProfile L92–125](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/ScoringProfile.java#L92-L125) · [ScoringProfile L129–164](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/ScoringProfile.java#L129-L164) · [ScoringProfile L168–202](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/ScoringProfile.java#L168-L202) · [ScoringProfile L205–236](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/ScoringProfile.java#L205-L236) · [StockFactors L38–60](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/StockFactors.java#L38-L60)

| 插件 | 非零因子数 / 绝对权重和 | 估值与分红 | 财务、成长与规模 | 量价与相对强弱 | 艾古形态与筹码 | 消息、资金与板块热度 | 分数下游 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- |
| value | 30 / 1.31 | 19.1% | 56.5% | 7.6% | 12.2% | 4.6% | 回测应用价值类别门和同行调整，选股还看价值分、基本面等条件。[GateRules L137–164](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/GateRules.java#L137-L164) · [ValueStrategy L540–555](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/value/ValueStrategy.java#L540-L555) |
| momentum | 26 / 0.85 | 5.9% | 29.4% | 47.1% | 0% | 17.6% | 市况与再入场条件、持仓上限等先约束，再取达到动量入场门槛的候选。[MomentumStrategy L182–205](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/momentum/MomentumStrategy.java#L182-L205) |
| garp | 28 / 1.60 | 11.3% | 58.8% | 10.0% | 14.4% | 5.6% | 按 GARP 分比较入场门槛，另检查持仓、行业集中和价格。[GarpStrategy L119–146](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/garp/GarpStrategy.java#L119-L146) |
| aigu | 19 / 1.12 | 0% | 12.5% | 26.8% | 54.5% | 6.3% | 排名提供候选。形态触发、否决、置信度及入场时机再筛选。[AiguPolicy L54–86](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/aigu/AiguPolicy.java#L54-L86) · [AiguEngine L373–406](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/aigu/AiguEngine.java#L373-L406) |
| aigu2 | 19 / 1.12 | 0% | 12.5% | 26.8% | 54.5% | 6.3% | 沿用 AIGU 预筛分，策略单独控制规则、市场广度和最终入场。[AiguPolicy L89–112](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/aigu/AiguPolicy.java#L89-L112) · [AiguEngine L424–444](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/aigu/AiguEngine.java#L424-L444) |

分组可复算。估值含 PE、PB、PS 和 DIVIDEND。量价含 MOMENTUM、PRICE52W、VOLUME、VOL_PRICE_DIV 和 MOMENTUM_LEADERSHIP。形态含 REVERSAL、ACCUMULATION、ROADMAP、COUNTER_STRIKE、SUPPLY_EXHAUST、CHIP_PROFIT 和 OVERHEAD_PRESSURE。消息组含 SENTIMENT、FLOW 和 SECTOR_HEAT。其余 14 项归财务组，包括以个股营收增速代理的 SECTOR_EARNINGS。绝对权重不表示统计独立贡献。

**固定截面分布。** 生成 25 只合成股票，令 ROE、EPS_GROWTH、REV_GROWTH 取同一强度，另令 MOMENTUM、VOLUME、PRICE52W 取同一强度。两组各取 0、25、50、75、100，遍历全部 25 种组合，其余 27 因子均为 50。逐只调用原 `ScoringProfile.score`，排序后取第 1、7、13、19、25 个值。四套预筛的中位数同为 50，也与此网格对称、其余因子全部居中有关。由于形态因子在这个试验里固定，AIGU 两变体的预筛分区间较窄。实际市场分布仍需逐日面板测量。

| 分数 | 最低 | 25% | 中位数 | 75% | 最高 |
| --- | ---: | ---: | ---: | ---: | ---: |
| VALUE | 35.50 | 42.75 | 50.00 | 57.25 | 64.50 |
| MOMENTUM | 28.82 | 39.41 | 50.00 | 60.59 | 71.18 |
| GARP | 30.94 | 40.94 | 50.00 | 59.06 | 69.06 |
| AIGU / AIGU2 预筛 | 40.63 | 45.31 | 50.00 | 54.69 | 59.38 |

### F1 · P1 · 价值类别门会因为披露周期变化而翻转

市销率分母取最近一份报告的营收，每股分红代理取该期 EPS 的 30%。年度报告与一季度报告都可进入这两条公式。默认价值类别门要求 PS 强度不高于 65、分红强度至少 20。构造股价 40 元、1 亿股、每季营收 10 亿元、每季净利 1 亿元、每季 EPS 1 元的稳定公司。保持市价、股本、BPS 40 和 ROE 20% 等控制输入，依次给原基本面方法和原类别门年报、下一年一季报。取年报时 PS 强度 **14.89**、分红强度 **60**，类别门通过。取一季报时变为 **78.72** 和 **15**，类别门拒绝。这里实测的是两个原方法，未模拟完整选股与成交。当季净利和营收稳定，也会出现报告期切换导致的估值与分红强度跳变。 [FactorEngine L304–325](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L304-L325) · [FactorEngine L501–520](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L501-L520) · [GateRules L137–164](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/GateRules.java#L137-L164) · [BatchFactorPipeline L441–452](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L441-L452)

单独改变每项时，PS 强度调至 78.72、或分红强度调至 15，均足以令其余各项合格的样本被拒。便宜度、PS 上限、分红下限及 ROE 下限分别恰为 60、65、20、15 时可通过。缺 PS 或缺 ROE 时跳过对应检查，缺分红或同时缺 PE、PB 的样本被拒。该结果说明必须分开统计“指标越界”和“指标缺失”两个原因。[GateRules L137–164](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/GateRules.java#L137-L164)

验收时固定价格与经营轨迹，轮换四个报告期，用可获得的滚动十二月收入计算 PS。历史分红优先使用同口径实际派息。保留代理时明确名称、估算基数和年度窗口。四次披露的可比经营规模及年分配假设相同，门槛不应只因季度编号切换而跨线。

### F2 · P1 · 同行估值调整可以颠倒价值综合分

VALUE 回测按首个概念标签分组，取各组**综合分**中位数，用高于中位数的比例惩罚高分股票，调整结果同步写回价值分。同一组五只股票原始分为 `[40,40,40,75,90]`，原归一方法输出 `[40,40,40,47.8125,40.5]`。原 90 分跌到原 75 分后面。不给标签，两只分别保持 90 与 75。输入只有总分和标签，即使优势来自盈利质量，相对高分也会触发同一惩罚。批量回测随后按调整分降序选股。 [IndustryScoreNormalizer L31–72](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/IndustryScoreNormalizer.java#L31-L72) · [BatchFactorPipeline L446–462](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L446-L462) · [StockScore L83–95](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/StockScore.java#L83-L95)

**固定估值的排序试验。** 五只股票都具有全部 33 个因子，PE、PB、PS 和分红强度相同，均通过默认价值类别门。三只股票财务组取较低强度，另两只依次提高财务组的有利强度。无概念标签时这两只原分依次为 70.3817、81.6794；给五只股票相同首标签，调整后变成 42.9726、37.2256。原排名第一者退至第二。按原函数，正中位数 m 下，原分 x 高于 1.15m 后的输出是 1.575x − x²/(2m)，x 超过 1.575m 时输出随原分下降。该试验固定估值输入，实际持仓还取决于后续选股规则。

应把要调整的对象写清。若意图是同行估值可比，则用同产业、同日的 PE/PB/PS 原因子分别计算分位，再与质量、成长合成。用同估值、只改善 ROE 与盈利质量的两只股票检验排序单调。并覆盖无行业标签、小组样本及标签顺序变化。不同的投资假设可使用显式的集中度或拥挤惩罚，并保存独立分项。

### F3 · P1 · 成长因子在缺上一年同期时把跨年累计变化当作一年同比

成长方法匹配报告期月日，年份条件仅要求与当前年份不同。用原成长方法，给 2025Q1 的 EPS 和营收数值 121、2024Q1 的对应值 100，得到两因子强度各 **42**（+21% 映射到 0–100）。当缺 2024Q1，将比较期换成 2023Q1 的 100，仍得到 **42**。两年总增长 21% 对应的复合年增长率是 10%，2025Q1 的一年同比则未知。EPS_GROWTH 在 GARP 原始权重为 0.20，REV_GROWTH 为 0.10，缺报会实际改变分数输入。 [FactorEngine L433–460](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L433-L460) · [FactorEngine L518–520](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L518-L520) · [ScoringProfile L168–183](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/ScoringProfile.java#L168-L183)

按确切的上年同报告期匹配。缺值时保留缺失原因与覆盖率。需要复合增长率时另列时间长度。验收覆盖连续两年、断一年、多个更正版本，以及上一期非正基数，核对各因子的实际对比期与数值。

### F4 · P2 · 动量的板块领先因子混合两个时间窗口

个股收益用最近 20 根收盘价首尾，板块使用截至当日最近一份快照内匹配概念的最高**单日**涨跌幅。两者相减后以 ±15% 映射为强度。构造个股和唯一板块走完全相同的价格路径：首日 100、随后涨至 110、最后一个交易日持平。取价与瞬时因子原方法给出强度 **83.33**。把这 10% 涨幅全部移到最后一天、两者仍同路径时得到 **50.00**。两个时段的同窗超额都为零。这个组件试验按生产协议给板块快照日涨幅。MOMENTUM 的名义权重为 0.04，仅此项在全因子可用时可使前一案例多约 1.57 个综合分。 [FactorEngine L197–223](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L197-L223) · [FactorEngine L609–614](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L609-L614) · [SectorHeatService L70–107](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/SectorHeatService.java#L70-L107) · [SectorHeatService L216–231](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/SectorHeatService.java#L216-L231) · [SectorHeatService L292–315](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/SectorHeatService.java#L292-L315) · [ScoringProfile L142–151](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/ScoringProfile.java#L142-L151)

归属还有独立的时点条件。板块快照会按 asOf 截止，但标签富化文件按股票代码覆盖，历史取标签的方法只接收代码。历史上的股票若从甲板块换到乙板块，更新标签后重开进程，有机会以乙板块解释变更前的行情。这是读写调用链推断。 [StockInfoEnricher L239–272](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/service/StockInfoEnricher.java#L239-L272) · [SectorHeatService L246–281](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/SectorHeatService.java#L246-L281)

以个股和行业共同的起止交易日计算累计收益，按当时有效的分类关系取行业并记录有效日数。没有足够板块行情时报告缺项。测试多标签、停牌与跨日缺档，始终同路径的个股与所属板块应得到中性领先分。

### F5 · P1 · GARP 批量与串行回退的财务门不同，诊股榜还会平滑分数

批量诊股榜生成时为同一股票维护进程内的动量 EMA。键只有股票代码，每次为通过预筛的股票生成四个风格分时会更新。正式批量服务又依次运行 value、momentum、garp、aigu。读取已落盘的榜单不会触发这次计算。生产 EMA 代码片段以旧分 20 启动，三次收到完全相同的原始分 80，内部输出 **44、58.4、67.04**，第三个数对外按一位小数显示为 67.0。空缓存对该原始分首次输出 80。[BatchDiagnosisService L115–137](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/diagnosis/BatchDiagnosisService.java#L115-L137) · [BatchScoreEngine L182–208](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchScoreEngine.java#L182-L208) · [BatchScoreEngine L231–236](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchScoreEngine.java#L231-L236)历史回测的 `StockScore.fromFactors` 直接用原始加权分。实时 VALUE 只走财务质量门。批量回测还做价值类别门、同行调整。实时批量仅为 VALUE 剔除北交所，批量回测也为 AIGU 预筛剔除。批量诊股榜按四个策略 ID 生成，仅写一份 aigu 榜。AIGU2 在回测中与 AIGU 共享预筛，后续规则和配置可不同。[BatchDiagnosisService L146–167](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/diagnosis/BatchDiagnosisService.java#L146-L167) 由此，同日两个入口即使基础因子相同，也可能在入池或排名阶段产生不同结果。 [BatchDiagnosisService L146–155](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/diagnosis/BatchDiagnosisService.java#L146-L155) · [BatchScoreEngine L90–112](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchScoreEngine.java#L90-L112) · [BatchScoreEngine L182–202](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchScoreEngine.java#L182-L202) · [BatchScoreEngine L211–218](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchScoreEngine.java#L211-L218) · [BatchFactorPipeline L429–462](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L429-L462) · [StockScore L80–95](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/StockScore.java#L80-L95)

**同一 GARP 回测的两条候选路径。** 批量评分把 GARP 与 VALUE 送入同一财务质量门。串行回退调用策略本身的 gatesPass，当前 GarpStrategy 继承默认放行。无财报这一输入在批量质量门被拒，在串行的该项检查放行；后者仍须通过身份、流动性、最低因子数等筛选。缓存未命中且批量管道不可用，或批量覆盖数低于 400 时会走回退（覆盖数取结果数与通过财务质量门及最低因子数后、价值类别门之前的可用计数中的较大者）。两路会把排名存到同一策略、权重指纹、数据修订和日期的缓存键。门禁和分支均可核对，最终入榜、买入及实际影响频率尚未在真实市场回放。[GarpStrategy L26–53](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/garp/GarpStrategy.java#L26-L53) · [TradingStrategy L73–79](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/policy/TradingStrategy.java#L73-L79) · [GateRules L26–38](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/GateRules.java#L26-L38) · [BatchFactorPipeline L429–449](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L429-L449) · [BatchFactorPipeline L553–563](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L553-L563) · [ScoringSignalProvider L391–415](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/ScoringSignalProvider.java#L391-L415) · [ScoringSignalProvider L424–475](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/ScoringSignalProvider.java#L424-L475) · [ScoringSignalProvider L503–506](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/ScoringSignalProvider.java#L503-L506)

若实时榜用于复现策略候选，应让两端共用资格、调整和评分过程。保留用于浏览的平滑信号时，另列原始分和有效日期。以一只跨越阈值的股票和一只北交所股票验收，同一数据版本连续查询、调整策略查询顺序、重启后回放都应有可解释的结果。上述 EMA 试验只针对实时评分路径。

### F6 · P2 · 缺失处理会放大少数因子的权重，重复暴露缺少可见性

全局资格检查按已有因子键个数计数。加权分却按该策略实际存在的非零权重重新归一。原 GARP 打分函数仅收到 EPS_GROWTH=100、CHIP_PROFIT=50、OVERHEAD_PRESSURE=50 时，`available=3`，只有第一项在 GARP 权重非零，结果 **100**。给同一股票补齐其余 30 项中性 50 后为 **56.25**。这是在分数层构造的稀疏输入，完整回测还有股票池和财务门禁。上例唯一有权重的 EPS_GROWTH 仅占名义权重 0.20/1.60，即 12.5%。另取该策略权重均为零的 CHIP_PROFIT、OVERHEAD_PRESSURE、REVERSAL，仍有 available=3，输出 50。记录总键数、有效权重比例和零分母回退状态，可区分这两种输入。另一个覆盖差异来自无新闻时写入 SENTIMENT=50，资金流无数据则通常不写入 FLOW。两者让分子为零，对可用权重分母、可用项数的影响不同。 [StockFactors L21–33](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/StockFactors.java#L21-L33) · [StockFactors L44–60](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/StockFactors.java#L44-L60) · [BatchFactorPipeline L441–449](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L441-L449) · [FactorEngine L197–205](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L197-L205) · [FactorEngine L393–410](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L393-L410) · [ScoreUtils L55–60](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/ScoreUtils.java#L55-L60)

GARP 同时给个股营收同比 REV_GROWTH 和以个股 revenueYoy 为代理的 SECTOR_EARNINGS 配置 0.10、0.08，后者不能用作行业独立证据。TRUE_PROFIT 取 CASH_QUALITY 与 ROE 的较小值，三者又各自参与若干策略打分。这些交互是否有效，需要按日观察覆盖率、秩相关及移除整组后的样本外变化。单纯把权重相加不足以推算收益。 [FactorEngine L185–188](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L185-L188) · [FactorEngine L370–385](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L370-L385) · [ScoringProfile L168–202](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/ScoringProfile.java#L168-L202)

为每只股票记录该策略可用绝对权重占比、缺项原因和逐项贡献。按策略、交易日公布分数分位、0/50/100 占比、门槛前后样本数、Top-N 边界同分数量。对缺因子与真实中性给不同标记，统一密度相同情况下的同分次序。对真实截面按行业、规模、上市时长和市场状态分别汇总，量化何时单只股票的最高分由一项或一个经济维度主导。

## 因子研究样本与组合验证

三个研究脚本把每日横截面的因子强度与未来收益对应，独立于五个策略插件。这里的排名 IC 指同一交易日股票因子排名与后续收益排名的相关系数。IC 回答的是“谁在截面上排得更靠前”。要把它解释为可交易的收益，还要固定入选名单、建仓时间、资金分配和退市或缺价规则。仓库已有研究记录，使用的是 2022–2024 年的窗口，并另列 2025 年的组合结果。本次只引用其样本说明，未重演其中的市场收益。[factor-alpha-research.md L9–22](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/docs/factor-alpha-research.md#L9-L22) · [factor-alpha-research.md L61–75](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/docs/factor-alpha-research.md#L61-L75)

### R1 · P1 · 因子 IC 和用于建仓的股票池不同，短周期还受远期行情完整性筛选

面板为每只股票保存 ST、北交所、流动性和门禁标志。组合研究在读取时过滤前三项。原始 IC 和中性化 IC 只检查行情与因子值。既有研究记录写有“剔除 ST/BSE/非流动”，复跑原 IC 入口需要另行证明输入面板已预过滤。原始 IC 又要求标为五、十、二十日的三个未来标签同时存在，只要二十日终点缺价，五日和十日样本也被丢弃。行情日期与信号日期共用上界，样本尾端尤易触发。命令先剔除开收价或复权因子不可用的 bar，再按每只股票自己的数组下标取价。信号行是 i，入场是 i＋1 的开盘，标为 h 的退出价是 i＋1＋h 的收盘。遇到停牌或复权因子缺档，股票之间标为同一周期的终点可以落在不同日期。[BatchFactorPipeline L384–397](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L384-L397) · [FactorPanelStore L324–339](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorPanelStore.java#L324-L339) · [factor_ic_study.py L99–142](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_ic_study.py#L99-L142) · [factor_neutral_ic.py L69–97](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_neutral_ic.py#L69-L97) · [factor_portfolio_study.py L30–46](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_portfolio_study.py#L30-L46)

**命令实测。** 为容纳小样本，原始与中性化 IC 命令均设 `--min-n 3`，生产默认 100。中性化的组内最低样本数仍为 20。同一天放入 40 只股票，20 只标 ST，两组内部的因子排序都与收益相反，但组间均值差异较大。原 IC 命令的 20 日相关为 **+0.500938**。只把输入换成 20 只合资格股票，得到 **−1.000000**。保持完整面板、将行情尾端缩到 12 个交易日，输出连已有观测的五日 IC 都没有。另以 200 股单日截面运行原 IC 命令，保留默认最小样本数 100。全体 200 股的 IC20 为 **+0.500038**，同一面板筛选出的 100 只合资格股票为 **−1.000000**。两次有效日期均为 1，足以检验掩码对截面排序相关的作用，无法估计长期平均 IC 或 ICIR。[factor_ic_study.py L27–47](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_ic_study.py#L27-L47) · [factor_ic_study.py L151–176](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_ic_study.py#L151-L176) 修复应让每种研究口径注明股票池、逐级剔除数、每个未来周期的有效样本数和终点日。目前输出的 coverage 是保留日期上的平均有效股票只数，无法代替“有效只数／当日可选只数”的比例。验收时将三种窗口独立断言，并保留一套包含停牌、退市、缺价的选中样本。

### R2 · P1 · 行业资料为空也能产出“行业中性 IC”，“市值”分组实际取的是账面净资产代理

行业映射来自当前缓存文件，缺失股票统一归入 `?`，达到最小组规模后仍计算组内 IC。40 股样例无任何行业标签时，程序给出“行业中性” **+0.500938**，与原始 IC 相同。给完全相同的行情和因子补回两个行业，各 20 股，组内加权结果为 **−1.000000**。市值分桶则按 `ASSET_SCALE` 排序，生产因子用净利润除 EPS 估股数，再乘每股净资产并压缩为强度。相同股数和每股净资产、股价相差十倍的两家公司可以有相同的该强度。行业文件也没有随日期选择历史版本。[factor_neutral_ic.py L24–57](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_neutral_ic.py#L24-L57) · [factor_neutral_ic.py L104–125](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_neutral_ic.py#L104-L125) · [factor_portfolio_study.py L71–102](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_portfolio_study.py#L71-L102) · [FactorEngine L337–346](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L337-L346)

应将未知行业和未知规模的样本量单列。比较中性化前后 IC 时，另给出在同一批有标签、组规模达标股票上的原始 IC，以免样本构成的变化被归于分组。覆盖不足时输出“无法判定中性化结果”，有行业标签的股票使用当时有效的分类。若继续使用账面净资产，结果和列标题应写明。若研究问题是市值暴露，则使用当日股数与价格构建所选市值口径，并声明总市值或流通市值。上述两组标签、同净资产不同市值、分类发生迁移的三组验收，能分别检查缺失、指标含义与历史时点。

### R3 · P1 · 已选股票未来缺退出价，研究组合会把其权重事后分给其他股票

组合命令先取 top N，再丢掉未来退出价不存在的股票，收益按剩余数量等权。**命令实测**选中两只入场日均有报价的股票，一只毛收益 +10%，另一只 0%，单边费用 0.1%，完整数据时报告 **+4.8%**。只删除平盘股票在建仓之后的行情，原名单与建仓价不变，报告变成 **+9.8%**。这个 Python 研究命令按入选名单计算持有期收益，没有逐笔持仓账本。缺价股票的最终收益未知，现有等权公式却使另一只股票取得 100% 的收益权重。另一个边界是不同股票停牌日不同时，推进组合窗口使用最后遍历到的有效股票的退出日期，基准则按自己的交易日历持有。[factor_portfolio_study.py L197–239](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_portfolio_study.py#L197-L239) · [factor_portfolio_study.py L247–276](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_portfolio_study.py#L247-L276)

**固定两只成分，只交换行顺序。** 两只同分最高的股票均入选，每次已知持有期毛收益均为 10%，单边费用 0.1%。完整日历下，交换首期两行顺序均运行两期、净收益 +20.5604%。只删除其中一只股票入场后的三根行情，1 月 2 日信号的两只股票分别在 1 月 10 日和 15 日满足退出下标，下一张信号面板是 1 月 11 日。遍历时较早退出者排最后，程序纳入这张面板，报告两期 +20.5604%；较晚退出者排最后，报告一期 +9.8%。两种排列的股价、成分、信号日期和费用相同。这证明调仓次数依赖文件行序。计算经济上可实现的收益仍需明确跨期资金占用和退出规则。

验收应固定信号日入选名单和建仓日权重。分别记录无法买入、持有中停牌、退市和研究区间末尾四种状态。无法买入的仓位根据事先约定保留现金或执行替代规则；已建仓而缺少可核对退出价的仓位，分别披露未估值权重和占用资金。相同名单、权重与行情的行序不应改变下次可调仓日或已知收益。

## 跨模块的效率与可复验性

**面板全部命中时仍会预读整份财报。** `ensurePanels` 先调用 `loadAllRows()`，进入日期循环后才检查缓存。每个命中日期还会解压并解析整份面板，仅用于判断是否存在。一次多策略任务先做日期并集预热，逐策略运行又调用各自的预热。在所有面板启用、日期非空且子策略均执行到此处时，K 个策略可产生 1＋K 次全表财报读取。这里数的是代码路径上的调用次数，未测真实机器耗时。将财报加载延迟到第一个真正缺失的日期。在命中检查中读取带修订号和校验值的清单，或复用已经校验的面板对象，从而避免重复解压，同时保留损坏面板的回退。验收全热、单日缺失和坏文件三组的 SQL 次数、解压字节与最终订单序列，全热时财报全表读取应为 0。[BatchFactorPipeline L258–285](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java#L258-L285) · [FundamentalsStore L317–327](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-market/src/main/java/com/jujin/harness/market/store/FundamentalsStore.java#L317-L327) · [FactorPanelStore L264–288](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorPanelStore.java#L264-L288) · [MultiBacktestService L113–142](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/backtest/MultiBacktestService.java#L113-L142) · [BacktestRunService L173–184](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-app/src/main/java/com/jujin/harness/app/backtest/BacktestRunService.java#L173-L184) · [ScoringSignalProvider L342–355](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/ScoringSignalProvider.java#L342-L355)

**研究命令需要记录实际使用的行情库。** Java 以 `appDataDir()` 定位市场库，Python 公共方法 `market_db()` 支持 `HARNESS_APP_DIR`，三个研究命令却直接拼接用户根下的 `data/market.db`。默认开发目录重合。设置独立应用数据目录后，如果旧库仍存在，命令可以顺利跑完且读到另一份数据。旧路径无库时只读打开会失败。固定同一个 200 股面板，构造 A、B 两份数据库，使 B 的收益排序与 A 相反。原始 IC 命令在 A 得 +0.500038；仅把 HARNESS_APP_DIR 指向 B，公共解析器已选中 B，原命令仍给 +0.500038；让用户数据根也选中 B 后，变为 −0.500038。此处只动态运行原始 IC，另外两个研究命令的路径结论来自源码。统一从公共解析器取行情与行业文件，并在研究产物写入实际路径、面板修订和数据时间范围。用两份值相反的市场库验收所有研究命令。[DataLayout L305–316](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-kernel/src/main/java/com/jujin/harness/kernel/DataLayout.java#L305-L316) · [harness_layout.py L81–104](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/harness_layout.py#L81-L104) · [factor_ic_study.py L99–105](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_ic_study.py#L99-L105) · [factor_neutral_ic.py L64–72](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_neutral_ic.py#L64-L72) · [factor_portfolio_study.py L166–180](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/scripts/factor_portfolio_study.py#L166-L180)

**逐日回撤检查可以用常数时间。** 日结已按新净值维护峰值和最大回撤，守护器却为读取该数值调用完整指标快照，逐日重复遍历全部历史收益计算均值、方差和下行方差。D 个交易日的这部分累计遍历量随 D² 增长。可给守护器提供已维护的同精度回撤读数，完整统计留给展示。用 250/500/1,000 日固定序列核对触发日、阈值边界及扫描元素数，再决定是否值得改写完整统计。[DrawdownGuard L19–28](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/guard/DrawdownGuard.java#L19-L28) · [LiveBacktestMetrics L61–97](https://github.com/dzb/free-harness/blob/a81d2e79659a8e5f8402d12ab0432dc80e38e621/free-harness-backtest/src/main/java/com/jujin/harness/backtest/report/LiveBacktestMetrics.java#L61-L97)

## 怎样检验真实因子分布

基线树没有提供可重放的市场 SQLite 库、逐日因子面板或同期行业成分档案。因此本报告能够量化默认权重、计分函数和受控样本中的排名变化。各策略在真实 A 股每日实际持有多少估值、盈利质量或动量暴露，仍需在有对应明细数据的环境计算。为让下一次报告能回答这个问题，建议在现有面板和评分出口生成以下三张可核对的表。

| 产物与主键 | 需要保留的内容 | 能回答的问题 |
| --- | --- | --- |
| 因子横截面，按交易日、面板修订、策略可选池、因子 | 可选、有效、缺失与被门禁剔除的只数。有效值 P05/P25/P50/P75/P95。0、50、100 的占比。重值率。分行业/规模计算时附原始总数与已知分组数。 | “都在 50 附近”来自真实居中、缺失填充，还是归一化把数值压平？ |
| 实际计分与选股，按日期、证券、策略 | 原始值、强度、权重符号、实际有效分母、各因子贡献、调分前后排名、入选或拒绝原因。AIGU 另记候选序位与触发规则。 | 哪个输入让这只股票换位或跨门槛？是否由一个可用因子决定，是否有同源变量重复计分？ |
| 结果与对照，按信号日、未来周期、股票池与权重版本 | 当时可知的行业/规模、每个周期的持仓和价格覆盖、IC 与分层收益、换手与费用、退出失败和未估值权重。全池、可交易池和实际入选池分别输出。 | 截面排序能否转化成可执行的净收益？差异来自策略选择、行业暴露还是缺失样本？ |

同源变量可先算每日截面的秩相关、分组贡献和逐组去除后的前 N 名重合率。不同市场阶段用向前滚动的日期切分，冻结选定的方向与参数。对相邻日期共享未来收益的样本按时间分块评估不确定性。改变权重前，先确认同一输入在单股、批量预热、缓存命中三条路径得到相同的因子和分数。

## 建议的修复顺序

1. **先恢复账本和历史时点的一致性。** 让直查和批量读取共用同一份“截至何时可见”的财报版本。旧库迁移以完整 SQLite 快照为单位。给回测输出分配不可复用的运行标识。公司行动先处理持仓股数和现金，再估值和判风控。验收要求同一输入在版本重放、不同批次和程序重启后仍可对账。
2. **再固定交易与计分的语义。** 记录信号、委托、成交和拒单的各自日期与价格，落盘实际停止原因和观测区间。把候选门禁、缺失字段和有效权重单独记录。用年末转一季报、同业排序、停牌未成交和部分减仓四组输入验收。
3. **最后评估策略收益与速度。** 用相同信号截面同步输出研究与组合样本，计算完整度，再谈 IC、参数与选股收益。用实测的 SQL 次数、解压字节、堆峰值和执行时间分别比较冷启动、全热缓存和局部更正。优化后的订单、资金、净值和因子排名应通过逐日对照。

## 修复验收的判定条件

优先级衡量结论的后果，实施先后还取决于用户正在走哪条路径。旧库升级遇到 S3 时先保护数据；重跑历史策略先验证 S1 和 F5；比较两套策略收益前先验证 B1–B3 和 R1–R3。以下每组都能提供一个触发样本和一个应保持正常的对照。

| 场景 | 必须通过的正反对照 | 验收时记录什么 |
| --- | --- | --- |
| 已有库升级（S3）、历史结果回读（S5） | 干净关闭和留有已提交 WAL 均保留相同行；预置目标库后注入失败，原文件仍可读。固定同秒写两项不同实验，重启后各自回到自己的完整结果 | 关键行及值、源与既有目标文件校验值、每项运行 ID 和成交明细摘要 |
| 财报对历史因子（S1）、历史评分缓存（F5） | 16 个季度及一项异日更正分别从单日冷建、多日冷建和两种建造顺序的缓存命中读取。对同日 GARP 强制批量与串行，固定空财报和质量合格两类输入，再交换首个写缓存的入口 | 唯一报告期、每期公告日和数值、稳定因子值、逐股拒绝原因和候选集合。已有面板及排名缓存需纳入版本切换验证 |
| 经济价值与成交（B1–B4） | 真跌价和等比例送股使用同一套价格；跳空成交与涨停拒单各跑一次；回撤减仓缺开盘后恢复。改变请求结束日但保持同一实际终点，期间与按实跑窗口计算的年化一致 | 股数、权益资格、现金、费用、净值、终止日与原因。只用流水重建账户，再同日记录逐项核对 |
| 类别门与排序（F1、F2、F6） | 恒定经营轨迹逐季披露；固定估值改变财务因子；三项均无权重与仅一项有权重分别评分。若策略刻意惩罚同行高分，须能单独显示惩罚及生效原因 | 被哪一门拒绝、有效名义权重占比、原始分／调整分、Top-N 边界及同分处理 |
| 研究比较（R1–R3） | 在相同可选池独立计算 5/10/20 日标签；只移除行业映射时返回已知覆盖；选中两股后删三根行情，并交换行序。数据库路径实验固定面板，只改变行情来源 | 每期日期与分母、当时已知行业、入场权重、已估值和未估值权重、下次可用现金日、行情库与面板修订 |

## 复验材料

在包含本报告的仓库根目录执行下列命令。它们读取本地源码或在临时目录创建合成输入。Python 因子研究命令需要 Python 3.12 及以上，Java 组件回放需要含编译器的 JDK 21 及以上。复验材料的适用基线见本文开头。

| 入口 | 仓内可直接重跑的范围 | 本基线结果 |
| --- | --- | --- |
| [单季财报 SQL](./audit-evidence/2026-12-06/storage-replay-2026-12-06.py) | S1 单季两版的历史直查与预读 SQL | 五月缺初版，退出 1 |
| [16 季财报面板](./audit-evidence/2026-12-06/storage-panel-replay-2026-12-06.py) | S1 同一组生产 SQL 加 Java historyLines 和实际序列化，比较每季的报告日、披露日和 EPS；可模拟仅更换 SQL | 基线五月少一季；模拟改法九月重复一季，均退出 1 |
| [覆盖与检索 SQL](./audit-evidence/2026-12-06/storage-coverage-search-replay-2026-12-06.py) | S2 生产价格刷新与因子元数据 SQL；S4 生产 FTS5 两路查询及按当前 Java 去重键模拟合并，检查“每股每日一项”视图在截断后是否漏股 | S2、S4 均重现，可分别传入 --case S2 或 --case S4，退出 1 |
| [回测引擎](./audit-evidence/2026-12-06/engine/replay.py) | B1 简化权益情景，B2 停止和年化，B3 成交现金／流水和费用，B4 减半遇缺开盘，B6 稀疏指数对照 | 退出 0，输出含基线异常的观测值 |
| [策略因子](./audit-evidence/2026-12-06/factors/factor_profiles.py) | 四套权重和 25 点合成截面，F1 单项类别门，F2 同估值排序，F5 批量空财报门，F6 稀疏与零有效权重 | 退出 0，打印输入覆盖和实测分数 |
| [三个研究命令](./audit-evidence/2026-12-06/factor-research-replay-2026-12-06.py) | R1 样本门槛及短窗，R2 缺行业／两个已知行业，R3 缺退出价及同成分行序，另运行原始 IC 的双数据库对照 | 退出 0，JSON 给出各组 IC、期数和净收益 |

在同一仓库根目录分别运行。前三个存储脚本以 1 表示已观察到不一致，0 表示所选检查满足约束，2 表示受控输入或取证适配无法判定。模拟预读只替换临时 SQL。搜索脚本依赖 SQLite FTS5；修复若改变其合并键，应同步更新适配。下列观测型 Java 和研究命令以打印值判断行为，进程成功也可以复现缺陷。

```sh
python3 docs/audit-evidence/2026-12-06/storage-replay-2026-12-06.py --repo .
python3 docs/audit-evidence/2026-12-06/storage-panel-replay-2026-12-06.py --repo .
python3 docs/audit-evidence/2026-12-06/storage-panel-replay-2026-12-06.py --repo . --simulate-version-preload
python3 docs/audit-evidence/2026-12-06/storage-coverage-search-replay-2026-12-06.py --repo .
python3 docs/audit-evidence/2026-12-06/engine/replay.py --repo .
python3 docs/audit-evidence/2026-12-06/factors/factor_profiles.py --repo .
python3 docs/audit-evidence/2026-12-06/factor-research-replay-2026-12-06.py --repo .
```

**其余证据的边界。** S3 搬迁和失败清理、S5 同秒覆盖、B4 清仓重开及加仓次数、B5 现金缓冲、F1 年报切一季报的因子生成、F3 跨年增长、F4 不同窗口、F5 平滑序列，都使用过单独的临时夹具；保留了输入、输出及生产源码位置。F5 串行默认门、R2 的规模代理及历史行业映射、各服务接线、全热面板重复解压和回撤扫描复杂度来自源码。仓内证据未启动真实数据库服务或个人账户，真实行情下的分布、频率和耗时仍待测量。

本次本地核对包括固定提交的源码链接、真实 SQLite 与临时文件的读写、生产 Java 类或从基线取出的原方法、Python 研究命令、原审计脚本和仓库结构门禁。Java 实验使用 JDK 21 可执行的组件，并在所述位置替换时钟、行情、交易日历或框架依赖。未调用真实行情、券商或个人账户。实测只说明给定条件能触发该行为。日常频率、真实资金影响与完整数据集上的耗时均无估计。
