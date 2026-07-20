# Data Layer Redesign — TickFlow + SQLite + KlineStore

## 1. 目标

统一分散的数据源接入，解决三个核心问题：

1. **数据质量** — 当前 East Money push2/Mootdx 间歇性不可用，数据不可靠
2. **数据完整性** — JSONL 无结构约束，字段漂移（netMargin:0.0、balance sheet 负值）
3. **查询能力** — 无法跨股筛选（"PE<10且ROE>15" 当前不可行）

## 2. 架构总览

```
TickFlow (单一数据源)
    │    免费层: 日K线/标的信息
    │    Key层: 实时行情/分钟K线/基本面
    ▼
┌─────────────────────────────────────────┐
│           DataFeed (统一入口)              │
│     现有 SPI 保持，内部实现替换             │
└──────┬──────────────────────┬────────────┘
       │ SQLite               │ 二进制文件
       ▼                      ▼
┌──────────────┐      ┌──────────────┐
│  DbStore     │      │  KlineStore  │
│  ─────────── │      │  (保持不动)  │
│  stock_info  │      │  CN/*.bin    │
│  fundamentals│      │  US/*.bin    │
│  fund_flow   │      │  HK/*.bin    │
│  news        │      └──────────────┘
│  sector      │
│  diagnosis   │
└──────────────┘
```

## 3. 存储策略

### 3.1 K线：保持二进制（不动）

理由：
- 56字节/记录，固定偏移 → O(1) 随机访问 + O(log n) 二分搜索
- 回测中每天读 5000 只股票 × 375 天，性能命脉
- SQLite B-tree 每次多一次索引跳转，单次慢 5-10μs → 回测从 8 分钟变 30 分钟

### 3.2 所有其他数据：SQLite

| 表 | 来源 | 行数估算 | 查询模式 |
|----|------|---------|---------|
| `stock_info` | TickFlow instruments | ~6000 | 按code/name搜索 |
| `fundamentals` | TickFlow financials | ~20万(4季×5000股×10年) | code+date范围 |
| `fund_flow` | TickFlow moneyflow | ~100万 | code+date范围 |
| `sector` | TickFlow industry | ~100 | 板块代码查成分 |
| `diagnosis_history` | 诊断引擎 | 按需 | code+date |
| `backtest_cache` | 回测中间结果 | ~50万 | code+date |

### 3.3 Schema 设计

```sql
-- 股票信息
CREATE TABLE stock_info (
    code      TEXT NOT NULL,
    name      TEXT NOT NULL,
    market    TEXT NOT NULL,       -- CN/US/HK
    exchange  TEXT,                -- SH/SZ/BJ
    board     TEXT,                -- 主板/创业板/科创板
    industry  TEXT,                -- 行业
    concepts  TEXT,                -- 概念标签(JSON array)
    area      TEXT,                -- 地域
    list_date TEXT,                -- 上市日期
    status    TEXT DEFAULT 'active', -- active/suspended/delisted
    PRIMARY KEY (code, market)
);

-- 基本面（统一15字段，NOT NULL约束）
CREATE TABLE fundamentals (
    code           TEXT NOT NULL,
    market         TEXT NOT NULL DEFAULT 'CN',
    report_date    TEXT NOT NULL,       -- 2025-03-31
    revenue        REAL,                -- 营收(元)
    net_profit     REAL,                -- 净利润(元)
    roe            REAL,                -- ROE(%)
    eps            REAL,                -- 每股收益
    bps            REAL,                -- 每股净资产
    gross_margin   REAL,                -- 毛利率(%)
    net_margin     REAL,                -- 净利率(%)
    debt_ratio     REAL CHECK(debt_ratio >= 0),  -- 资产负债率(%)
    current_ratio  REAL CHECK(current_ratio >= 0), -- 流动比率
    revenue_yoy    REAL,                -- 营收同比(%)
    net_profit_yoy REAL,                -- 净利同比(%)
    op_cf_per_share REAL,               -- 每股经营现金流
    total_assets   REAL,                -- 总资产
    total_equity   REAL,                -- 归母权益
    PRIMARY KEY (code, market, report_date)
);

-- 资金流
CREATE TABLE fund_flow (
    code        TEXT NOT NULL,
    market      TEXT NOT NULL DEFAULT 'CN',
    date        TEXT NOT NULL,          -- 交易日
    main_inflow    REAL DEFAULT 0,      -- 主力流入
    main_outflow   REAL DEFAULT 0,      -- 主力流出
    retail_inflow  REAL DEFAULT 0,
    retail_outflow REAL DEFAULT 0,
    PRIMARY KEY (code, market, date)
);

-- 新闻/情绪
CREATE TABLE news (
    code        TEXT NOT NULL,
    market      TEXT NOT NULL DEFAULT 'CN',
    date        TEXT NOT NULL,
    title       TEXT,
    sentiment   INTEGER CHECK(sentiment BETWEEN -1 AND 1), -- -1/0/1
    source      TEXT,
    content     TEXT,
    PRIMARY KEY (code, market, date, title)
);

-- 板块成分
CREATE TABLE sector_members (
    sector_code TEXT NOT NULL,
    sector_name TEXT NOT NULL,
    stock_code  TEXT NOT NULL,
    stock_name  TEXT,
    PRIMARY KEY (sector_code, stock_code)
);

-- 索引（加速回测查询）
CREATE INDEX idx_fundamentals_code_date ON fundamentals(code, report_date);
CREATE INDEX idx_fundamentals_roe ON fundamentals(roe) WHERE roe IS NOT NULL;
CREATE INDEX idx_fundamentals_pe ON fundamentals(code, report_date, eps);
CREATE INDEX idx_fund_flow_code_date ON fund_flow(code, date);
CREATE INDEX idx_news_code_date ON news(code, date);
CREATE INDEX idx_sector_members_stock ON sector_members(stock_code);
```

