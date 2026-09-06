# 目录结构与架构设计

> ⚠️ **本文件已过时**（2026-07-23 版，描述旧 9 模块结构）。当前为 6 模块四合一
> 结构，以 `CLAUDE.md` / `AGENTS.md` 为准；本文件仅保留作历史参考。

## 一、项目根目录

```
free-harness/
├── pom.xml                    Maven 父 POM，聚合所有子模块
├── CLAUDE.md                  项目指引（供 Claude Code 使用）
├── HANDOFF.md                 会话交接文档
├── RETRO.md                   协作复盘记录
├── STORAGE.md                 存储层数据模型说明
├── docs/                      设计文档
│   ├── configuration.md       全部配置键、默认值、解析级联
│   ├── directory-structure.md  本文件
│   └── strategy-design.md     策略与回测架构设计
├── logs/                      根级日志（当未配置专用日志目录时兜底）
└── target/                    根级构建输出
```

## 二、Maven 子模块（9个）

依赖链：`model ← {store,client} ← data ← strategy` · `data ← analyst` · `data+strategy ← backtest` · `all ← app(umbrella)`

```
free-harness-data-model/         ───── 纯 POJO + SPI 接口层
├── src/main/java/com/jujin/harness/data/
│   ├── model/                  数据枚举：DataCategory(7类)、DataTopic(11个主题)、DataItem
│   ├── spi/                    SPI 接口：SourceAdapter（数据源适配器契约）
│   ├── db/                     DB 实体：FinDataEntity
│   ├── StockIdentity.java      股票规范标识（code + name + market）
│   ├── StockInfo.java          股票完整信息（含 Exchange/Board/行业/概念标签）
│   ├── KLineBar.java           K 线数据点
│   ├── GlobalQuote.java        统一行情对象
│   ├── TradingCalendar.java    交易日历
│   ├── TickerNormalizer.java   编码标准化器（CN/US/HK 互转）
│   ├── DataFeed.java           数据源调度（多源并行、按可信度合并）
│   ├── TopicNormalizer.java    数据主题归一化（多源去重+可信度路由）
│   ├── Market.java             市场枚举
│   ├── Board.java              板块枚举
│   ├── Exchange.java           交易所枚举
│   ├── DiagnosticContext.java  诊断上下文（跨节点共享状态）
│   ├── HttpGateway.java        HTTP 网关抽象
│   ├── MetricEvent.java        指标事件定义
│   ├── AgentEvent.java         代理事件定义
│   ├── Freshness.java          数据新鲜度
│   ├── DataUtils.java          通用工具
│   └── TimeUtils.java          时间工具

free-harness-data-store/         ───── 持久化存储层
├── src/main/java/com/jujin/harness/data/
│   ├── store/                  抽象存储层
│   │   ├── DataSession.java    数据会话（事务单元）
│   │   └── LocalDataStore.java 本地文件存储实现
│   ├── db/                     缓存与持久化
│   │   ├── KlineStore.java     K 线二进制存储（56字节/条）
│   │   ├── JsonlCacheBase.java JSONL 缓存基类
│   │   ├── FinDataStore.java   财务数据存储
│   │   ├── FundFlowCache.java  资金流缓存
│   │   ├── NewsCache.java      新闻缓存
│   │   ├── AnnouncementsCache.java 公告缓存
│   │   ├── ConsensusCache.java 一致预期缓存
│   │   └── SectorCache.java    板块缓存
│   ├── adapter/                基于缓存的适配器
│   │   ├── DbKLineAdapter.java    K 线缓存适配器
│   │   ├── NewsCacheAdapter.java  新闻缓存适配器
│   │   └── FundamentalsCacheAdapter.java 基本面缓存适配器
│   └── WatchlistStore.java     自选股存储

free-harness-data-client/       ───── HTTP 客户端层（18个数据源）
├── src/main/java/com/jujin/harness/data/
│   ├── TencentQuoteClient.java      腾讯行情（主行情源）
│   ├── BaiduKLineClient.java        百度股市通 K 线（替代 TDX）
│   ├── SinaQuoteAdapter.java        新浪行情适配器
│   ├── MootdxClient.java            TDX 数据客户端
│   ├── YahooKLineAdapter.java       Yahoo K 线适配器
│   ├── EastMoneyNewsAdapter.java    东方财富新闻
│   ├── EastMoneyFundamentalsAdapter.java 东方财富基本面
│   ├── GubaSentimentAdapter.java    股吧情绪
│   ├── FundFlowClient.java          资金流客户端
│   ├── CailianPressClient.java      财联社新闻
│   ├── CninfoClient.java            巨潮公告
│   ├── SignalDataClient.java        信号数据（量价派生）
│   ├── FuyaoClient.java             富遥数据（补充基本面）
│   ├── InfowayClient.java           InfoWay 增强数据
│   ├── UsQuoteClient.java           美股行情
│   ├── UsKLineClient.java           美股 K 线
│   ├── HkQuoteClient.java           港股行情
│   ├── HkKLineClient.java           港股 K 线
│   ├── TickFlowClient.java          Tick 流客户端
│   └── NewsClient.java              通用新闻客户端

free-harness-data/              ───── 数据编排层（跨层协调）
├── src/main/java/com/jujin/harness/data/
│   ├── DataModule.java              Freeway IoC 模块（注册所有数据服务+路由）
│   ├── DataService.java             数据服务入口
│   ├── QuoteService.java / QuoteServiceImpl.java 行情服务
│   ├── DataCollector.java           数据采集器（collectAll / collectAllMarkets，含腾讯/Baidu 回退）
│   ├── DataBackfillService.java     全量数据回填
│   ├── SectorCollector.java         板块数据采集
│   ├── SectorDerivedService.java    板块推导（腾讯行情后备方案）
│   ├── SectorAccelerationService.java 板块加速判别
│   ├── SectorRSService.java         板块相对强弱
│   ├── StockInfoIndex.java          全量股票索引（~6000只，5阶段搜索）
│   ├── StockInfoEnricher.java       股票信息增强（懒加载 Fuyao）
│   ├── MarketStockListService.java  全市场股票列表维护
│   ├── AlertService.java            预警管理
│   ├── FundamentalsRefreshService.java 基本面刷新
│   ├── RateLimitApplier.java        限流参数应用（ratelimit.* → 全局限流器）
│   ├── WebhookClient.java           企业微信通知
│   ├── DefaultHttpGateway.java      HTTP 网关默认实现
│   ├── adapter/                     数据适配器（注册到 DataFeed 的多源实现，18 个已注册）
│   │   ├── BaiduKLineAdapter.java
│   │   ├── SinaKLineAdapter.java    （US）
│   │   ├── YahooKLineAdapter.java   （HK）
│   │   ├── MootdxKLineAdapter.java
│   │   ├── TickFlowKLineAdapter.java（未注册，需 API key）
│   │   ├── EastMoneyNewsAdapter.java
│   │   ├── EastMoneyFundamentalsAdapter.java
│   │   ├── CailianPressNewsAdapter.java
│   │   ├── CninfoAnnouncementAdapter.java
│   │   ├── GubaSentimentAdapter.java
│   │   ├── SignalDataAdapter.java
│   │   ├── FundFlowAdapter.java
│   │   ├── VolumePriceFundFlowAdapter.java
│   │   └── ...（另有 data-client 的 TencentQuote/SinaQuote/ConceptBlocks，data-store 的 DbKLine/FundamentalsCache/NewsCache 适配器）
│   ├── db/                         DB 交互
│   │   ├── DataCollector.java       采集器
│   │   ├── SectorCollector.java     板块采集
│   │   ├── DataReadinessChecker.java 数据就绪检查
│   │   └── DataBackfillService.java 回填服务
│   ├── handler/                     HTTP 路由（数据相关）
│   │   └── DataHandlers.java
│   ├── indicator/                   技术指标计算
│   │   ├── IndicatorService.java    指标服务入口
│   │   ├── IndicatorCalc.java       指标计算引擎
│   │   ├── TechnicalSummary.java    技术面摘要
│   │   └── RiskMetrics.java         风险指标
│   ├── screener/                    股票筛选器
│   │   ├── StockScreener.java       筛选接口
│   │   ├── MaGoldenCrossScreener.java 金叉筛选
│   │   └── ScoringSignal.java       评分信号
│   └── bootstrap/                   启动引导
│       └── MarketDataBootstrapService.java 市场数据启动预热

free-harness-strategy/          ───── 量化评分层
├── src/main/java/com/jujin/harness/strategy/
│   ├── BatchScoreEngine.java        批量评分引擎（全市场扫描）
│   ├── FactorEngine.java            因子引擎
│   ├── Factor.java                  因子定义
│   ├── StockFactors.java            股票因子集
│   ├── StockScore.java              股票评分结果
│   ├── ScoreUtils.java              评分工具
│   ├── TechScoreUtil.java           技术面评分
│   ├── TimingScoreUtil.java         择时评分
│   ├── ValuationScoreUtil.java      估值评分
│   ├── VolumeProfileEngine.java     量价分布引擎
│   ├── VolumePriceClassifier.java   量价分类器
│   ├── SectorHeatService.java       板块热度服务
│   ├── CounterStrikeDetector.java   反包检测器
│   ├── StrategyWeights.java         策略权重管理器（内置/校准/有效）
│   ├── BatchDiagnosisService.java   批量诊断
│   └── RecommendationService.java   推荐服务
├── src/main/java/com/jujin/harness/strategy/def/  策略定义（评分函数+权重模板）
│   ├── ValueStrategyDef.java        价值策略
│   ├── GarpStrategyDef.java         GARP 策略
│   └── MomentumStrategyDef.java     动量策略

free-harness-analyst/           ───── LLM 诊断引擎层
├── src/main/java/com/jujin/harness/analyst/
│   ├── AnalyseGraph.java            DAG 诊断图执行器（30节点）
│   ├── DagNode.java                 节点定义
│   ├── NodeOutput.java              节点输出
│   ├── KEY.java                     上下文键常量
│   ├── LlmClient.java               LLM 客户端接口
│   ├── LlmClientDefault.java        实现（Fast/Deep/Thinking 三条 token 预算线）
│   ├── TokenCounter.java            Token 计数
│   ├── AnalystRegistry.java         分析师注册表
│   ├── DiagnosisPrompts.java        诊断提示词模板
│   ├── DiagnosisResult.java         诊断结果
│   ├── DiagnosisEvent.java          诊断事件（SSE 推送）
│   ├── DiagnosisStoreV2.java        诊断历史持久化（per-stock JSONL）
│   ├── DiagnosisCheckpoint.java     诊断检查点（24h TTL）
│   ├── DiagnosisFreshness.java      诊断新鲜度
│   ├── DiagnosisInterceptor.java    诊断拦截器
│   ├── DiagnosisMemory.java         诊断记忆系统
│   ├── MemoryFileIO.java            记忆文件 IO
│   ├── QualityGateService.java      质量门禁（过滤低置信度分析）
│   ├── CompletenessGate.java        完整性门禁（检查是否缺少必要维度）
│   ├── InvestStyleProfile.java      投资风格画像（momentum/value/garp/quant）
│   ├── MarketLabels.java            市场标签
│   ├── ReportGenerator.java         报告生成
│   ├── DiagnosisReplayService.java  诊断回放
│   └── SearchRouter.java            搜索路由
│
│   ├── analyst/                     8 位分析师
│   │   ├── Analyst.java             分析师接口
│   │   ├── AnalystBase.java         分析师基类
│   │   ├── AnalystMarket.java       技术分析师（市场面）
│   │   ├── AnalystFundamentals.java 基本面分析师
│   │   ├── AnalystSentiment.java    情绪分析师
│   │   ├── AnalystNews.java         新闻分析师
│   │   ├── AnalystPolicy.java       政策分析师（仅沪深）
│   │   ├── AnalystLockup.java       解禁分析师（仅沪深）
│   │   ├── AnalystHotMoney.java     游资分析师（仅沪深）
│   │   ├── AnalystPreSearch.java    预搜索助手
│   │   ├── CatalystHunter.java      催化剂猎手
│   │   ├── AssumptionExtractor.java 假设提取器
│   │   └── Tools.java               分析师工具集
│   │
│   ├── debate/                      辩论系统
│   │   ├── DebateBullBear.java      多头/空头辩论
│   │   ├── DebateNeutral.java       中立裁判
│   │   ├── DebateRisk.java          风险辩论（3方）
│   │   ├── Observer.java            观察者（元评论）
│   │   └── DebateSummarizer.java    辩论总结器
│   │
│   └── manager/
│       └── ResearchManager.java     研究员（证据综合→决策建议）

free-harness-backtest/          ───── 回测层
├── src/main/java/com/jujin/harness/backtest/
│   ├── BacktestEngine.java          回测引擎
│   ├── BacktestConfig.java          回测配置
│   ├── BacktestResult.java          回测结果
│   ├── BacktestMetrics.java         回测指标（收益率/Sharpe/回撤）
│   ├── BacktestSerializer.java      回测序列化
│   ├── BacktestLogger.java          独立回测日志（backtest-{strategy}-{date}.log）
│   ├── MarketDataAccess.java / KlineMarketDataAccess.java 市场数据接口
│   ├── MarketSnapshot.java          市场快照
│   ├── ScoringSignalProvider.java / SignalProvider.java 信号提供
│   ├── DailyRecord.java             每日持仓记录
│   ├── PortfolioManager.java        持仓管理器（NVA/执行日志）
│   ├── Position.java                持仓
│   ├── FillModel.java               成交模型
│   ├── StrategyParams.java / StrategyParamsLoader.java 策略参数
│   ├── KLineCacheManager.java       K 线缓存管理
│   └── UniverseFilter.java          选股池过滤（含 ST 过滤）
│
│   └── trade/                       交易策略
│       ├── TradingStrategy.java     交易策略接口
│       ├── ValueStrategy.java       价值策略实现
│       ├── GarpStrategy.java        GARP 策略实现
│       ├── MomentumStrategy.java    动量策略实现
│       ├── Order.java               订单
│       ├── EntryMode.java           入场模式
│       ├── ExitReason.java          离场原因
│       └── AdjustType.java          调仓类型

free-harness-app/               ───── 聚合层（含 HTTP、聊天、配置、调度）
├── src/main/java/com/jujin/harness/
│   ├── app/                         应用入口+基础设施
│   │   ├── AgentApp.java            @main 入口
│   │   ├── AgentConfigLoader.java   配置加载器（唯一提供者）
│   │   ├── ConfigBootstrap.java     配置级联解析
│   │   ├── AppModule.java           IoC 模块（绑定/路由/钩子）
│   │   ├── ApiVersioning.java       API 版本管理
│   │   ├── MetricsCollector.java    指标收集器
│   │   ├── MetricsHandler.java      指标 HTTP 处理器
│   │   └── DiagnosticContext.java   诊断上下文
│   │
│   ├── analysis/                    诊断协调
│   │   └── AnalysisModule.java      IoC 模块+诊断路由注册
│   │   └── PortfolioService.java    组合服务（持仓执行）
│   │
│   ├── analysis/handler/            HTTP 路由处理器（15组）
│   │   ├── AnalysisDiagnosisHandlers.java    诊断核心
│   │   ├── AnalysisCnDiagnosisHandlers.java  沪深诊断
│   │   ├── AnalysisMarketHandlers.java       行情类
│   │   ├── AnalysisHistoryHandlers.java      历史查询
│   │   ├── AnalysisBacktestHandlers.java     回测
│   │   ├── AnalysisBatchHandlers.java        批量
│   │   ├── AnalysisCompareHandlers.java      对比
│   │   ├── AnalysisReportHandlers.java       报告
│   │   ├── AnalysisMemoryHandlers.java       记忆
│   │   ├── AnalysisOpsHandlers.java          运维
│   │   ├── AnalysisMetaHandlers.java         元数据
│   │   ├── AnalysisSystemHandlers.java       系统
│   │   ├── AnalysisSerialization.java        序列化
│   │   ├── AnalysisDiagnosisSupport.java     诊断支持
│   │   └── AnalysisCnTrendHandlers.java      趋势
│   │
│   ├── chat/                        聊天代理
│   │   ├── ChatAgent.java           对话 Agent
│   │   ├── IntentClassifier.java    意图分类
│   │   ├── ChatMemory.java          对话记忆
│   │   ├── ChatMessage.java         消息模型
│   │   └── handler/ChatHandlers.java HTTP 路由
│   │
│   ├── profile/                     用户画像
│   │   ├── ProfileGuidanceAgent.java 引导式画像 Agent
│   │   ├── InvestorProfile.java      投资者画像
│   │   ├── UserProfileStore.java     画像持久化
│   │   ├── StyleMatcher.java         风格匹配器
│   │   ├── StyleBasedStockPicker.java 风格选股
│   │   ├── ProfileHandlers.java      HTTP 路由
│   │   └── ConversationSession.java  对话会话
│   │
│   └── scheduler/                   定时调度
│       └── SchedulerModule.java     6 个 cron 任务注册+启动
│
├── src/main/resources/
│   ├── logging.properties           日志配置（JUL）
│   └── graphs/
│       └── stock-diagnosis.json     DAG 定义（30节点，三种模式）

free-harness-cli/               ───── picocli 命令行界面
└── src/main/java/com/jujin/harness/cli/
    └── Fa.java                      CLI 入口（30+子命令，通过 HTTP 调用后端）
```

