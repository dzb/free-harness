# 本地存储命名规范

> freeway-agent v0.0.4+ | 根目录: `~/.freeway-agent/`

---

## 目录结构

```
~/.freeway-agent/
├── market/
│   ├── kline/              # K线 — 固定二进制格式 (44 bytes/record)
│   │   ├── CN/             # A股
│   │   │   ├── 600519.bin
│   │   │   ├── 000858.bin
│   │   │   └── ...
│   │   ├── US/             # 美股
│   │   │   ├── AAPL.bin
│   │   │   ├── TSLA.bin
│   │   │   └── ...
│   │   └── HK/             # 港股
│   │       ├── 00700.bin
│   │       └── ...
│   ├── memory/             # 反思记忆 — 每股票一个JSON
│   │   ├── 600519.json
│   │   ├── AAPL.json
│   │   └── ...
│   └── watchlist/          # 自选列表 — 每市场一个JSON
│       ├── cn.json
│       ├── us.json
│       └── hk.json
├── analysis/
│   └── history.jsonl       # 诊断历史 — 单文件JSONL追加
├── portfolio.json           # 虚拟持仓
├── alerts.json              # 价格预警
└── config.json              # 统一配置
```

---

## 命名规则

| 规则 | 模式 | 示例 |
|---|---|---|
| **行情/K线** | `market/kline/{MARKET}/{TICKER}.bin` | `market/kline/CN/600519.bin` |
| **反思记忆** | `market/memory/{TICKER}.json` | `market/memory/600519.json` |
| **自选列表** | `market/watchlist/{market_lower}.json` | `market/watchlist/cn.json` |
| **股票名索引** | `market/stocks.jsonl` | 基础数据 — 全量A股(5534只)，JSONL缓存，首次自动拉取 |
| **诊断历史** | `analysis/history.jsonl` | 单文件追加 |
| **持仓** | `portfolio.json` | 根目录单例 |
| **预警** | `alerts.json` | 根目录单例 |
| **配置** | `config.json` | 根目录单例 |

**TICKER 规范化**：大写、去前缀后缀，与 `TickerNormalizer.normalize()` 一致。
- CN: `600519`, `000858`
- US: `AAPL`, `TSLA`  
- HK: `00700`, `09988`

**MARKET 规范化**：`CN` / `US` / `HK`，大写两个字母，与 `Market.name()` 一致。

---

## 文件加载机制

| 数据类型 | 加载时机 | 缓存策略 | 查找复杂度 |
|---|---|---|---|
| K-line `.bin` | 首次查询时 `FileChannel.map()` | 用后即弃（OS page cache 自动缓存） | 二分搜索 O(log n) |
| 记忆 `.json` | `DiagnosisMemory` 启动时全量加载到 `ConcurrentHashMap` | 内存常驻（总量 < 1MB） | O(1) |
| 自选 `.json` | `WatchlistStore` 构造时加载 | 内存常驻 | O(1) |
| 诊断 `analysis/history.jsonl` | 每次查询时 `Files.readAllLines()` | 用后即弃（<1000行，全量读也无感） | O(n) 线性扫描 |
| 持仓/预警/配置 `.json` | 构造时加载到内存 | 内存常驻 + 写时同步落盘 | O(1) |

---

## 索引策略

- **K-line**：文件名即索引。给定 `(market, ticker)` 直接定位文件，无需目录遍历。文件内部按日期排序，内存映射后用二分搜索定位日期范围。
- **诊断历史**：单文件，按时间自然追加。查询时线性扫描即可（年增长 ~7000 行，全量扫 <5ms）。
- **记忆/自选/配置**：启动时全量加载到内存 Map，运行时 O(1) 访问。写操作同步落盘。

---

## K-line 二进制格式

```
每个 record 44 bytes，固定宽度，little-endian：

Offset  Size   Type     Field
0       4      int32    trade_date (epoch days since 1970-01-01)
4       8      float64  open
12      8      float64  high
20      8      float64  low
28      8      float64  close
36      8      int64    volume
```

文件内 records 按 `trade_date` 升序排列（自然追加顺序）。
