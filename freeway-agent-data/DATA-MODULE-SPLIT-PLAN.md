# 数据模块拆分方案 (Data Module Split Plan)

> **版本**: 1.0  
> **日期**: 2025-07-08  
> **作者**: 悟空工程师  
> **状态**: 草案

---

## 目录

1. [背景与动机](#1-背景与动机)
2. [现状分析](#2-现状分析)
3. [目标架构](#3-目标架构)
4. [目标模块划分](#4-目标模块划分)
5. [依赖关系说明](#5-依赖关系说明)
6. [上层模块 pom.xml 调整](#6-上层模块-pomxml-调整)
7. [导入路径变更清单](#7-导入路径变更清单)
8. [渐进式迁移步骤](#8-渐进式迁移步骤)
9. [风险评估](#9-风险评估)
10. [预计工作量](#10-预计工作量)
11. [附录](#11-附录)

---

## 1. 背景与动机

### 1.1 问题现状

`freeway-agent-data` 是一个典型的 **God Module**，当前包含 **92 个 Java 源文件**，横跨以下多种职责：

| 职责领域 | 文件数 | 所在包 |
|----------|:------:|--------|
| 基础模型 (POJO) | 18 | `data` 根包 |
| SPI 接口与数据规约 | 5 | `data.spi`, `data.model` |
| 数据源客户端 (HTTP/TCP) | 16 | `data` 根包 |
| 适配器层 (Adapter) | 18 | `data.adapter` |
| 存储与缓存 | 11 | `data.db` |
| 数据会话与会话级缓存 | 2 | `data.store` |
| 指标计算 | 4 | `data.indicator` |
| 选股器 | 3 | `data.screener` |
| 模块装配与路由 | 1 | `data.handler` |
| 引导服务 | 1 | `data.bootstrap` |
| 核心服务/工具/配置 | 13 | `data` 根包 |

### 1.2 拆分收益

1. **编译隔离**: 修改适配器不会触发整个模块重编译；上层模块可按需引入
2. **职责清晰**: 每个子模块有明确的单一职责，降低认知负担
3. **可复用性**: `data-model` 和 `data-client` 可被其他项目独立引用
4. **可测试性**: 子模块可独立运行测试，不依赖全量构建

---

## 2. 现状分析

### 2.1 模块基本信息

| 属性 | 值 |
|------|-----|
| Maven artifact | `freeway-agent-data` |
| groupId | `com.jujin8.freeway` |
| version | `0.0.9` (跟随 parent) |
| Java 源文件 | 92 个 |
| 基础包名 | `com.jujin.agent.data` |

### 2.2 内部依赖关系（已验证）

```
data (根包)  ←── 基础 POJO: Market, KLineBar, StockInfo, StockIdentity, GlobalQuote, Exchange, Board ...
    ↑                            ↑                              ↑
    │                            │                              │
data.spi ──────┐          data.db ──────┐              data.adapter ──────┐
  (SourceAdapter,│           (KlineStore,  │               (18个Adapter)     │
   DataSpec)    │            NewsCache,    │                                │
    │           │            JsonlCacheBase│                                │
    │           │            ...)          │                                │
    ▼           ▼                         ▼                                ▼
data.model ─────────────────────────────────────────────────────────────────
  (DataCategory, DataItem, DataTopic)

data.store ──→ data.model + data.db + data.spi
  (DataSession, LocalDataStore)

data.handler ──→ data + data.db + data.indicator + data.screener
  (DataHandlers)

data.bootstrap ──→ data + data.db
  (MarketDataBootstrapService)

data.indicator ──→ data.KLineBar only (最轻量)
  (IndicatorCalc, IndicatorService, RiskMetrics, TechnicalSummary)

data.screener ──→ data
  (MaGoldenCrossScreener, ScoringSignal, StockScreener)
```

**关键发现**: 子包之间无循环依赖，呈现清晰的有向无环结构。`data` 根包是所有子包的共享基础层。

### 2.3 跨模块引用热度（统计自 analyst/strategy/backtest/app）

| 被引用类 | 所在包 | 跨模块引用次数 | 引用方 |
|----------|--------|:-----------:|--------|
| `Market` | `data` | **43** | A/S/B/App 四方 |
| `store.LocalDataStore` | `data.store` | 12 | analyst, app |
| `model.DataItem` | `data.model` | 11 | analyst, app |
| `model.DataTopic` | `data.model` | 10 | analyst, app |
| `db.KlineStore` | `data.db` | 9 | A/S/B/App 四方 |
| `spi.DataSpec` | `data.spi` | 9 | analyst |
| `store.DataSession` | `data.store` | 9 | analyst |
| `KLineBar` | `data` | 8 | A/S/B |
| `StockInfoIndex` | `data` | 6 | strategy, backtest, app |
| `SearchRouter` | `data` | 5 | analyst |
| `StockIdentity` | `data` | 5 | analyst |
| `db.NewsCache` | `data.db` | 5 | A/S/B/App 四方 |
| `indicator.TechnicalSummary` | `data.indicator` | 4 | analyst, strategy |
| `db.FundamentalsCache` | `data.db` | 4 | A/S/B/App 四方 |
| `ConfigStore` | `data` | 3 | analyst, app |
| `StockInfo` | `data` | 3 | analyst |
| `NewsClient` | `data` | 3 | analyst |
| `TradingCalendar` | `data` | 2 | backtest, app |

> **注**: CLI 模块零依赖 data 模块。

---

## 3. 目标架构

### 3.1 拆分策略

采用 **"按职责拆分 + 保持 Java 包名不变"** 的保守策略：

- **Maven 层面**: 拆分为 4 个独立 artifact
- **Java 包层面**: 保持现有 `com.jujin.agent.data.*` 结构不变
- **优势**: 零 import 变更，仅需调整 pom.xml 依赖声明

### 3.2 目标模块拓扑

```
                    ┌─────────────┐
                    │  data-model │  (零依赖，纯 POJO + SPI)
                    └──────┬──────┘
                           │
              ┌────────────┼────────────┐
              ▼            ▼            ▼
       ┌───────────┐ ┌───────────┐
       │ data-store│ │data-client│     (各自仅依赖 data-model)
       └─────┬─────┘ └─────┬─────┘
             │              │
             └──────┬───────┘
                    ▼
             ┌───────────┐
             │ data │            (依赖上述三个)
             └───────────┘
```

---

## 4. 目标模块划分

### 4.1 `data-model` —— 纯 POJO 模型 + SPI 接口

**Maven artifact**: `freeway-agent-data-model`  
**Maven 依赖**: 仅 `freeway-commons`（JsonUtils）、`slf4j-api`  
**Java 包**: 保持 `com.jujin.agent.data.*`

#### 包含文件清单

**根包模型 (`com.jujin.agent.data`) —— 17 个文件**:

| 文件 | 说明 |
|------|------|
| `Market.java` | 市场枚举 (SH/SZ/HK/US) —— 被 43 处跨模块引用 |
| `Exchange.java` | 交易所枚举 |
| `Board.java` | 板块枚举 (主板/创业板/科创板) |
| `KLineBar.java` | K线数据条 —— 被 8 处跨模块引用 |
| `StockInfo.java` | 股票基本信息 |
| `StockIdentity.java` | 股票标识 (code + market) |
| `GlobalQuote.java` | 全局行情快照 |
| `Freshness.java` | 数据新鲜度枚举 |
| `TickerNormalizer.java` | 股票代码标准化工具（纯 static 方法） |
| `TickerResolver.java` | 股票代码解析器 |
| `TimeUtils.java` | 时间工具类 |
| `TradingCalendar.java` | 交易日历 |
| `TopicNormalizer.java` | 话题标准化 |
| `AgentEvent.java` | Agent 事件基类 |
| `MetricEvent.java` | 指标事件 |
| `DiagnosticContext.java` | 诊断上下文 |
| `DataFeed.java` | 数据馈送定义 |

**SPI 接口 (`com.jujin.agent.data.spi`) —— 2 个文件**:

| 文件 | 说明 |
|------|------|
| `SourceAdapter.java` | 数据源适配器 SPI 接口 |
| `DataSpec.java` | 数据规格声明 |

**数据模型 (`com.jujin.agent.data.model`) —— 3 个文件**:

| 文件 | 说明 |
|------|------|
| `DataCategory.java` | 数据分类枚举 |
| `DataItem.java` | 数据项 record |
| `DataTopic.java` | 数据主题枚举 |

> **小计: 22 个文件**

---

### 4.2 `data-store` —— 存储层 + 采集服务

**Maven artifact**: `freeway-agent-data-store`  
**Maven 依赖**: `data-model`, `freeway-ioc`, `freeway-commons`, `slf4j-api`, `caffeine`

#### 包含文件清单

**存储层 (`com.jujin.agent.data.db`) —— 11 个文件**:

| 文件 | 说明 |
|------|------|
| `KlineStore.java` | K线持久化存储 —— 被 A/S/B/App 四方引用 |
| `JsonlCacheBase.java` | JSONL 缓存基类（零项目内跨包依赖） |
| `NewsCache.java` | 新闻缓存 (extends JsonlCacheBase) |
| `FundamentalsCache.java` | 基本面缓存 (extends JsonlCacheBase) |
| `AnnouncementsCache.java` | 公告缓存 |
| `ConsensusCache.java` | 一致预期缓存 |
| `FundFlowCache.java` | 资金流向缓存 |
| `SectorCache.java` | 板块缓存 |
| `DataCollector.java` | 数据采集器（调度入口） |
| `DataBackfillService.java` | 数据回填服务 |
| `SectorCollector.java` | 板块采集器 |

**会话存储 (`com.jujin.agent.data.store`) —— 2 个文件**:

| 文件 | 说明 |
|------|------|
| `DataSession.java` | 数据会话（单次分析生命周期） |
| `LocalDataStore.java` | 本地数据存储（内存缓存 + db 聚合门面） |

**引导服务 (`com.jujin.agent.data.bootstrap`) —— 1 个文件**:

| 文件 | 说明 |
|------|------|
| `MarketDataBootstrapService.java` | 市场数据引导服务（启动预热） |

> **小计: 14 个文件**

---

### 4.3 `data-client` —— 数据源客户端 + 适配器实现

**Maven artifact**: `freeway-agent-data-client`  
**Maven 依赖**: `data-model`, `freeway-http`, `freeway-ioc`, `freeway-commons`, `slf4j-api`

#### 包含文件清单

**数据源客户端 (`com.jujin.agent.data`) —— 16 个文件**:

| 文件 | 说明 | 协议 |
|------|------|------|
| `TencentQuoteClient.java` | 腾讯行情客户端 | HTTP |
| `BaiduKLineClient.java` | 百度 K 线客户端 | HTTP |
| `CailianPressClient.java` | 财联社新闻客户端 | HTTP |
| `CninfoClient.java` | 巨潮资讯客户端 | HTTP |
| `FundFlowClient.java` | 资金流向客户端 | HTTP |
| `FundamentalsClient.java` | 基本面数据客户端 | HTTP |
| `FuyaoClient.java` | 富瑶数据客户端 | HTTP |
| `HkKLineClient.java` | 港股 K 线客户端 | HTTP |
| `HkQuoteClient.java` | 港股行情客户端 | HTTP |
| `InfowayClient.java` | Infoway 数据客户端 | HTTP |
| `MootdxClient.java` | MooTDX 客户端 | TCP |
| `NewsClient.java` | 新闻聚合客户端 | HTTP |
| `SignalDataClient.java` | 信号数据客户端 | HTTP |
| `UsKLineClient.java` | 美股 K 线客户端 | HTTP |
| `UsQuoteClient.java` | 美股行情客户端 | HTTP |
| `WebhookClient.java` | Webhook 推送客户端 | HTTP |

**适配器实现 (`com.jujin.agent.data.adapter`) —— 18 个文件**:

| 文件 | 适配的客户端 |
|------|-------------|
| `TencentQuoteAdapter.java` | TencentQuoteClient |
| `SinaQuoteAdapter.java` | 新浪行情 |
| `SinaKLineAdapter.java` | 新浪 K 线 |
| `MootdxKLineAdapter.java` | MootdxClient |
| `DbKLineAdapter.java` | KlineStore (本地回退) |
| `YahooKLineAdapter.java` | Yahoo K 线 |
| `EastMoneyFundamentalsAdapter.java` | 东方财富基本面 |
| `EastMoneyNewsAdapter.java` | 东方财富新闻 |
| `InfowayFundamentalsAdapter.java` | InfowayClient |
| `InfowayMarketSentimentAdapter.java` | InfowayClient |
| `FuyaoDataAdapter.java` | FuyaoClient |
| `FundFlowAdapter.java` | FundFlowClient |
| `NewsCacheAdapter.java` | NewsCache (本地回退) |
| `FundamentalsCacheAdapter.java` | FundamentalsCache (本地回退) |
| `SignalDataAdapter.java` | SignalDataClient |
| `CailianPressNewsAdapter.java` | CailianPressClient |
| `CninfoAnnouncementAdapter.java` | CninfoClient |
| `GubaSentimentAdapter.java` | 股吧情绪 |

> **小计: 34 个文件**

---

### 4.4 `data` —— 核心服务 + 公共引导

**Maven artifact**: `freeway-agent-data`  
**Maven 依赖**: `data-model`, `data-store`, `data-client`, `freeway-flow`, `freeway-ioc`, `freeway-http`, `freeway-commons`, `slf4j-api`

#### 包含文件清单

**核心服务 (`com.jujin.agent.data`) —— 10 个文件**:

| 文件 | 说明 |
|------|------|
| `DataModule.java` | **模块入口** —— IoC 装配所有组件，注册路由 |
| `DataService.java` | **数据服务门面** —— 对外统一 API |
| `DataUtils.java` | 静态工具方法 (pathVar, queryParam 等) —— 被 app 大量使用 |
| `ConfigStore.java` | 配置存储中心 —— 被 analyst 和 app 引用 |
| `WatchlistStore.java` | 自选股存储 |
| `QuoteService.java` | 行情服务接口 |
| `QuoteServiceImpl.java` | 行情服务实现 |
| `SearchRouter.java` | 搜索路由 —— 被 analyst 广泛引用 |
| `MarketStockListService.java` | 市场股票列表服务 |
| `AlertService.java` | 告警服务 |

**辅助服务 (`com.jujin.agent.data`) —— 3 个文件**:

| 文件 | 说明 |
|------|------|
| `StockInfoIndex.java` | 股票信息索引 —— 被 strategy/backtest/app 引用 |
| `StockInfoEnricher.java` | 股票信息增强器 |
| `SectorAccelerationService.java` | 板块加速服务 |
| `SectorDerivedService.java` | 板块衍生服务 |

**路由处理器 (`com.jujin.agent.data.handler`) —— 1 个文件**:

| 文件 | 说明 |
|------|------|
| `DataHandlers.java` | HTTP 路由处理器（依赖 data 内几乎所有子包） |

**指标计算 (`com.jujin.agent.data.indicator`) —— 4 个文件**:

| 文件 | 说明 |
|------|------|
| `IndicatorCalc.java` | 指标计算工具 |
| `IndicatorService.java` | 指标服务 |
| `RiskMetrics.java` | 风险指标 |
| `TechnicalSummary.java` | 技术摘要 —— 被 analyst 和 strategy 引用 |

**选股器 (`com.jujin.agent.data.screener`) —— 3 个文件**:

| 文件 | 说明 |
|------|------|
| `StockScreener.java` | 选股器接口/基类 |
| `MaGoldenCrossScreener.java` | 均线金叉选股器 |
| `ScoringSignal.java` | 评分信号 |

> **小计: 22 个文件**

---

### 4.5 汇总

| 子模块 | Artifact ID | 文件数 | 外部依赖（非 JDK） |
|--------|-------------|:------:|-------------------|
| `data-model` | `freeway-agent-data-model` | 22 | freeway-commons, slf4j |
| `data-store` | `freeway-agent-data-store` | 14 | data-model, freeway-ioc, freeway-commons, slf4j, caffeine |
| `data-client` | `freeway-agent-data-client` | 34 | data-model, freeway-http, freeway-ioc, freeway-commons, slf4j |
| `data` | `freeway-agent-data` | 22 | data-model, data-store, data-client, freeway-flow, freeway-ioc, freeway-http, freeway-commons, pinyin4j, slf4j |
| **合计** | | **92** | |

---

## 5. 依赖关系说明

### 5.1 Maven 依赖拓扑

```
data-model
  ├── freeway-commons
  └── slf4j-api

data-store
  ├── data-model
  ├── freeway-ioc
  ├── freeway-commons
  ├── slf4j-api
  └── caffeine

data-client
  ├── data-model
  ├── freeway-http
  ├── freeway-ioc
  ├── freeway-commons
  └── slf4j-api

data
  ├── data-model
  ├── data-store
  ├── data-client
  ├── freeway-flow
  ├── freeway-ioc
  ├── freeway-http
  ├── freeway-commons
  ├── pinyin4j
  └── slf4j-api
```

### 5.2 关键依赖约束

| 约束 | 说明 |
|------|------|
| `data-model` 零内部依赖 | 仅依赖 JDK + freeway-commons (JsonUtils) + slf4j。不与任何其他 data 子模块产生循环 |
| `data-store` 仅依赖 model | 不依赖 client，不依赖 core。采集逻辑封闭在 store 内部 |
| `data-client` 仅依赖 model | 不依赖 store。每个 Adapter 实现 SourceAdapter SPI，通过 IoC 注入 |
| `data` 是唯一聚合点 | 唯一同时依赖 model + store + client 的模块。DataModule 通过 IoC 的 `@Inject` + `Contributions` 组装所有组件 |

### 5.3 为什么 adapter 中的本地回退 Adapter 不移到 data-store

`NewsCacheAdapter`、`FundamentalsCacheAdapter`、`DbKLineAdapter` 三个类虽然引用了 `data.db` 包的存储类（NewsCache, FundamentalsCache, KlineStore），但它们**实现的是 `SourceAdapter` SPI 接口**。从职责来看它们属于适配器层，只是其数据来源是本地缓存而非远程 API。拆分后：

- 这三个 Adapter 留在 `data-client` 模块
- `data-client` 的 pom.xml 需要额外声明 `data-store` 依赖（仅此三个类需要）
- **备选方案**: 将这三个 Adapter 移至 `data`，因为它们是"跨层胶水代码"

**推荐**: 将 `NewsCacheAdapter`、`FundamentalsCacheAdapter`、`DbKLineAdapter` 移到 `data`，理由：
1. 它们是典型的跨层桥接代码（adapter 包依赖 db 包）
2. 避免 `data-client` 反向依赖 `data-store`
3. data 本身已经依赖了 store 和 client，放在这里最自然

---

## 6. 上层模块 pom.xml 调整

### 6.1 调整原则

- `freeway-agent-data` 原 artifact **保留**为一个空壳 pom，聚合 4 个子模块（方便过渡期兼容）
- 各上层模块**逐步**从依赖 `freeway-agent-data` 迁移到按需依赖子模块

### 6.2 analyst 模块

**当前依赖**:
```xml
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data</artifactId>
    <version>${project.version}</version>
</dependency>
```

**调整后依赖**:
```xml
<!-- data-model: Market, KLineBar, StockIdentity, StockInfo, DataItem, DataTopic, DataSpec, DataSession, LocalDataStore -->
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data-model</artifactId>
    <version>${project.version}</version>
</dependency>
<!-- data-store: KlineStore, NewsCache, FundamentalsCache, AnnouncementsCache, SectorCache -->
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data-store</artifactId>
    <version>${project.version}</version>
</dependency>
<!-- data: SearchRouter, NewsClient, FundFlowClient, FundamentalsClient,
     TencentQuoteClient, ConfigStore, DiagnosticContext, MetricEvent,
     TechnicalSummary, RiskMetrics, DataSession, LocalDataStore, LlmClient indirect -->
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data</artifactId>
    <version>${project.version}</version>
</dependency>
```

**分析**: analyst 引用了 data 的所有子包（根包、db、model、spi、store、indicator），因此需要引入 model + store + core 三个。不需要 client（不直接使用 adapter 或原始客户端类）。

### 6.3 strategy 模块

**调整后依赖**:
```xml
<!-- data-model: KLineBar, Market, StockInfoIndex, StockInfoEnricher -->
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data-model</artifactId>
    <version>${project.version}</version>
</dependency>
<!-- data-store: KlineStore, FundFlowCache, FundamentalsCache, NewsCache -->
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data-store</artifactId>
    <version>${project.version}</version>
</dependency>
<!-- data: DataUtils, TechnicalSummary -->
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data</artifactId>
    <version>${project.version}</version>
</dependency>
```

> **注意**: `StockInfoIndex` 和 `StockInfoEnricher` 按上述划分在 `data` 中，此处通过 data 间接获取。

### 6.4 backtest 模块

**调整后依赖**:
```xml
<!-- data-model: Market, KLineBar, TradingCalendar, StockInfoIndex -->
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data-model</artifactId>
    <version>${project.version}</version>
</dependency>
<!-- data-store: KlineStore, FundamentalsCache, NewsCache -->
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data-store</artifactId>
    <version>${project.version}</version>
</dependency>
<!-- data: StockInfoIndex -->
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data</artifactId>
    <version>${project.version}</version>
</dependency>
```

> **注意**: backtest 也依赖 `freeway-agent-strategy`，该依赖保持不变。

### 6.5 app 模块

**调整后依赖**:
```xml
<!-- data-model: Market, AgentEvent, MetricEvent, DataItem, DataTopic -->
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data-model</artifactId>
    <version>${project.version}</version>
</dependency>
<!-- data-store: KlineStore, NewsCache, FundamentalsCache, LocalDataStore -->
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data-store</artifactId>
    <version>${project.version}</version>
</dependency>
<!-- data: DataModule, ConfigStore, WatchlistStore, DataUtils,
     StockInfoIndex, TradingCalendar, WebhookClient, SearchRouter -->
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-agent-data</artifactId>
    <version>${project.version}</version>
</dependency>
```

### 6.6 汇总表

| 上层模块 | data-model | data-store | data-client | data | 原 data (过渡) |
|----------|:----------:|:----------:|:-----------:|:---------:|:-------------:|
| analyst | **Yes** | **Yes** | No | **Yes** | 可移除 |
| strategy | **Yes** | **Yes** | No | **Yes** | 可移除 |
| backtest | **Yes** | **Yes** | No | **Yes** | 可移除 |
| app | **Yes** | **Yes** | No | **Yes** | 可移除 |
| cli | No | No | No | No | (已零依赖) |

> **结论**: 4 个上层模块都不直接依赖 `data-client`，client 作为 `data` 的传递依赖自动引入。

---

## 7. 导入路径变更清单

### 7.1 核心策略: **Java 包路径不变**

本次拆分是 **Maven artifact 层面的拆分**，不改动 Java package 结构。所有 Java 类的 `package` 声明和 `import` 语句保持原样。

这意味着：

| 类 | 当前 import | 拆分后 import | 是否变更 |
|----|------------|-------------|:-------:|
| `Market` | `import com.jujin.agent.data.Market;` | `import com.jujin.agent.data.Market;` | **不变** |
| `KLineBar` | `import com.jujin.agent.data.KLineBar;` | `import com.jujin.agent.data.KLineBar;` | **不变** |
| `KlineStore` | `import com.jujin.agent.data.db.KlineStore;` | `import com.jujin.agent.data.db.KlineStore;` | **不变** |
| `DataItem` | `import com.jujin.agent.data.model.DataItem;` | `import com.jujin.agent.data.model.DataItem;` | **不变** |
| `SourceAdapter` | `import com.jujin.agent.data.spi.SourceAdapter;` | `import com.jujin.agent.data.spi.SourceAdapter;` | **不变** |
| `TechnicalSummary` | `import com.jujin.agent.data.indicator.TechnicalSummary;` | `import com.jujin.agent.data.indicator.TechnicalSummary;` | **不变** |
| `LocalDataStore` | `import com.jujin.agent.data.store.LocalDataStore;` | `import com.jujin.agent.data.store.LocalDataStore;` | **不变** |
| `TencentQuoteAdapter` | `import com.jujin.agent.data.adapter.TencentQuoteAdapter;` | `import com.jujin.agent.data.adapter.TencentQuoteAdapter;` | **不变** |

### 7.2 如果未来要优化包路径（可选，非本次范围）

作为后续优化，可考虑将根包中的 POJO 类下沉到 `model` 子包：

| 当前路径 | 建议新路径 | 影响范围 |
|----------|-----------|---------|
| `com.jujin.agent.data.Market` | `com.jujin.agent.data.model.Market` | ~43 处跨模块引用 + 模块内部引用 |
| `com.jujin.agent.data.KLineBar` | `com.jujin.agent.data.model.KLineBar` | ~15 处 |
| `com.jujin.agent.data.StockInfo` | `com.jujin.agent.data.model.StockInfo` | ~10 处 |
| `com.jujin.agent.data.StockIdentity` | `com.jujin.agent.data.model.StockIdentity` | ~12 处 |
| `com.jujin.agent.data.GlobalQuote` | `com.jujin.agent.data.model.GlobalQuote` | ~5 处 |
| `com.jujin.agent.data.Exchange` | `com.jujin.agent.data.model.Exchange` | ~5 处 |
| `com.jujin.agent.data.Board` | `com.jujin.agent.data.model.Board` | ~5 处 |
| `com.jujin.agent.data.Freshness` | `com.jujin.agent.data.model.Freshness` | ~3 处 |
| `com.jujin.agent.data.TradingCalendar` | `com.jujin.agent.data.model.TradingCalendar` | ~2 处 |

> **建议**: 本次拆分不执行此优化，留作 Phase 4（代码整洁收尾）。因为 import 变更涉及 4 个模块 + data 自身的 70+ 处修改，风险较高且收益有限。

---

## 8. 渐进式迁移步骤

### Phase 1: 创建子模块骨架 + 抽出 data-model (零风险)

**目标**: 建立 4 个子模块的 pom.xml，将 data-model 的 22 个文件移入，验证编译通过。

**步骤**:

1. **在根 pom.xml 注册新模块**
   - 编辑 `pom.xml`，在 `<modules>` 中添加:
     ```xml
     <module>freeway-agent-data-model</module>
     <module>freeway-agent-data-store</module>
     <module>freeway-agent-data-client</module>
     <module>freeway-agent-data</module>
     ```
   - 暂时保留 `freeway-agent-data` 模块（过渡期兼容）

2. **创建 `freeway-agent-data-model/pom.xml`**
   - artifactId: `freeway-agent-data-model`
   - 依赖: `freeway-commons`, `slf4j-api`, `junit-jupiter` (test)
   - parent: `freeway-agent-parent`

3. **创建目录结构并移动文件**
   ```
   freeway-agent-data-model/
   └── src/main/java/com/jujin/agent/data/
       ├── Market.java
       ├── Exchange.java
       ├── Board.java
       ├── KLineBar.java
       ├── StockInfo.java
       ├── StockIdentity.java
       ├── GlobalQuote.java
       ├── Freshness.java
       ├── TickerNormalizer.java
       ├── TickerResolver.java
       ├── TimeUtils.java
       ├── TradingCalendar.java
       ├── TopicNormalizer.java
       ├── AgentEvent.java
       ├── MetricEvent.java
       ├── DiagnosticContext.java
       ├── DataFeed.java
       ├── model/
       │   ├── DataCategory.java
       │   ├── DataItem.java
       │   └── DataTopic.java
       └── spi/
           ├── SourceAdapter.java
           └── DataSpec.java
   ```
   - 从 `freeway-agent-data/src/main/java` 中**移动**（非复制）上述文件到 `data-model` 对应目录

4. **修改原 `freeway-agent-data/pom.xml`**
   - 添加对 `freeway-agent-data-model` 的依赖（使 data 模块仍可编译）
   ```xml
   <dependency>
       <groupId>com.jujin8.freeway</groupId>
       <artifactId>freeway-agent-data-model</artifactId>
       <version>${project.version}</version>
   </dependency>
   ```

5. **编译验证**
   ```bash
   mvn clean compile -pl freeway-agent-data-model,freeway-agent-data
   ```

**验证方法**: `mvn clean compile` 全量编译通过，所有模块无编译错误。

**文件移动数**: 22 个 Java 文件  
**新建文件**: `freeway-agent-data-model/pom.xml`  
**修改文件**: 根 `pom.xml`, `freeway-agent-data/pom.xml`

---

### Phase 2: 抽出 data-store + data-client（中等风险）

**目标**: 将存储层和客户端代码分别移入独立模块。

#### Phase 2a: 抽出 data-store

1. **创建 `freeway-agent-data-store/pom.xml`**
   - 依赖: `data-model`, `freeway-ioc`, `freeway-commons`, `slf4j-api`, `caffeine`

2. **移动文件** (14 个)
   ```
   freeway-agent-data-store/src/main/java/com/jujin/agent/data/
   ├── db/
   │   ├── KlineStore.java
   │   ├── JsonlCacheBase.java
   │   ├── NewsCache.java
   │   ├── FundamentalsCache.java
   │   ├── AnnouncementsCache.java
   │   ├── ConsensusCache.java
   │   ├── FundFlowCache.java
   │   ├── SectorCache.java
   │   ├── DataCollector.java
   │   ├── DataBackfillService.java
   │   └── SectorCollector.java
   ├── store/
   │   ├── DataSession.java
   │   └── LocalDataStore.java
   └── bootstrap/
       └── MarketDataBootstrapService.java
   ```

3. **修改 `freeway-agent-data/pom.xml`**: 添加 `data-store` 依赖

4. **编译验证**: `mvn clean compile -pl freeway-agent-data-model,freeway-agent-data-store,freeway-agent-data`

#### Phase 2b: 抽出 data-client

1. **创建 `freeway-agent-data-client/pom.xml`**
   - 依赖: `data-model`, `freeway-http`, `freeway-ioc`, `freeway-commons`, `slf4j-api`

2. **移动客户端文件** (16 个)
   ```
   freeway-agent-data-client/src/main/java/com/jujin/agent/data/
   ├── TencentQuoteClient.java
   ├── BaiduKLineClient.java
   ├── CailianPressClient.java
   ├── CninfoClient.java
   ├── FundFlowClient.java
   ├── FundamentalsClient.java
   ├── FuyaoClient.java
   ├── HkKLineClient.java
   ├── HkQuoteClient.java
   ├── InfowayClient.java
   ├── MootdxClient.java
   ├── NewsClient.java
   ├── SignalDataClient.java
   ├── UsKLineClient.java
   ├── UsQuoteClient.java
   └── WebhookClient.java
   ```

3. **移动适配器文件** (18 个)
   ```
   freeway-agent-data-client/src/main/java/com/jujin/agent/data/adapter/
   ├── TencentQuoteAdapter.java
   ├── SinaQuoteAdapter.java
   ├── SinaKLineAdapter.java
   ├── MootdxKLineAdapter.java
   ├── YahooKLineAdapter.java
   ├── EastMoneyFundamentalsAdapter.java
   ├── EastMoneyNewsAdapter.java
   ├── InfowayFundamentalsAdapter.java
   ├── InfowayMarketSentimentAdapter.java
   ├── FuyaoDataAdapter.java
   ├── FundFlowAdapter.java
   ├── SignalDataAdapter.java
   ├── CailianPressNewsAdapter.java
   ├── CninfoAnnouncementAdapter.java
   ├── GubaSentimentAdapter.java
   └── (DbKLineAdapter, NewsCacheAdapter, FundamentalsCacheAdapter 暂留或移入 data，见下文)
   ```

4. **处理跨层 Adapter**: 将 `DbKLineAdapter`, `NewsCacheAdapter`, `FundamentalsCacheAdapter` 移到 `data`（它们需要同时依赖 store 和 client，属于跨层胶水代码）

5. **`data-client/pom.xml` 添加 data-store 依赖**（如果保留上述 3 个 Adapter 在 client）
   - **推荐方案**: 不添加此依赖，将上述 3 个 Adapter 移到 data

6. **修改 `freeway-agent-data/pom.xml`**: 添加 `data-client` 依赖

7. **编译验证**: `mvn clean compile` 全量通过

**验证方法**: 
- `mvn clean compile` 全量编译通过
- `mvn test -pl freeway-agent-data-model` model 测试通过
- `mvn test -pl freeway-agent-data-store` store 测试通过（如有）
- `mvn test -pl freeway-agent-data-client` client 测试通过（如有）

**文件移动数**: 
- data-store: 14 个
- data-client: 34 个（含 3 个跨层 Adapter 移至 data）
**新建文件**: 2 个 pom.xml  
**修改文件**: `freeway-agent-data/pom.xml`

---

### Phase 3: 整理 data + 清理冗余（低风险）

**目标**: 将剩余代码移入 data，移除原 freeway-agent-data 模块（或改为空壳聚合 pom）。

#### Phase 3a: 抽出 data

1. **创建 `freeway-agent-data/pom.xml`**
   - 依赖: `data-model`, `data-store`, `data-client`, `freeway-flow`, `freeway-ioc`, `freeway-http`, `freeway-commons`, `pinyin4j`, `slf4j-api`

2. **移动剩余文件** (22 个)
   ```
   freeway-agent-data/src/main/java/com/jujin/agent/data/
   ├── DataModule.java
   ├── DataService.java
   ├── DataUtils.java
   ├── ConfigStore.java
   ├── WatchlistStore.java
   ├── QuoteService.java
   ├── QuoteServiceImpl.java
   ├── SearchRouter.java
   ├── MarketStockListService.java
   ├── AlertService.java
   ├── StockInfoIndex.java
   ├── StockInfoEnricher.java
   ├── SectorAccelerationService.java
   ├── SectorDerivedService.java
   ├── handler/
   │   └── DataHandlers.java
   ├── indicator/
   │   ├── IndicatorCalc.java
   │   ├── IndicatorService.java
   │   ├── RiskMetrics.java
   │   └── TechnicalSummary.java
   ├── screener/
   │   ├── StockScreener.java
   │   ├── MaGoldenCrossScreener.java
   │   └── ScoringSignal.java
   └── adapter/  (跨层 Adapter)
       ├── DbKLineAdapter.java
       ├── NewsCacheAdapter.java
       └── FundamentalsCacheAdapter.java
   ```

3. **全量编译验证**: `mvn clean compile`

#### Phase 3b: 更新上层模块依赖

1. **更新 `freeway-agent-analyst/pom.xml`**: 替换 `freeway-agent-data` 为 model + store + data
2. **更新 `freeway-agent-strategy/pom.xml`**: 同上
3. **更新 `freeway-agent-backtest/pom.xml`**: 同上
4. **更新 `freeway-agent-app/pom.xml`**: 同上

#### Phase 3c: 清理原 data 模块

1. **将 `freeway-agent-data` 改为空壳聚合 pom**
   - 将 `<packaging>jar</packaging>` 改为 `<packaging>pom</packaging>`
   - 删除 `src/` 目录
   - 依赖改为聚合:
   ```xml
   <dependencies>
       <dependency><groupId>com.jujin8.freeway</groupId><artifactId>freeway-agent-data-model</artifactId></dependency>
       <dependency><groupId>com.jujin8.freeway</groupId><artifactId>freeway-agent-data-store</artifactId></dependency>
       <dependency><groupId>com.jujin8.freeway</groupId><artifactId>freeway-agent-data-client</artifactId></dependency>
       <dependency><groupId>com.jujin8.freeway</groupId><artifactId>freeway-agent-data</artifactId></dependency>
   </dependencies>
   ```
   - **目的**: 上层模块如果暂时不想改 pom，仍可通过引用 `freeway-agent-data` 获得所有子模块的传递依赖

2. **全量编译 + 测试验证**
   ```bash
   mvn clean compile
   mvn test
   ```

**验证方法**:
- `mvn clean compile` 全量通过，无编译错误
- `mvn test` 全部测试通过
- app 模块 `mvn package` 打包成功（shade 插件正常）

---

## 9. 风险评估

### 9.1 风险矩阵

| 阶段 | 风险等级 | 主要风险 | 影响范围 | 回滚难度 |
|------|:-------:|----------|----------|:-------:|
| Phase 1 | **低** | IoC 扫描路径变化导致 Bean 未注册 | 仅 data 模块内部 | 极低（回退文件移动即可） |
| Phase 2 | **中** | 跨层 Adapter (DbKLineAdapter 等) 依赖断裂；IoC Contributions 装配失败 | data + 所有上层模块 | 中（需回退 3 个 pom + 48 个文件） |
| Phase 3 | **低** | 上层模块 pom 依赖遗漏；shade 打包遗漏 | 全项目 | 低（pom 回退即可） |

### 9.2 各阶段回滚方案

#### Phase 1 回滚
```bash
# 1. 从根 pom 移除新模块
git checkout -- pom.xml
# 2. 删除新目录
rm -rf freeway-agent-data-model
# 3. 恢复被移动的文件
git checkout -- freeway-agent-data/src/
# 4. 恢复 data pom
git checkout -- freeway-agent-data/pom.xml
```

#### Phase 2 回滚
```bash
# 同 Phase 1，额外删除 store 和 client 目录
rm -rf freeway-agent-data-store freeway-agent-data-client
git checkout -- freeway-agent-data/src/
```

#### Phase 3 回滚
```bash
# 恢复所有上层 pom
git checkout -- freeway-agent-analyst/pom.xml freeway-agent-strategy/pom.xml \
               freeway-agent-backtest/pom.xml freeway-agent-app/pom.xml
# 恢复 data 模块
rm -rf freeway-agent-data
git checkout -- freeway-agent-data/
```

### 9.3 关键风险点详解

#### 风险 1: IoC 组件扫描

Freeway IoC 基于 `@Inject` 注解 + 类路径扫描。拆分后，同一 Java package (`com.jujin.agent.data`) 的类分布在不同的 jar 中。需要确认 Freeway IoC 的扫描机制是否能正确发现跨 jar 的同包类。

**缓解措施**:
- 在 Phase 1 完成后立即进行 app 启动测试
- 检查 `DataModule` 中通过 `Contributions` 注入的 `SourceAdapter` 实现类是否能被找到
- 如遇问题，在 `DataModule` 中显式注册组件（`@Bean` 注解）替代依赖扫描

#### 风险 2: 跨层 Adapter 的归属

`DbKLineAdapter`、`NewsCacheAdapter`、`FundamentalsCacheAdapter` 同时依赖 `adapter` 包（SPI 实现）和 `db` 包（存储层）。如果留在 `data-client`，会导致 `data-client` 反向依赖 `data-store`。

**缓解措施**（已纳入方案）: 将这三个 Adapter 移入 `data`。

#### 风险 3: Maven Shade 打包

`freeway-agent-app` 使用 `maven-shade-plugin` 打包 uber-jar。拆分后新增 4 个 artifact，需要确保 shade 插件能正确合并所有传递依赖。

**缓解措施**: Phase 3 完成后立即执行 `mvn package -pl freeway-agent-app` 验证。

### 9.4 验证方法总览

| 验证项 | 命令 | 通过标准 |
|--------|------|---------|
| 编译检查 | `mvn clean compile` | 零错误 |
| 单元测试 | `mvn test` | 全部通过 |
| 打包检查 | `mvn package -pl freeway-agent-app` | uber-jar 生成成功 |
| 启动检查 | `java -jar freeway-agent-app/target/freeway-agent.jar` | IoC 启动无异常，HTTP 路由全部注册 |
| 冒烟测试 | 调用关键 API（行情查询、K线查询、搜索） | 返回预期数据 |

---

## 10. 预计工作量

### 10.1 工时估算

| 阶段 | 活动 | 新建文件 | 移动文件 | 修改文件 | 预计工时 |
|------|------|:-------:|:-------:|:-------:|:-------:|
| **Phase 1** | 创建 data-model | 1 (pom) | 22 | 2 (root pom, data pom) | **2h** |
| **Phase 2a** | 抽出 data-store | 1 (pom) | 14 | 1 (data pom) | **1.5h** |
| **Phase 2b** | 抽出 data-client | 1 (pom) | 34 | 2 (data pom, 处理 3 个跨层 adapter) | **2h** |
| **Phase 3a** | 抽出 data | 1 (pom) | 22 | 0 | **1.5h** |
| **Phase 3b** | 更新上层模块 pom | 0 | 0 | 4 (analyst/strategy/backtest/app pom) | **1h** |
| **Phase 3c** | 清理原 data 模块 | 0 | 0 | 2 (data pom 改为聚合, root pom) | **0.5h** |
| **验证** | 全量编译+测试+修复 | 0 | 0 | ~5-10 (修复编译/运行时问题) | **3h** |
| **文档** | 编写迁移文档 | 1 | — | — | (已完成) |
| **合计** | | **5** | **92** | **~16-21** | **11.5h (~1.5 人天)** |

### 10.2 文件修改统计

| 类别 | Phase 1 | Phase 2 | Phase 3 | 合计 |
|------|:------:|:------:|:------:|:----:|
| 新建 pom.xml | 1 | 2 | 1 | **4** |
| 移动 Java 文件 | 22 | 48 | 22 | **92** |
| 修改 pom.xml | 2 | 3 | 6 | **11** |
| 修改 Java 文件 | 0 | 0 | 0 | **0** |

> **亮点**: 由于保持 Java package 不变，**零 Java 源代码修改**。所有变更集中在 Maven 文件系统操作和 pom 依赖声明。

### 10.3 依赖关系图

```
Phase 1:  ────────────────────────────
  data-model ✓

Phase 2:  ────────────────────────────
  data-model ✓
  data-store ✓
  data-client ✓

Phase 3:  ────────────────────────────
  data-model ✓
  data-store ✓
  data-client ✓
  data ✓
  data (聚合壳) ✓
  analyst/strategy/backtest/app  pom ✓
```

---

## 11. 附录

### A. 完整文件归属清单

见第 4 章节各子模块的详细文件列表。

### B. 跨模块引用热度 Top 20

| 排名 | 类 | 引用次数 | 归属子模块 |
|:----:|-----|:------:|-----------|
| 1 | `Market` | 43 | data-model |
| 2 | `LocalDataStore` | 12 | data-store |
| 3 | `DataItem` | 11 | data-model |
| 4 | `DataTopic` | 10 | data-model |
| 5 | `KlineStore` | 9 | data-store |
| 6 | `DataSpec` | 9 | data-model |
| 7 | `DataSession` | 9 | data-store |
| 8 | `KLineBar` | 8 | data-model |
| 9 | `StockInfoIndex` | 6 | data |
| 10 | `SearchRouter` | 5 | data |
| 11 | `StockIdentity` | 5 | data-model |
| 12 | `NewsCache` | 5 | data-store |
| 13 | `TechnicalSummary` | 4 | data |
| 14 | `FundamentalsCache` | 4 | data-store |
| 15 | `ConfigStore` | 3 | data |
| 16 | `StockInfo` | 3 | data-model |
| 17 | `NewsClient` | 3 | data-client |
| 18 | `TradingCalendar` | 2 | data-model |
| 19 | `RiskMetrics` | 1 | data |
| 20 | `WatchlistStore` | 1 | data |

### C. 命名对照表

| 当前 | 拆分后 |
|------|--------|
| `freeway-agent-data` (jar) | `freeway-agent-data` (pom 聚合壳, 可选) |
| — | `freeway-agent-data-model` (jar) |
| — | `freeway-agent-data-store` (jar) |
| — | `freeway-agent-data-client` (jar) |
| — | `freeway-agent-data` (jar) |

### D. 参考

- 根 pom.xml: `freeway-agent-parent` v0.0.9, parent `freeway-parent` v1.3.1
- Freeway IoC 文档: 基于 `@Inject` + 类路径扫描的组件装配
- Maven Shade Plugin: v3.6.0, 入口类 `com.jujin.agent.app.AgentApp`

---

> **文档结束**。本方案经火眼金睛审查，内部依赖呈有向无环结构，拆分路径清晰。按此方案执行，一针见血，不做无用功。