## 三、前端（Vue 3 + TS）

```
free-harness-frontend/
├── src/
│   ├── App.vue                      壳组件（NConfigProvider + AppHeader + router-view）
│   ├── main.ts                      入口
│   ├── router/index.ts              Vue Router 7 路由（Home/Diagnosis/Chat/Backtest/…）
│   ├── stores/
│   │   ├── market.ts                行情 + K 线 + 自选状态
│   │   ├── diagnosis.ts             诊断状态 + 事件流 + 历史
│   │   ├── ui.ts                    主题（light/dark） + 布局
│   │   └── notification.ts          通知栈（SSE 事件桥接）
│   ├── views/
│   │   ├── HomeView.vue             首页看板
│   │   ├── DiagnosisView.vue        个股诊断页
│   │   ├── ChatView.vue             聊天页
│   │   ├── BacktestView.vue         回测可视页
│   │   ├── BatchView.vue            批量评分页
│   │   ├── SectorView.vue           板块分析页
│   │   └── SettingsView.vue         设置页
│   └── components/
│       ├── layout/AppHeader.vue     顶部导航栏
│       ├── KLineChart.vue           K 线图组件
│       ├── ChatView.vue             聊天组件
│       ├── DiagnosisPanel.vue       诊断面板
│       ├── SectorPanel.vue          板块面板
│       └── BacktestNavChart.vue     回测导航图
```

