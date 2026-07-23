# 交接文档 — 2026-07-22

## 当前版本

- Agent: `0.0.11`
- Freeway: `1.3.5-SNAPSHOT`
- 数据库: H2（通过 `com.jujin.freeway.db.Database`）

## 工程命名

| 层级 | 名称 |
|------|------|
| Maven parent | `freeway-agent-parent` |
| 子模块 | `jujin-agent-*` |
| Java package | `com.jujin.agent` |
| 数据目录 | `~/.freeway-agent` |

## 已完成的主要工作

### 架构改造
- **数据目录重分类**：`runtime/` `logs/` `db/` `store/` `outputs/` `market/` 六层
- **统一调度器**：`SchedulerModule`，6 个 cron-like 每日任务，`/api/scheduler/status` 查看，`/api/scheduler/trigger/{name}` 手动触发
- **日志双写**：JUL FileHandler，`~/.freeway-agent/logs/agent-*.log`，10MB×30 轮转
- **守护进程**：`runtime/agent.pid` + shutdown hook 自动清理
- **回测独立日志**：`BacktestLogger` → `~/.freeway-agent/logs/backtest-{strategy}-{date}.log`，含每笔订单/NVA

### 代码清理
- 删除死代码：`DiagnosisStore.java`、`StyleBasedStockPickerV2`、`FundamentalsCache`
- 清理 aigu 分支 SQLite 残留（4 个文件），恢复 H2
- 删除 68 个 AI 任务日志/陈旧设计文档 + 6 个过时目录
- 240 个文件 CRLF → LF
- CLI JSON 解析从手动 `indexOf`/正则 → `JsonUtils`

### 功能增强
- `BaiduKLineAdapter` — 百度股市通 K 线 HTTP 适配器，填补 TDX 失效
- `BaiduKLineClient` 解析 `--`/`N/A` → `BigDecimal.ZERO` 防炸
- `BatchScoreEngine` 增加 ST 股票过滤
- `DataCollector.collectAll()` 改为全市场采集（增量只拉陈旧），`collectWatchlist()` 给"采集"按钮
- `SectorHeatService` 消除 lookahead bias——添加 `asOf` 参数
- `MaGoldenCrossScreener` 接入 IoC：`StockScreener` 接口 + `id("maGoldenCross")`
- 基本面采集接入"采集"按钮 (`FundamentalsRefreshService`)

### 回测结果（2025-01-01 → 2026-07-22，H2 数据库）

| 策略 | 收益 | Sharpe | 回撤 | 交易 |
|------|------|--------|------|------|
| VALUE | +47.42% | 1.27 | 12.35% | 14 |
| GARP | +53.76% | 1.57 | 13.09% | 45 |
| MOMENTUM | +149.94% | 1.71 | 25.92% | 153 |

## 当前卡住的问题

### 1. 全市场 K 线采集不稳定
- **现象**：`DataCollector.collectAll()` 处理 5534 只，2494 只被跳过（显示为 fresh），2788 根新 K 线入库。但部分股票（002582、688121、600019）文件未更新
- **根因**：尚未完全定位。Baidu API 对部分股票返回有效数据（2001 行），`klineStore.upsert()` 被调用但文件未修改
- **影响**：`techScore=0` 的股票较多（缺技术指标数据）
- **绕过**：可先用已有的 K 线文件跑（601600、688317 等已更新）

### 2. `mvn exec:java` 类路径问题
- `exec:java` 使用 Maven 本地仓库的 jar，不是 `target/classes`
- 代码改动后必须 `mvn install` 才能让 `exec:java` 生效
- **推荐**：用 `java -jar jujin-agent-app/target/jujin-agent.jar` 启动，先 `mvn install`

### 3. 两个预存编译错误（已修复）
- `TickFlowKLineAdapter` — `klines()` 方法签名不匹配，已注释掉
- `DataBackfillService` — `stripSuffix()` 方法不存在，`baseCode` 改为直接用 `code`

## 踩过的坑——绝对不要再踩

1. **不要用 sed 批量改路径后不编译验证**——上次漏了 5 个文件（`BatchDiagnosisService`、`StrategyWeights` 等），路径后缀不匹配导致 sed 静默跳过
2. **不要从 aigu 分支合并代码**——那是独立的选股评分策略实验分支，SQLite + 新因子，和 main 的 H2 体系不兼容。上次合并造成大量冲突
3. **CLI 不要直接引用 `backtest` 模块**——`BatchScoreEngine` 想用 `UniverseFilter.isStStock()` 但跨模块依赖阻断，只能内联
4. **`Collector.collectAll()` 不要改返回值语义**——原来是自选股采集，改成全市场后要保留 `collectWatchlist()` 给前端按钮用
5. **不要相信 `mvn exec:java` 能用最新代码**——必须 `mvn install` 后再 `java -jar`

## 下一步建议

1. **K 线采集可靠性** —— 排查为什么 Baidu 返回数据但 `upsert` 不生效（看 `KlineStore.upsert` 的 merge 逻辑，或者文件权限/锁问题）
2. **K 线指标存储** —— 让 `TechScoreUtil` 需要的 MA/MACD/RSI 指标在采集时就计算好存起来，避免评分时才算
3. **GARP/MOMENTUM 门禁** —— 当前回测中 GARP 无任何门禁，Batch评分中三策略都无门禁
4. **测试补充** —— `jujin-agent-data` (0 test)、`jujin-agent-backtest` (0 test)、`jujin-agent-data-store` (0 test)
5. **CLI `--json` 输出** —— 标志已加但各命令未实现 JSON 输出逻辑