## 4. TickFlow 接入

### 4.1 客户端

```java
public final class TickFlowClient {
    private static final String BASE = "https://api.tickflow.org/v1";
    private final HttpClient http;
    private final String apiKey;

    public TickFlowClient(String apiKey) {
        this.http = DataUtils.HTTP;
        this.apiKey = apiKey;
    }

    // K线（仅作验证/补充用，KlineStore主力）
    public List<KLineBar> klines(String symbol, String period, int count) { ... }

    // 基本面
    public List<FinIndicator> fundamentals(String code, Market market) { ... }

    // 资金流
    public List<FundFlowRow> fundFlow(String code, Market market) { ... }

    // 标的信息
    public StockInfo instrument(String symbol) { ... }
}
```

### 4.2 API Key 配置

```bash
TICKFLOW_API_KEY=xxx  # 环境变量
```

### 4.3 替代关系

| 现有客户端 | 替代为 |
|-----------|--------|
| MootdxClient (TCP) | TickFlow klines |
| TencentQuoteClient | TickFlow quotes |
| SinaQuoteClient | TickFlow quotes |
| FundamentalsClient (East Money) | TickFlow fundamentals |
| FundFlowClient (East Money push2) | TickFlow moneyflow |
| NewsClient (East Money) | TickFlow news |
| SectorCollector | TickFlow instruments |
| FuyaoClient | TickFlow instruments |

## 5. 迁移步骤

### Phase 1: DbStore 基础设施（不替换任何现有实现）

```
新增文件:
freeway-agent-data-store/
├── src/main/java/com/jujin/agent/data/db/
│   ├── DbStore.java          # SQLite 封装，基于 freeway-db
│   ├── SchemaInitializer.java # 建表 + MigrationRunner
│   └── schema.sql            # DDL
```

- 在 `DataModule` 中新增 `DbModule` 配置
- `DbStore` 保持单例，所有数据表共用
- 现有 JSONL 缓存 **并行写入**（写 JSONL + 写 SQLite），不做迁移
- 验证查询一致性

### Phase 2: TickFlow 客户端（新增数据源，不删除旧的）

```
新增文件:
freeway-agent-data-client/
├── src/main/java/com/jujin/agent/data/
│   ├── TickFlowClient.java       # HTTP 客户端
│   └── TickFlowAdapter.java      # SourceAdapter 实现
```

- `TickFlowAdapter` 注册进 `DataFeed` 适配器链
- 优先级设在中高（比 East Money 高，比本地缓存低）
- 配置了 `TICKFLOW_API_KEY` 时启用，否则跳过

### Phase 3: 逐个替换适配器

按这个顺序替换（风险从低到高）：

1. `stock_info` — TickFlow instruments → DbStore stock_info，替换 FuyaoClient
2. `fundamentals` — TickFlow financials → DbStore fundamentals，替换 FundamentalsClient
3. `fund_flow` — TickFlow moneyflow → DbStore fund_flow，替换 FundFlowClient
4. `sector` — TickFlow industry → DbStore sector_members，替换 SectorCollector
5. `news` — TickFlow news → DbStore news，替换 NewsClient（可选）

**每个替换都是：** 新增 TickFlowAdapter → 配置 DbStore → 测试 → 旧代码保留但不启用

### Phase 4: 旧代码退役

- 确认所有数据源稳定运行 1 周
- 删除被替换的客户端代码（MootdxClient、FundamentalsClient、FundFlowClient 等）
- 清理 JSONL 缓存文件

## 6. Risk & Mitigation

| 风险 | 缓解 |
|------|------|
| TickFlow 免费层限制（调用频率、数据量） | Key 层提升频率；本地 SQLite 缓存减压 |
| 迁移期间数据不一致 | 双写模式: JSONL + SQLite 同时写，读优先 SQLite |
| 回测性能下降（SQLite vs 内存） | K线不动（二进制）；其他表量小，SQLite 足够 |
| schema 变更 | MigrationRunner + version 表 |
| 磁盘空间 | SQLite 文件 < 1GB（压缩比 JSONL 高 10x） |

## 7. 文件变更清单

```
新增 (6):
  freeway-agent-data-client/.../TickFlowClient.java
  freeway-agent-data-client/.../TickFlowAdapter.java
  freeway-agent-data-store/.../DbStore.java
  freeway-agent-data-store/.../SchemaInitializer.java
  freeway-agent-data-store/.../schema.sql
  docs/data-layer-redesign.md

修改 (2):
  freeway-agent-data/.../DataModule.java   (注册 DbModule + TickFlowAdapter)
  pom.xml                                  (freeway-db 依赖)
```