## 四、运行数据目录（`~/.free-harness/`）

```
~/.free-harness/
├── config.json                  配置文件（待建，应用级覆盖）
│
├── store/                       永久层 ── 唯一需要备份的目录
│   ├── h2/                      H2 数据库
│   │   ├── fundamentals.mv.db  主数据库
│   │   └── backup/              H2 每日备份
│   ├── diagnosis/               诊断数据
│   │   ├── history/{M}_{code}.jsonl   诊断历史（per-stock）
│   │   ├── index/{M}_{style}.jsonl    诊断索引（跨股查询）
│   │   └── memory/{code}_{style}.json 诊断记忆（跨会话）
│   ├── profiles/                用户画像
│   ├── watchlist/               自选股列表（cn/hk/us）
│   └── calibration/             策略权重校准存档
│       └── kelly.json           凯利最优权重
│
├── market/                      缓存层 ── 可重建（数据源重拉即可）
│   ├── news/{bucket}/{code}.jsonl   新闻缓存（分 256 桶）
│   ├── fundflow/{bucket}/{code}.jsonl  资金流缓存（分 256 桶）
│   ├── consensus/{code}.jsonl   一致预期缓存
│   ├── announcements/{code}.jsonl  公告缓存
│   └── sectors/{source}_{type}.jsonl  板块快照
│
├── store/h2/                    H2 主库（kline_daily/weekly/monthly + fin_data）
│   └── fundamentals.mv.db       K 线（原 market/kline/*.bin 二进制已废弃移除）
│
├── outputs/                     产物层 ── 可重建（重跑回测/评分即可）
│   ├── backtest/result_<ts>.json   回测结果（时间戳命名，每次一份）+ log.jsonl
│   ├── batch/{date}/            批量评分 JSONL（按日分目录）
│   └── recommendations/         推荐输出（today.json + daily.jsonl）
│
├── runtime/                     瞬态层 ── 进程级，不备份不恢复
│   ├── harness.pid                守护进程 PID
│   ├── scheduler.json           调度器状态
│   ├── checkpoint/              诊断检查点（24h TTL）
│   └── backfill/                回填进度（完成后即静止）
│
└── logs/                        日志层 ── 可裁剪（10 MB × 30 轮转）
    ├── agent-{n}.log            滚动应用日志
    └── backtest-{strategy}-{date}.log  独立回测交易日志
```

## 五、架构分层总览

```
  CLI (picocli)                        Frontend (Vue 3)
      │                                    │
      └────── HTTP (JDK HttpClient) ───────┤
                                           │
                                    ┌──────┴──────┐
                                    │  App Module  │  ← HTTP 路由注册
                                    │  (aggregate) │
                                    └──────┬──────┘
                                           │
                     ┌─────────────────────┼────────────────────┐
                     │                     │                    │
              AnalysisModule          Chat/Profile        SchedulerModule
            ┌────────┴────────┐          │                    6 cron tasks
            │                │           │
     AnalyseGraph(DAG)   BacktestEngine  │
     ├─ 8 Analysts       ├─ 3 Strategies │
     ├─ 3 Debates        ├─ PortfolioMgr │
     ├─ Quality Gate     ├─ FillModel    │
     └─ Memory/Reflection └─ Calibrator   │
                     │                     │
                     └──────┬──────────────┘
                            │
                   Strategy Layer
              BatchScoreEngine
             FactorEngine + 3 Defs
               (value/garp/momentum)
                            │
                  ┌─────────┴─────────┐
                  │    Data Module     │  ← 数据编排
                  │  DataService/Feed  │
                  └─────────┬─────────┘
                            │
              ┌─────────────┼─────────────┐
              │             │             │
        Data Store    Data Client    Data Model
       (KlineStore,   (Tencent,      (POJOs, SPI,
        JsonlCache)    Baidu, EM,      enums)
                      18 adapters)
```

## 六、核心设计原则

### 模块依赖三层原则

```
依赖方向: →  不可逆
────────────────────────
model   自包含零依赖
  ← store (持久化) / client (HTTP 拉取)
    ← data (编排 + 采集 + 指标)
      ← strategy (量化评分 + 策略定义)
      ← analyst (LLM 诊断)
        ← backtest (回测引擎)
          ← app (聚合 HTTP+CLI)
```

### 数据流

1. **横向**：18 个 `SourceAdapter` 通过 `DataFeed` 多源并行采集 → `TopicNormalizer` 按可信度去重合并 → `DataItem` 向上层交付
2. **纵向**：量化评分走 `FactorEngine` 无 LLM 路径，诊断走 `AnalyseGraph` DAG 含 LLM 路径，回测同时依赖两者
3. **故障隔离**：适配器连续 3 次失败自动禁用，每 5 分钟健康检查恢复
4. **存储分层**：运行时（瞬态） / 持久业务 / 市场缓存 / 日志 / 输出产物，五层隔离
